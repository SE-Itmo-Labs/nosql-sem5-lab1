package org.seitmolabs.modules.notification;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.unset;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import com.mongodb.client.MongoCollection;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.seitmolabs.Main;
import org.seitmolabs.common.exceptions.GlobalExceptionHandler;
import org.seitmolabs.modules.auth.authorization.RoleAuthorizationInterceptor;
import org.seitmolabs.modules.auth.filters.SimpleAuthFilter;
import org.seitmolabs.modules.categories.domain.Category;
import org.seitmolabs.modules.categories.repositories.CategoryDbRepository;
import org.seitmolabs.modules.notification.controller.AdminNotificationController;
import org.seitmolabs.modules.notification.controller.NotificationAuditController;
import org.seitmolabs.modules.notification.controller.NotificationController;
import org.seitmolabs.modules.notification.domain.ProcessingRule;
import org.seitmolabs.modules.notification.outbox.domain.OutboxEvent;
import org.seitmolabs.modules.notification.outbox.domain.OutboxEventType;
import org.seitmolabs.modules.notification.outbox.repository.OutboxEventRepository;
import org.seitmolabs.modules.notification.service.NotificationService;
import org.seitmolabs.modules.user.domain.User;
import org.seitmolabs.modules.user.enums.Role;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** End-to-end contract for notification history written by the application in Lab 3. */
@Testcontainers(disabledWithoutDocker = true)
@Execution(ExecutionMode.SAME_THREAD)
class NotificationCassandraIntegrationTest {

    private static final String OUTBOX = "notification_audit_outbox";
    private static final String HISTORY = "lab3.notification_events_by_notification";
    private static final String RECIPIENT = "reader";
    private static final String ADMIN = "admin";
    private static final String OTHER_USER = "another-reader";
    private static final String PASSWORD = "test-password";
    private static final String NOTIFICATIONS = "/api/v1/notifications";
    private static final String ADMIN_NOTIFICATIONS = "/api/v1/admin/notifications";

    @Container
    private static final GenericContainer<?> MONGO = new GenericContainer<>(DockerImageName.parse("mongo:8.0"))
            .withExposedPorts(27017)
            .withCommand("mongod", "--replSet", "rs0", "--bind_ip_all");

    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:8.10.1-alpine"))
            .withExposedPorts(6379);

    @Container
    private static final GenericContainer<?> CASSANDRA = new GenericContainer<>(DockerImageName.parse("cassandra:5.0.9"))
            .withExposedPorts(9042)
            .withEnv("MAX_HEAP_SIZE", "512M")
            .withEnv("MAX_DIRECT_MEMORY_SIZE", "256M")
            .waitingFor(Wait.forLogMessage(".*Startup complete.*\\n", 1)
                    .withStartupTimeout(Duration.ofMinutes(3)));

    @BeforeAll
    static void initializeDatabases() throws Exception {
        assertThat(MONGO.execInContainer("mongosh", "--quiet", "--eval",
                "rs.initiate({ _id: 'rs0', members: [{ _id: 0, host: 'localhost:27017' }] })").getExitCode())
                .isZero();
        // One node is sufficient for delivery and retry behavior; RF=3 is exercised by the lab cluster.
        cql("CREATE KEYSPACE IF NOT EXISTS lab3 WITH replication = "
                + "{'class': 'NetworkTopologyStrategy', 'datacenter1': 1}");
    }

    @Test
    void keepsLegacyApiAndRedisCacheAndRecordsOnlyCommittedLifecycleChanges() throws Exception {
        try (var app = openApplication()) {
            var api = api(app);
            long id = createNotification(api);
            assertSearch(api, "MISS", "SENT");
            assertSearch(api, "HIT", "SENT");

            api.perform(as(OTHER_USER, post(NOTIFICATIONS + "/{id}/read", id)))
                    .andExpect(status().isNotFound());
            api.perform(as(OTHER_USER, delete(NOTIFICATIONS + "/{id}", id)))
                    .andExpect(status().isNotFound());
            api.perform(as(RECIPIENT, post(NOTIFICATIONS + "/{id}/read", id)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READ"));
            assertSearch(api, "MISS", "READ");

            api.perform(as(RECIPIENT, post(NOTIFICATIONS + "/{id}/read", id)))
                    .andExpect(status().isOk());
            assertSearch(api, "HIT", "READ");
            api.perform(as(RECIPIENT, delete(NOTIFICATIONS + "/{id}", id)))
                    .andExpect(status().isNoContent());
            api.perform(as(RECIPIENT, delete(NOTIFICATIONS + "/{id}", id)))
                    .andExpect(status().isNotFound());
            api.perform(as(RECIPIENT, get(NOTIFICATIONS + "/{id}", id)))
                    .andExpect(status().isNotFound());

            var history = assertHistory(app, id,
                    new ExpectedEvent("NOTIFICATION_CREATED", ADMIN, null),
                    new ExpectedEvent("NOTIFICATION_READ", RECIPIENT, null),
                    new ExpectedEvent("NOTIFICATION_DELETED", RECIPIENT, null));

            String historyApi = "/api/v1/audit/events/by-notification";
            String notificationId = Long.toString(id);
            api.perform(as(RECIPIENT, get(historyApi).param("notificationId", notificationId)))
                    .andExpect(status().isForbidden());
            var firstPage = api.perform(as(ADMIN, get(historyApi)
                            .param("notificationId", notificationId).param("limit", "2")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.events.length()").value(2))
                    .andExpect(jsonPath("$.events[0].eventId").value(history.get(0).getString("event_id")))
                    .andExpect(jsonPath("$.events[1].eventId").value(history.get(1).getString("event_id")))
                    .andReturn();
            String cursor = Document.parse(firstPage.getResponse().getContentAsString()).getString("nextCursor");
            assertThat(cursor).isNotBlank();
            api.perform(as(ADMIN, get(historyApi)
                            .param("notificationId", notificationId).param("limit", "2").param("cursor", cursor)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.events.length()").value(1))
                    .andExpect(jsonPath("$.events[0].eventId").value(history.get(2).getString("event_id")));
            api.perform(as(ADMIN, get(historyApi)
                            .param("notificationId", Long.toString(id + 1)).param("cursor", cursor)))
                    .andExpect(status().isBadRequest());
            api.perform(as(ADMIN, get(historyApi).param("notificationId", "bad")))
                    .andExpect(status().isBadRequest());

            var recipientApi = "/api/v1/audit/events/notifications";
            api.perform(as(RECIPIENT, get(recipientApi).param("username", RECIPIENT)))
                    .andExpect(status().isForbidden());
            api.perform(as(ADMIN, get(recipientApi).param("username", RECIPIENT)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.notifications[?(@.notificationId == '%s')].title", notificationId)
                            .value("Booking"))
                    .andExpect(jsonPath("$.notifications[?(@.notificationId == '%s')].lastEventType", notificationId)
                            .value("NOTIFICATION_DELETED"));
            api.perform(as(ADMIN, get(recipientApi).param("username", OTHER_USER)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.notifications.length()").value(0));
        }
    }

    @Test
    void recordsSystemDeliveryAndRuleChangesOnceEvenIfTheSourceEventIsReplayed() throws Exception {
        try (var app = openApplication()) {
            var mongo = app.getBean(MongoTemplate.class);
            mongo.save(new ProcessingRule(7L, "Automatic rule", OutboxEventType.ORDER_CONFIRMED,
                    List.of("confirmed"), 0L, null));
            mongo.save(new ProcessingRule(8L, "Manual rule", OutboxEventType.ORDER_CONFIRMED,
                    List.of("reviewed"), 0L, null));
            var source = OutboxEvent.builder().id(UUID.randomUUID()).username(RECIPIENT)
                    .eventType(OutboxEventType.ORDER_CONFIRMED).title("Booking").message("Order confirmed")
                    .createdAt(Instant.now()).build();
            app.getBean(OutboxEventRepository.class).insert(source);

            var notifications = mongo.getCollection("notifications");
            await().atMost(Duration.ofSeconds(15)).until(() ->
                    notifications.countDocuments(eq("sourceEventId", source.getId().toString())) == 1);
            long id = notifications.find(eq("sourceEventId", source.getId().toString())).first().getLong("_id");

            var api = api(app);
            for (int attempt = 0; attempt < 2; attempt++) {
                api.perform(as(ADMIN, post(ADMIN_NOTIFICATIONS + "/{id}/apply-rule", id))
                                .contentType(MediaType.APPLICATION_JSON).content("{\"ruleId\":8}"))
                        .andExpect(status().isOk());
            }
            api.perform(as(RECIPIENT, delete(NOTIFICATIONS + "/{id}", id)))
                    .andExpect(status().isNoContent());
            app.getBean(NotificationService.class).deliver(source);
            assertThat(notifications.countDocuments(eq("sourceEventId", source.getId().toString()))).isZero();
            assertThat(mongo.findById(7L, ProcessingRule.class).appliedCount()).isEqualTo(1);
            assertThat(mongo.findById(8L, ProcessingRule.class).appliedCount()).isEqualTo(1);

            assertHistory(app, id,
                    new ExpectedEvent("NOTIFICATION_CREATED", "system", null),
                    new ExpectedEvent("NOTIFICATION_RULE_APPLIED", "system", 7L),
                    new ExpectedEvent("NOTIFICATION_RULE_APPLIED", ADMIN, 8L),
                    new ExpectedEvent("NOTIFICATION_DELETED", RECIPIENT, null));
        }
    }

    @Test
    void keepsEventsPendingDuringCassandraOutageAndReplaysTheSameRowAfterRestart() throws Exception {
        long id;
        nodetool("disablebinary");
        try {
            try (var app = openApplication()) {
                var api = api(app);
                id = createNotification(api);
                api.perform(as(RECIPIENT, get(NOTIFICATIONS + "/{id}", id)))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SENT"));
                assertThat(outbox(app).find(eq("notificationId", id)).into(new ArrayList<>()))
                        .as("The event must be durable even while Cassandra is unreachable")
                        .singleElement().satisfies(event -> assertThat(event.get("deliveredAt")).isNull());
            }
        } finally {
            nodetool("enablebinary");
        }

        try (var app = openApplication()) {
            var created = new ExpectedEvent("NOTIFICATION_CREATED", ADMIN, null);
            var originalRows = assertHistory(app, id, created);

            // Model a crash after a successful CQL write but before the delivery acknowledgement.
            assertThat(outbox(app).updateOne(eq("notificationId", id), unset("deliveredAt")).getModifiedCount())
                    .isEqualTo(1);
            assertThat(assertHistory(app, id, created)).containsExactlyElementsOf(originalRows);
        }
    }

    @Test
    void recordsTheNextChangeOfAnExistingNotificationWithoutInventingItsHistory() throws Exception {
        try (var app = openApplication()) {
            long id = 100_000L;
            var createdAt = Date.from(Instant.now().minus(Duration.ofDays(1)));
            app.getBean(MongoTemplate.class).getCollection("notifications").insertOne(new Document("_id", id)
                    .append("userId", RECIPIENT).append("title", "Existing notification").append("text", "Text")
                    .append("categoryId", 1L).append("status", "SENT").append("createdAt", createdAt)
                    .append("updatedAt", createdAt).append("tags", List.of()).append("schemaVersion", 2));

            var api = api(app);
            api.perform(as(RECIPIENT, get(NOTIFICATIONS + "/{id}", id)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SENT"));
            api.perform(as(RECIPIENT, post(NOTIFICATIONS + "/{id}/read", id)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READ"));
            assertHistory(app, id, new ExpectedEvent("NOTIFICATION_READ", RECIPIENT, null));
        }
    }

    @Test
    void rollsBackAnUpdateWhenMongoRejectsTheAuditWrite() throws Exception {
        try (var app = openApplication()) {
            var api = api(app);
            long id = createNotification(api);
            var created = new ExpectedEvent("NOTIFICATION_CREATED", ADMIN, null);
            var before = assertHistory(app, id, created);

            var db = app.getBean(MongoTemplate.class).getDb();
            // MongoDB rejects the new READ event after the notification update starts.
            db.runCommand(new Document("collMod", OUTBOX)
                    .append("validator", new Document("eventType", new Document("$ne", "NOTIFICATION_READ"))));
            try {
                api.perform(as(RECIPIENT, post(NOTIFICATIONS + "/{id}/read", id)))
                        .andExpect(status().isInternalServerError());
                api.perform(as(RECIPIENT, get(NOTIFICATIONS + "/{id}", id)))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SENT"));
                assertThat(history(id)).containsExactlyElementsOf(before);
            } finally {
                db.runCommand(new Document("collMod", OUTBOX).append("validator", new Document()));
            }
            api.perform(as(RECIPIENT, post(NOTIFICATIONS + "/{id}/read", id)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READ"));
            assertHistory(app, id, created, new ExpectedEvent("NOTIFICATION_READ", RECIPIENT, null));
        }
    }

    private ConfigurableApplicationContext openApplication() {
        var app = new SpringApplicationBuilder(Main.class).web(WebApplicationType.NONE).run(
                "--spring.mongodb.uri=mongodb://%s:%d/lab3_test?replicaSet=rs0&directConnection=true"
                        .formatted(MONGO.getHost(), MONGO.getMappedPort(27017)),
                "--spring.data.redis.host=" + REDIS.getHost(), "--spring.data.redis.port=" + REDIS.getMappedPort(6379),
                "--app.redis-topology.nodes[0].id=primary", "--app.redis-topology.nodes[0].role=PRIMARY",
                "--app.redis-topology.nodes[0].host=" + REDIS.getHost(),
                "--app.redis-topology.nodes[0].port=" + REDIS.getMappedPort(6379),
                "--app.data-initializer.enabled=false",
                "--spring.cassandra.contact-points=" + CASSANDRA.getHost() + ":" + CASSANDRA.getMappedPort(9042),
                "--spring.cassandra.local-datacenter=datacenter1", "--spring.cassandra.keyspace-name=lab3");
        var mongo = app.getBean(MongoTemplate.class);
        mongo.save(User.builder().id(1L).username(ADMIN).password(PASSWORD).role(Role.ROLE_ADMIN).build());
        mongo.save(User.builder().id(2L).username(RECIPIENT).password(PASSWORD).build());
        mongo.save(User.builder().id(3L).username(OTHER_USER).password(PASSWORD).build());
        app.getBean(CategoryDbRepository.class).save(new Category(1L, "Bookings", "Test", Category.BOOKING_CODE));
        return app;
    }

    private MockMvc api(ConfigurableApplicationContext app) {
        return MockMvcBuilders.standaloneSetup(
                        app.getBean(NotificationController.class), app.getBean(AdminNotificationController.class),
                        app.getBean(NotificationAuditController.class))
                .setControllerAdvice(app.getBean(GlobalExceptionHandler.class))
                .addInterceptors(app.getBean(RoleAuthorizationInterceptor.class))
                .addFilters(app.getBean(SimpleAuthFilter.class))
                .build();
    }

    private MockHttpServletRequestBuilder as(String user, MockHttpServletRequestBuilder request) {
        return request.header("X-Username", user).header("X-Password", PASSWORD);
    }

    private long createNotification(MockMvc api) throws Exception {
        var result = api.perform(as(ADMIN, post(ADMIN_NOTIFICATIONS)).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"userId":"reader","title":"Booking","text":"Booking update","categoryId":1}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("SENT"))
                .andExpect(jsonPath("$.actionLog").doesNotExist()).andReturn();
        return Document.parse(result.getResponse().getContentAsString()).get("id", Number.class).longValue();
    }

    private void assertSearch(MockMvc api, String cacheStatus, String notificationStatus) throws Exception {
        api.perform(as(RECIPIENT, get(NOTIFICATIONS + "/search")).param("size", "1"))
                .andExpect(status().isOk()).andExpect(header().string("X-Cache", cacheStatus))
                .andExpect(jsonPath("$.items[0].status").value(notificationStatus));
    }

    private List<Document> assertHistory(ConfigurableApplicationContext app, long id, ExpectedEvent... expected)
            throws Exception {
        var filter = eq("notificationId", id);
        var queue = outbox(app);
        assertThat(queue.countDocuments(filter)).as("Committed audit events for notification %s", id)
                .isEqualTo(expected.length);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(queue.countDocuments(and(filter, eq("deliveredAt", null))))
                        .as("Pending events for notification %s", id).isZero());

        var rows = history(id);
        assertThat(rows).hasSize(expected.length);
        assertThat(rows).extracting(row -> new ExpectedEvent(
                        row.getString("event_type"), row.getString("actor_id"),
                        row.get("rule_id") instanceof Number ruleId ? ruleId.longValue() : null))
                .containsExactlyInAnyOrder(expected);
        assertThat(rows).extracting(row -> UUID.fromString(row.getString("event_id"))).doesNotHaveDuplicates();
        var timestamps = queue.find(filter).map(event -> event.getDate("occurredAt").getTime())
                .into(new ArrayList<>());
        assertThat(rows).extracting(row -> row.get("occurred_at_ms", Number.class).longValue())
                .containsExactlyInAnyOrderElementsOf(timestamps);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.getString("user_id")).isEqualTo(RECIPIENT);
        });
        return rows;
    }

    private MongoCollection<Document> outbox(ConfigurableApplicationContext app) {
        return app.getBean(MongoTemplate.class).getCollection(OUTBOX);
    }

    private List<Document> history(long id) throws Exception {
        return cql("""
                SELECT JSON event_id, event_type, actor_id, user_id, rule_id,
                            toUnixTimestamp(occurred_at) AS occurred_at_ms
                FROM %s WHERE notification_id = %d
                """.formatted(HISTORY, id)).lines().map(String::strip)
                .filter(line -> line.startsWith("{")).map(Document::parse).toList();
    }

    private static String cql(String statement) throws Exception {
        var result = CASSANDRA.execInContainer("cqlsh", "--connect-timeout=5", "--request-timeout=10", "-e", statement);
        assertThat(result.getExitCode()).as("CQL failure: %s", result.getStderr()).isZero();
        return result.getStdout();
    }

    private void nodetool(String command) throws Exception {
        var result = CASSANDRA.execInContainer("nodetool", command);
        assertThat(result.getExitCode()).as("nodetool %s: %s", command, result.getStderr()).isZero();
    }

    private record ExpectedEvent(String type, String actorId, Long ruleId) {
    }
}
