package org.seitmolabs.modules.notification.repositories;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.seitmolabs.common.exceptions.GlobalExceptionHandler;
import org.seitmolabs.modules.auth.authorization.RoleAuthorizationInterceptor;
import org.seitmolabs.modules.auth.filters.SimpleAuthFilter;
import org.seitmolabs.modules.booking.order.config.BookingMongoConfiguration;
import org.seitmolabs.modules.categories.domain.Category;
import org.seitmolabs.modules.categories.repositories.CategoryDbRepository;
import org.seitmolabs.modules.notification.domain.ProcessingRule;
import org.seitmolabs.modules.notification.controller.AdminNotificationController;
import org.seitmolabs.modules.notification.controller.AdminNotificationAnalyticsController;
import org.seitmolabs.modules.notification.controller.NotificationController;
import org.seitmolabs.modules.notification.factory.NotificationFactory;
import org.seitmolabs.modules.notification.outbox.domain.OutboxEvent;
import org.seitmolabs.modules.notification.outbox.domain.OutboxEventType;
import org.seitmolabs.modules.notification.service.NotificationService;
import org.seitmolabs.modules.notification.service.NotificationAnalyticsService;
import org.seitmolabs.modules.notification.service.NotificationServiceImpl;
import org.seitmolabs.modules.user.domain.User;
import org.seitmolabs.modules.user.enums.Role;
import org.seitmolabs.modules.user.repository.UserRepository;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.repository.config.EnableMongoRepositories;
import org.redisson.api.RedissonClient;
import org.redisson.spring.data.connection.RedissonConnectionFactory;
import org.seitmolabs.RedisTestSupport;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers(disabledWithoutDocker = true)
class NotificationMongoIntegrationTest {

    private static final String DATABASE = "notifications_test";
    private static final String CURRENT_USER = SimpleAuthFilter.CURRENT_USER_ATTRIBUTE;

    @Container
    private static final GenericContainer<?> MONGO = new GenericContainer<>(DockerImageName.parse("mongo:8.0"))
            .withExposedPorts(27017)
            .withCommand("mongod", "--replSet", "rs0", "--bind_ip_all");

    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:8.10.1-alpine"))
            .withExposedPorts(6379);

    @BeforeAll
    static void initializeReplicaSet() throws Exception {
        var result = MONGO.execInContainer("mongosh", "--quiet", "--eval",
                "rs.initiate({ _id: 'rs0', members: [{ _id: 0, host: 'localhost:27017' }] })");
        assertThat(result.getExitCode()).withFailMessage(result.getStderr()).isZero();
    }

    private String mongoUri() {
        return "mongodb://%s:%d/?replicaSet=rs0&directConnection=true"
                .formatted(MONGO.getHost(), MONGO.getMappedPort(27017));
    }

    @Test
    void preservesNotificationApiAndDeduplicatesDeliveryAcrossRestarts() throws Exception {
        User recipient = new User();
        recipient.setUsername("client01");
        User admin = new User();
        admin.setUsername("admin");
        OutboxEvent event = OutboxEvent.builder().id(UUID.randomUUID()).username("client01")
                .eventType(OutboxEventType.ORDER_CONFIRMED)
                .title("Заказ подтверждён").message("Заказ №1").build();

        try (MongoClient client = MongoClients.create(mongoUri())) {
            var notifications = client.getDatabase(DATABASE).getCollection("notifications");
            notifications.insertOne(new Document("_id", 41L).append("userId", "other-user"));

            try (var context = openContext(client, DATABASE, recipient)) {
                var service = context.getBean(NotificationService.class);
                var api = MockMvcBuilders.standaloneSetup(new NotificationController(service)).build();
                var redis = context.getBean(StringRedisTemplate.class);
                String searchKeys = "notification:search:v1:*";
                var previousKeys = redis.keys(searchKeys);
                assertSearch(api, recipient, "MISS", 0);
                assertSearch(api, recipient, "HIT", 0);
                assertThat(redis.keys(searchKeys)).filteredOn(key -> !previousKeys.contains(key)).singleElement()
                        .satisfies(key -> assertThat(redis.getExpire(key)).isBetween(1L, 60L));
                MockMvcBuilders.standaloneSetup(new AdminNotificationController(service)).build()
                        .perform(post("/api/v1/admin/notifications").contentType(MediaType.APPLICATION_JSON)
                                .requestAttr(CURRENT_USER, admin)
                                .content("""
                                        {"userId":"client01","title":"Заголовок","text":"Текст","categoryId":1}
                                        """))
                        .andExpect(status().isCreated())
                        .andExpect(jsonPath("$.id").value(42))
                        .andExpect(jsonPath("$.status").value("SENT"))
                        .andExpect(jsonPath("$.updatedAt").doesNotExist())
                        .andExpect(jsonPath("$.actionLog").doesNotExist());
                assertSearch(api, recipient, "MISS", 1);
                service.deliver(event);
                assertSearch(api, recipient, "MISS", 2);
                service.deliver(event);
                assertSearch(api, recipient, "HIT", 2);
            }

            try (var context = openContext(client, DATABASE, recipient)) {
                var service = context.getBean(NotificationService.class);
                service.deliver(event);
                var adminApi = MockMvcBuilders.standaloneSetup(new AdminNotificationController(service))
                        .setControllerAdvice(new GlobalExceptionHandler()).build();
                var api = MockMvcBuilders.standaloneSetup(new NotificationController(service)).build();
                assertSearch(api, recipient, "MISS", 2);
                var rules = client.getDatabase(DATABASE).getCollection("processing_rules");
                rules.insertOne(confirmationRule());
                api.perform(get("/api/v1/notifications").requestAttr(CURRENT_USER, recipient))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.length()").value(2));
                api.perform(get("/api/v1/notifications/42").requestAttr(CURRENT_USER, recipient))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("SENT"));
                api.perform(post("/api/v1/notifications/42/read").requestAttr(CURRENT_USER, recipient))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("READ"));
                api.perform(get("/api/v1/notifications/search").requestAttr(CURRENT_USER, recipient))
                        .andExpect(status().isOk()).andExpect(header().string("X-Cache", "MISS"))
                        .andExpect(jsonPath("$.items[?(@.id == 42)].status").value("READ"));
                api.perform(post("/api/v1/notifications/42/read").requestAttr(CURRENT_USER, recipient))
                        .andExpect(status().isOk());
                assertSearch(api, recipient, "HIT", 2);
                var manual = notifications.find(new Document("_id", 42L)).first();
                assertThat(manual.getList("actionLog", Document.class)).satisfiesExactly(
                        entry -> assertJournalEntry(entry, "CREATED", "admin"),
                        entry -> assertJournalEntry(entry, "READ", "client01"));
                assertThat(manual.getDate("updatedAt")).isEqualTo(
                        manual.getList("actionLog", Document.class).getLast().getDate("at"));

                adminApi.perform(post("/api/v1/admin/notifications/42/apply-rule").requestAttr(CURRENT_USER, admin)
                                .contentType(MediaType.APPLICATION_JSON).content("{\"ruleId\":7}"))
                        .andExpect(status().isBadRequest());

                var source = new Document("sourceEventId", event.getId().toString());
                long systemNotificationId = notifications.find(source).first().getLong("_id");
                var applyRule = post("/api/v1/admin/notifications/{id}/apply-rule", systemNotificationId)
                        .requestAttr(CURRENT_USER, admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ruleId\":7}");
                adminApi.perform(applyRule).andExpect(status().isOk());
                api.perform(get("/api/v1/notifications/search").requestAttr(CURRENT_USER, recipient))
                        .andExpect(status().isOk()).andExpect(header().string("X-Cache", "MISS"))
                        .andExpect(jsonPath("$.items[?(@.id == %d)].processingRuleId", systemNotificationId).value(7));
                adminApi.perform(applyRule).andExpect(status().isOk());
                assertSearch(api, recipient, "HIT", 2);
                var processed = notifications.find(source).first();
                assertThat(processed.getList("tags", String.class)).containsExactly("booking", "confirmed");
                assertThat(processed.getLong("processingRuleId")).isEqualTo(7L);
                assertThat(processed.getList("actionLog", Document.class)).satisfiesExactly(
                        entry -> assertJournalEntry(entry, "CREATED", "system"),
                        entry -> {
                            assertJournalEntry(entry, "RULE_APPLIED", "admin");
                            assertThat(entry.getLong("processingRuleId")).isEqualTo(7L);
                        });
                assertThat(processed.getDate("updatedAt")).isEqualTo(
                        processed.getList("actionLog", Document.class).getLast().getDate("at"));
                var rule = rules.find(new Document("_id", 7L)).first();
                assertThat(rule.getLong("appliedCount")).isEqualTo(1L);
                assertThat(rule.getDate("lastAppliedAt")).isEqualTo(processed.getDate("updatedAt"));
                api.perform(delete("/api/v1/notifications/42").requestAttr(CURRENT_USER, recipient))
                        .andExpect(status().isNoContent());
                assertSearch(api, recipient, "MISS", 1);
            }

            assertThat(notifications.countDocuments(new Document("_id", 42L))).isZero();
            assertThat(notifications.countDocuments(new Document("sourceEventId", event.getId().toString())))
                    .isEqualTo(1);
        }
    }

    @Test
    void appliesEachConfiguredRuleOnDeliveryAndCountsEachEventOnce() throws Exception {
        String database = DATABASE + "_automatic_rules";
        User recipient = new User();
        recipient.setUsername("reader");
        try (MongoClient client = MongoClients.create(mongoUri());
             var context = openContext(client, database, recipient)) {
            var service = context.getBean(NotificationService.class);
            var db = client.getDatabase(database);
            var rules = db.getCollection("processing_rules");
            var notifications = db.getCollection("notifications");
            var cases = List.of(
                    new ProcessingRule(7L, "Подтверждение", OutboxEventType.ORDER_CONFIRMED,
                            List.of("booking", "confirmed"), 0L, null),
                    new ProcessingRule(8L, "Отмена", OutboxEventType.ORDER_CANCELLED,
                            List.of("booking", "cancelled"), 0L, null),
                    new ProcessingRule(9L, "Удержание", OutboxEventType.SEAT_HOLD_CREATED,
                            List.of("booking", "seat-hold"), 0L, null));
            for (var rule : cases) {
                var ruleId = new Document("_id", rule.id());
                rules.insertOne(new Document(ruleId).append("name", rule.name())
                        .append("eventType", rule.eventType().name())
                        .append("tagsToAdd", rule.tagsToAdd()).append("appliedCount", rule.appliedCount()));
                var event = ruleEvent(recipient, rule.eventType());
                var source = new Document("sourceEventId", event.getId().toString());

                service.deliver(event);
                service.deliver(event);

                var notification = notifications.find(source).first();
                assertThat(notification.getLong("processingRuleId")).isEqualTo(rule.id());
                assertThat(notification.getList("tags", String.class)).containsExactlyElementsOf(rule.tagsToAdd());
                assertThat(notification.getList("actionLog", Document.class)).satisfiesExactly(
                        entry -> assertJournalEntry(entry, "CREATED", "system"),
                        entry -> {
                            assertJournalEntry(entry, "RULE_APPLIED", "system");
                            assertThat(entry.getLong("processingRuleId")).isEqualTo(rule.id());
                        });
                assertThat(rules.find(ruleId).first().getLong("appliedCount")).isEqualTo(1L);

                service.delete(notification.getLong("_id"), recipient.getUsername());
                service.deliver(event);
                assertThat(notifications.countDocuments(source)).isZero();
                assertThat(rules.find(ruleId).first().getLong("appliedCount")).isEqualTo(1L);
            }
        }
    }

    @Test
    void rollsBackDeliveryWhenMongoRejectsTheRuleUpdate() throws Exception {
        String database = DATABASE + "_rule_rollback";
        User recipient = new User();
        recipient.setUsername("reader");
        try (MongoClient client = MongoClients.create(mongoUri());
             var context = openContext(client, database, recipient)) {
            var db = client.getDatabase(database);
            var rules = db.getCollection("processing_rules");
            rules.insertOne(confirmationRule().append("appliedCount", 0L));
            // Reject the increment after the notification has been inserted in the transaction.
            db.runCommand(new Document("collMod", "processing_rules").append("validator",
                    new Document("appliedCount", new Document("$lte", 0))));
            var service = context.getBean(NotificationService.class);
            var event = ruleEvent(recipient, OutboxEventType.ORDER_CONFIRMED);
            var notifications = db.getCollection("notifications");
            var source = new Document("sourceEventId", event.getId().toString());
            var ruleId = new Document("_id", 7L);
            var ruleBefore = rules.find(ruleId).first();

            assertThatThrownBy(() -> service.deliver(event))
                    .rootCause().isInstanceOfSatisfying(MongoWriteException.class,
                            error -> assertThat(error.getCode()).isEqualTo(121));
            assertThat(notifications.find(source).first()).isNull();
            assertThat(rules.find(ruleId).first()).isEqualTo(ruleBefore);

            // The rolled-back delivery can be retried after the rule becomes writable.
            db.runCommand(new Document("collMod", "processing_rules").append("validator", new Document()));
            service.deliver(event);
            assertThat(notifications.countDocuments(source)).isEqualTo(1);
            assertThat(rules.find(ruleId).first().getLong("appliedCount")).isEqualTo(1L);
        }
    }

    private OutboxEvent ruleEvent(User recipient, OutboxEventType eventType) {
        return OutboxEvent.builder().id(UUID.randomUUID()).username(recipient.getUsername())
                .eventType(eventType).title("Бронирование").message("Обновление бронирования").build();
    }

    @Test
    void searchesOwnNotificationsWithNestedMatchesAndStablePages() throws Exception {
        String database = DATABASE + "_search";
        User recipient = new User();
        recipient.setUsername("reader");
        Date from = Date.from(Instant.parse("2026-10-08T10:00:00Z"));
        Date to = Date.from(Instant.parse("2026-10-09T10:00:00Z"));
        try (MongoClient client = MongoClients.create(mongoUri())) {
            var notifications = client.getDatabase(database).getCollection("notifications");
            notifications.insertMany(List.of(
                    searchFixture(1L, "reader", from),
                    searchFixture(2L, "reader", from).append("updatedAt", from),
                    searchFixture(3L, "other-reader", from),
                    searchFixture(4L, "reader", from).append("updatedAt", to),
                    searchFixture(5L, "reader", from).append("tags", List.of("cancelled"))
            ));

            try (var context = openContext(client, database, recipient)) {
                var api = MockMvcBuilders.standaloneSetup(new NotificationController(context.getBean(NotificationService.class)))
                        .setControllerAdvice(new GlobalExceptionHandler()).build();
                for (int page = 0; page < 2; page++) {
                    api.perform(get("/api/v1/notifications/search").requestAttr(CURRENT_USER, recipient)
                                    .param("processingRuleId", "7").param("categoryId", "1").param("status", "READ")
                                    .param("tag", "booking").param("actionType", "RULE_APPLIED").param("actorId", "admin")
                                    .param("updatedFrom", from.toInstant().toString()).param("updatedTo", to.toInstant().toString())
                                    .param("page", Integer.toString(page)).param("size", "1").param("userId", "other-reader"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.items[0].id").value(2 - page))
                            .andExpect(jsonPath("$.items[0].updatedAt").exists())
                            .andExpect(jsonPath("$.items[0].actionLog").doesNotExist())
                            .andExpect(jsonPath("$.page").value(page))
                            .andExpect(jsonPath("$.totalElements").value(2))
                            .andExpect(jsonPath("$.totalPages").value(2));
                }
                api.perform(get("/api/v1/notifications/search").requestAttr(CURRENT_USER, recipient)
                                .param("actionType", "READ").param("actorId", "admin"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.items.length()").value(0));
                api.perform(get("/api/v1/notifications/search").requestAttr(CURRENT_USER, recipient)
                                .param("sort", "CREATED_AT_ASC").param("size", "1"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.items[0].id").value(1));
                api.perform(get("/api/v1/notifications/search").requestAttr(CURRENT_USER, recipient)
                                .param("size", "101"))
                        .andExpect(status().isBadRequest());
                api.perform(get("/api/v1/notifications/search").requestAttr(CURRENT_USER, recipient)
                                .param("updatedFrom", to.toInstant().toString()).param("updatedTo", from.toInstant().toString()))
                        .andExpect(status().isBadRequest());
            }
            assertThat(notifications.find(new Document("_id", 1L)).first().getDate("updatedAt")).isEqualTo(from);
            assertThat(notifications.find(new Document("_id", 4L)).first().getDate("updatedAt")).isEqualTo(to);
        }
    }

    private Document confirmationRule() {
        return new Document("_id", 7L)
                .append("name", "Подтверждение бронирования")
                .append("eventType", OutboxEventType.ORDER_CONFIRMED.name())
                .append("tagsToAdd", List.of("booking", "confirmed"));
    }

    @Test
    void migratesLegacyTagsTwiceAndRejectsInvalidWrites() {
        try (MongoClient client = MongoClients.create(mongoUri())) {
            var db = client.getDatabase(DATABASE + "_tag_migration");
            var collection = db.getCollection("notifications");
            var journal = List.of(new Document("type", "CREATED"));
            var current = new Document("_id", 5L).append("schemaVersion", 2).append("tags", List.of("kept"));
            collection.insertMany(List.of(
                    new Document("_id", 1L).append("tag", "booking").append("actionLog", journal),
                    new Document("_id", 2L).append("tag", " booking ").append("tags", List.of("confirmed")),
                    new Document("_id", 3L).append("tag", "booking").append("tags", List.of("booking")),
                    new Document("_id", 4L),
                    current,
                    new Document("_id", 6L).append("tag", " ").append("tags", null)));

            assertThat(NotificationTagsMigration.migrate(collection)).isEqualTo(5);
            NotificationTagsMigration.installValidator(db);
            assertThat(NotificationTagsMigration.migrate(collection)).isZero();

            var single = collection.find(new Document("_id", 1L)).first();
            assertThat(single).containsEntry("tags", List.of("booking"))
                    .containsEntry("actionLog", journal).containsEntry("schemaVersion", 2).doesNotContainKey("tag");
            assertThat(collection.find(new Document("_id", 2L)).first())
                    .containsEntry("tags", List.of("confirmed", "booking")).doesNotContainKey("tag");
            assertThat(collection.find(new Document("_id", 3L)).first()).containsEntry("tags", List.of("booking"));
            assertThat(collection.find(new Document("_id", 4L)).first()).containsEntry("tags", List.of());
            assertThat(collection.find(new Document("_id", 5L)).first()).isEqualTo(current);
            assertThat(collection.find(new Document("_id", 6L)).first()).containsEntry("tags", List.of());

            assertThatThrownBy(() -> collection.insertOne(new Document("schemaVersion", 2).append("tags", "booking")))
                    .isInstanceOfSatisfying(MongoWriteException.class, error -> assertThat(error.getCode()).isEqualTo(121));
            assertThatThrownBy(() -> collection.insertOne(new Document("schemaVersion", 2).append("tags", List.of())
                    .append("tag", "booking")))
                    .isInstanceOfSatisfying(MongoWriteException.class, error -> assertThat(error.getCode()).isEqualTo(121));
            collection.insertOne(new Document("schemaVersion", 2).append("tags", List.of("booking")));
        }
    }

    @Test
    void reportsMalformedLegacyTagsWithoutOverwritingThem() {
        try (MongoClient client = MongoClients.create(mongoUri())) {
            var collection = client.getDatabase(DATABASE + "_invalid_tags").getCollection("notifications");
            var valid = new Document("_id", 1L).append("tag", "booking");
            var invalid = new Document("_id", 2L).append("tags", "booking");
            collection.insertMany(List.of(valid, invalid));
            assertThatThrownBy(() -> NotificationTagsMigration.migrate(collection))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("[2]");
            assertThat(collection.find(new Document("_id", 1L)).first()).isEqualTo(valid);
            assertThat(collection.find(new Document("_id", 2L)).first()).isEqualTo(invalid);
        }
    }

    @Test
    void aggregatesFirstReadTimeAcrossRecipientsForAdmins() throws Exception {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        Instant created = today.atStartOfDay().toInstant(ZoneOffset.UTC).plusSeconds(3600);
        User admin = new User();
        admin.setRole(Role.ROLE_ADMIN);
        User reader = new User();
        reader.setRole(Role.ROLE_USER);
        try (MongoClient client = MongoClients.create(mongoUri())) {
            String database = DATABASE + "_analytics";
            client.getDatabase(database).getCollection("notifications").insertMany(List.of(
                    analyticsFixture("alice", created, List.of(
                            readAction(created.plusSeconds(90)), readAction(created.plusSeconds(30)),
                            readAction(created.minusSeconds(1))))
                            .append("tags", List.of("booking", "booking", "confirmed", "", "  ")),
                    analyticsFixture("bob", created.minusSeconds(86400),
                            List.of(readAction(created.minusSeconds(86400).plusSeconds(90))))
                            .append("tags", List.of("cancelled", "booking")),
                    analyticsFixture("bob", created, List.of(new Document("type", "READ"))),
                    analyticsFixture("alice", created.minusSeconds(8 * 86400L), List.of())
                            .append("tags", List.of("outside-period"))
            ));
            var service = new NotificationAnalyticsService(new MongoTemplate(
                    new SimpleMongoClientDatabaseFactory(client, database)));
            var api = MockMvcBuilders.standaloneSetup(new AdminNotificationAnalyticsController(service))
                    .addInterceptors(new RoleAuthorizationInterceptor())
                    .setControllerAdvice(new GlobalExceptionHandler()).build();
            String endpoint = "/api/v1/admin/notifications/analytics/read-times";
            api.perform(get(endpoint).param("days", "7").requestAttr(CURRENT_USER, admin))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.summary.totalCount").value(3))
                    .andExpect(jsonPath("$.summary.readCount").value(2))
                    .andExpect(jsonPath("$.summary.averageMs").value(60_000.0))
                    .andExpect(jsonPath("$.byDay[0].day").value(today.toString()))
                    .andExpect(jsonPath("$.byDay[0].averageMs").value(30_000.0))
                    .andExpect(jsonPath("$.byDay[1].averageMs").value(90_000.0))
                    .andExpect(jsonPath("$.topTags.length()").value(3))
                    .andExpect(jsonPath("$.topTags[0].tag").value("booking"))
                    .andExpect(jsonPath("$.topTags[0].count").value(2))
                    .andExpect(jsonPath("$.topTags[1].tag").value("cancelled"))
                    .andExpect(jsonPath("$.topTags[1].count").value(1))
                    .andExpect(jsonPath("$.topTags[2].tag").value("confirmed"))
                    .andExpect(jsonPath("$.topTags[2].count").value(1));
            api.perform(get(endpoint).param("days", "91").requestAttr(CURRENT_USER, admin))
                    .andExpect(status().isBadRequest());
            api.perform(get(endpoint).requestAttr(CURRENT_USER, reader)).andExpect(status().isForbidden());
            assertThat(new NotificationAnalyticsService(new MongoTemplate(
                    new SimpleMongoClientDatabaseFactory(client, database + "_empty"))).readTimes(7).summary().totalCount())
                    .isZero();
        }
    }

    private Document analyticsFixture(String userId, Instant createdAt, List<Document> actions) {
        return new Document("userId", userId).append("createdAt", Date.from(createdAt)).append("actionLog", actions);
    }

    private Document readAction(Instant readAt) {
        return new Document("type", "READ").append("at", Date.from(readAt));
    }

    private Document searchFixture(long id, String userId, Date createdAt) {
        return new Document("_id", id)
                .append("userId", userId)
                .append("categoryId", 1L)
                .append("status", "READ")
                .append("processingRuleId", 7L)
                .append("createdAt", createdAt)
                .append("tags", List.of("booking", "confirmed"))
                .append("actionLog", List.of(
                        new Document("type", "RULE_APPLIED").append("actorId", "admin"),
                        new Document("type", "READ").append("actorId", userId)));
    }

    private void assertJournalEntry(Document entry, String type, String actorId) {
        assertThat(entry.getString("type")).isEqualTo(type);
        assertThat(entry.getString("actorId")).isEqualTo(actorId);
        assertThat(entry.getDate("at")).isNotNull();
    }

    private void assertSearch(MockMvc api, User recipient, String cacheStatus, int total) throws Exception {
        api.perform(get("/api/v1/notifications/search").requestAttr(CURRENT_USER, recipient))
                .andExpect(status().isOk()).andExpect(header().string("X-Cache", cacheStatus))
                .andExpect(jsonPath("$.totalElements").value(total));
    }

    private AnnotationConfigApplicationContext openContext(MongoClient client, String database, User recipient) {
        var users = mock(UserRepository.class);
        when(users.findByUsername(recipient.getUsername())).thenReturn(Optional.of(recipient));
        var categories = mock(CategoryDbRepository.class);
        when(categories.findBySystemCode(Category.BOOKING_CODE))
                .thenReturn(Optional.of(new Category(1L, "Бронирование", "Описание", Category.BOOKING_CODE)));
        var context = new AnnotationConfigApplicationContext();
        context.registerBean(MongoDatabaseFactory.class, () -> new SimpleMongoClientDatabaseFactory(client, database));
        context.registerBean(MongoTemplate.class, () -> new MongoTemplate(context.getBean(MongoDatabaseFactory.class)));
        context.registerBean(RedissonClient.class,
                () -> RedisTestSupport.client(REDIS.getHost(), REDIS.getMappedPort(6379)),
                bean -> bean.setDestroyMethodName("shutdown"));
        context.registerBean(RedissonConnectionFactory.class,
                () -> new RedissonConnectionFactory(context.getBean(RedissonClient.class)));
        context.registerBean(StringRedisTemplate.class,
                () -> new StringRedisTemplate(context.getBean(RedissonConnectionFactory.class)));
        context.registerBean(JsonMapper.class, () -> JsonMapper.builder().findAndAddModules().build());
        context.registerBean(UserRepository.class, () -> users);
        context.registerBean(CategoryDbRepository.class, () -> categories);
        context.register(NotificationMongoConfiguration.class, BookingMongoConfiguration.class,
                NotificationSearchCache.class, NotificationFactory.class, NotificationServiceImpl.class, Repositories.class);
        context.refresh();
        return context;
    }

    @TestConfiguration(proxyBeanMethods = false)
    @ImportAutoConfiguration(TransactionAutoConfiguration.class)
    @EnableMongoRepositories(basePackageClasses = MongoNotificationRepository.class)
    static class Repositories {
    }
}
