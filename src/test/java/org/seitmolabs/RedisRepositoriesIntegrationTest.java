package org.seitmolabs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.seitmolabs.modules.booking.hold.domain.SeatHold;
import org.seitmolabs.modules.booking.hold.repository.SeatHoldRepository;
import org.seitmolabs.modules.booking.hold.repository.HoldOutboxRepository;
import org.seitmolabs.modules.booking.hold.service.HoldOutboxProcessor;
import org.seitmolabs.modules.categories.domain.Category;
import org.seitmolabs.modules.categories.repositories.CategoryCacheRepository;
import org.seitmolabs.modules.consistency.topology.RedisNodeRegistry;
import org.seitmolabs.modules.consistency.topology.RedisNodeClient;
import org.seitmolabs.modules.consistency.topology.RedisNodeRole;
import org.seitmolabs.modules.consistency.topology.RedisTopologyProperties;
import org.seitmolabs.modules.consistency.topology.RedisReplicaReader;
import org.seitmolabs.modules.consistency.service.ReplicationTopologyService;
import org.seitmolabs.modules.notification.domain.Notification;
import org.seitmolabs.modules.notification.domain.NotificationStatus;
import org.seitmolabs.modules.notification.repositories.NotificationRepository;
import org.seitmolabs.modules.notification.outbox.domain.OutboxEvent;
import org.seitmolabs.modules.notification.outbox.factory.OutboxEventFactory;
import org.seitmolabs.modules.notification.service.NotificationService;
import org.springframework.data.redis.RedisSystemException;
import org.redisson.api.RedissonClient;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.spring.data.connection.RedissonConnectionFactory;
import org.seitmolabs.modules.consistency.topology.RedisSessions;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import tools.jackson.databind.json.JsonMapper;

@Testcontainers
class RedisRepositoriesIntegrationTest {

    private static final Network NETWORK = Network.newNetwork();

    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>(
            DockerImageName.parse("redis:8.10.1-alpine")
    ).withExposedPorts(6379).withNetwork(NETWORK).withNetworkAliases("redis-primary")
            .withCommand("redis-server", "--repl-diskless-sync-delay", "0");

    @Container
    private static final GenericContainer<?> REPLICA = new GenericContainer<>(
            DockerImageName.parse("redis:8.10.1-alpine")
    ).withExposedPorts(6379).withNetwork(NETWORK);

    private static RedissonClient client;
    private static RedisSessions sessions;
    private static StringRedisTemplate redisTemplate;
    private static JsonMapper jsonMapper;
    private static RedisReplicaReader reader;

    @BeforeAll
    static void connect() {
        client = RedisTestSupport.client(REDIS.getHost(), REDIS.getMappedPort(6379));
        sessions = new RedisSessions(client);
        redisTemplate = new StringRedisTemplate(new RedissonConnectionFactory(client));
        jsonMapper = JsonMapper.builder().findAndAddModules().build();

        RedisNodeRegistry registry = mock(RedisNodeRegistry.class);
        when(registry.replicas()).thenReturn(List.of());
        var primary = mock(RedisNodeClient.class);
        when(primary.template()).thenReturn(redisTemplate);
        when(registry.primary()).thenReturn(primary);

        reader = new RedisReplicaReader(registry);
    }

    @AfterAll
    static void disconnect() {
        client.shutdown();
    }

    @BeforeEach
    void clearRedis() {
        RedisConnection connection = redisTemplate.getConnectionFactory().getConnection();
        try {
            connection.serverCommands().flushDb();
        } finally {
            connection.close();
        }
    }

    @Test
    void storesNotificationAndUserIndexTogether() {

        NotificationRepository repository = new NotificationRepository(reader, redisTemplate, jsonMapper);


        Long id = repository.nextId();

        Notification notification = new Notification(
                id,
                "client01",
                "Начало сеанса",
                "Фильм начнётся через 15 минут",
                1L,
                NotificationStatus.SENT,
                Instant.parse("2026-10-08T10:00:00Z"),
                null
        );

        repository.save(notification);

        assertThat(repository.findById(id)).contains(notification);
        assertThat(repository.findIdsByUserId("client01")).containsExactly(id);
    }

    @Test
    void createsHoldAllSeatKeysAndMatchingEventTogether() {
        var holds = new SeatHoldRepository(redisTemplate, jsonMapper, sessions);
        var outbox = new HoldOutboxRepository(redisTemplate, jsonMapper);
        SeatHold hold = hold("hold-1", List.of(10L, 11L));
        OutboxEvent event = event(hold);

        assertThat(holds.createWithEvent(hold, event)).isTrue();

        assertThat(holds.findById(hold.id())).contains(hold);
        assertThat(holds.isHeld(5L, 10L)).isTrue();
        assertThat(holds.isHeld(5L, 11L)).isTrue();
        for (String key : holds.keys(hold)) {
            assertThat(redisTemplate.getExpire(key, TimeUnit.MILLISECONDS))
                    .isPositive().isLessThanOrEqualTo(60_000L);
        }
        var records = outbox.findAfter("0-0");
        assertThat(records).hasSize(1);
        assertThat(outbox.deserialize(records.getFirst()))
                .usingRecursiveComparison().isEqualTo(event);
        assertThat(redisTemplate.getExpire(HoldOutboxRepository.STREAM_KEY))
                .isEqualTo(-1L);
    }

    @Test
    void conflictingHoldCreatesNeitherPartialSeatKeysNorEvent() {
        var holds = new SeatHoldRepository(redisTemplate, jsonMapper, sessions);
        var outbox = new HoldOutboxRepository(redisTemplate, jsonMapper);
        SeatHold first = hold("hold-1", List.of(10L, 11L));
        SeatHold conflicting = hold("hold-2", List.of(11L, 12L));
        OutboxEvent firstEvent = event(first);

        assertThat(holds.createWithEvent(first, firstEvent)).isTrue();
        assertThat(holds.createWithEvent(conflicting, event(conflicting))).isFalse();

        assertThat(holds.findById(first.id())).contains(first);
        assertThat(holds.findById(conflicting.id())).isEmpty();
        assertThat(holds.isHeld(5L, 12L)).isFalse();
        assertThat(redisTemplate.opsForValue().get("seat-hold:5:11"))
                .isEqualTo(first.id());
        var records = outbox.findAfter("0-0");
        assertThat(records).hasSize(1);
        assertThat(outbox.deserialize(records.getFirst()).getId())
                .isEqualTo(firstEvent.getId());
    }

    @Test
    void holdExpiresButUndeliveredEventRemains() throws InterruptedException {
        var holds = new SeatHoldRepository(redisTemplate, jsonMapper, sessions);
        var outbox = new HoldOutboxRepository(redisTemplate, jsonMapper);
        Instant now = Instant.now();
        SeatHold hold = new SeatHold("hold-1", 1L, 5L, List.of(10L, 11L),
                now, now.plusSeconds(2));
        OutboxEvent event = event(hold);

        assertThat(holds.createWithEvent(hold, event)).isTrue();

        // Bounded polling checks actual expiry without assuming exact Redis timing.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (redisTemplate.countExistingKeys(holds.keys(hold)) > 0
                && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }

        assertThat(redisTemplate.countExistingKeys(holds.keys(hold))).isZero();
        var records = outbox.findAfter("0-0");
        assertThat(records).hasSize(1);
        assertThat(outbox.deserialize(records.getFirst()).getId()).isEqualTo(event.getId());
    }

    @Test
    void expiredHoldCreatesNeitherSeatKeysNorEvent() {
        var holds = new SeatHoldRepository(redisTemplate, jsonMapper, sessions);
        Instant now = Instant.now();
        SeatHold hold = new SeatHold("expired-hold", 1L, 5L, List.of(10L, 11L),
                now.minusSeconds(120), now.minusSeconds(60));

        assertThatThrownBy(() -> holds.createWithEvent(hold, event(hold)))
                .isInstanceOf(RedisSystemException.class)
                .hasStackTraceContaining("Hold expiration must be in the future");
        assertThat(redisTemplate.countExistingKeys(holds.keys(hold))).isZero();
        assertThat(new HoldOutboxRepository(redisTemplate, jsonMapper).findAfter("0-0")).isEmpty();
    }

    @Test
    void invalidOutboxKeyDoesNotCreateHoldOrOverwriteExistingData() {
        var holds = new SeatHoldRepository(redisTemplate, jsonMapper, sessions);
        SeatHold hold = hold("hold-1", List.of(10L, 11L));
        redisTemplate.opsForValue().set(HoldOutboxRepository.STREAM_KEY, "wrong-type");

        assertThatThrownBy(() -> holds.createWithEvent(hold, event(hold)))
                .isInstanceOf(RedisSystemException.class)
                .hasStackTraceContaining("Outbox key must be a stream");

        assertThat(redisTemplate.countExistingKeys(holds.keys(hold))).isZero();
        assertThat(redisTemplate.opsForValue().get(HoldOutboxRepository.STREAM_KEY))
                .isEqualTo("wrong-type");
    }

    @Test
    void eventAppendFailureRollsBackAllCreatedHoldKeys() {
        var holds = new SeatHoldRepository(redisTemplate, jsonMapper, sessions);
        var outbox = new HoldOutboxRepository(redisTemplate, jsonMapper);
        SeatHold hold = hold("hold-1", List.of(10L, 11L));
        String maxId = "18446744073709551615-18446744073709551615";
        var existing = MapRecord.create(HoldOutboxRepository.STREAM_KEY,
                Map.of("payload", "existing-event")).withId(RecordId.of(maxId));
        redisTemplate.<String, String>opsForStream().add(existing);

        // The stream has the correct type, but XADD * cannot allocate another ID.
        // This fails after SET commands and exercises the Lua compensation branch.
        assertThatThrownBy(() -> holds.createWithEvent(hold, event(hold)))
                .isInstanceOf(RedisSystemException.class)
                .hasStackTraceContaining("exhausted");

        assertThat(redisTemplate.countExistingKeys(holds.keys(hold))).isZero();
        var remaining = outbox.findAfter("0-0");
        assertThat(remaining).hasSize(1);
        assertThat(remaining.getFirst().getId().getValue()).isEqualTo(maxId);
        assertThat(remaining.getFirst().getValue()).containsEntry("payload", "existing-event");
        outbox.deleteDelivered(remaining.getFirst().getId());
        assertThat(outbox.findAfter("0-0")).isEmpty();
    }

    @Test
    void abortsExecWhenASeatChangesAfterTheAvailabilityCheck() {
        var interveningSessions = beforeMulti(connection ->
                redisTemplate.opsForValue().set("seat-hold:5:11", "other-hold", Duration.ofMinutes(1)));
        var holds = new SeatHoldRepository(redisTemplate, jsonMapper, interveningSessions);
        SeatHold hold = hold("hold-1", List.of(10L, 11L));

        assertThat(holds.createWithEvent(hold, event(hold))).isFalse();
        assertThat(holds.findById(hold.id())).isEmpty();
        assertThat(holds.isHeld(5L, 10L)).isFalse();
        assertThat(redisTemplate.opsForValue().get("seat-hold:5:11")).isEqualTo("other-hold");
        assertThat(new HoldOutboxRepository(redisTemplate, jsonMapper).findAfter("0-0")).isEmpty();
    }

    @Test
    void doesNotContinueOnAnotherChannelWhenWatchConnectionCloses() {
        var interveningSessions = beforeMulti(connection -> connection.channel().close().syncUninterruptibly());
        var holds = new SeatHoldRepository(redisTemplate, jsonMapper, interveningSessions);
        var hold = hold("hold-disconnected", List.of(10L, 11L));

        assertThatThrownBy(() -> holds.createWithEvent(hold, event(hold)))
                .isInstanceOf(RedisSystemException.class).hasMessageContaining("MULTI");
        assertThat(redisTemplate.countExistingKeys(holds.keys(hold))).isZero();
        assertThat(new HoldOutboxRepository(redisTemplate, jsonMapper).findAfter("0-0")).isEmpty();
        assertThat(new SeatHoldRepository(redisTemplate, jsonMapper, sessions).createWithEvent(hold, event(hold)))
                .isTrue();
    }

    private RedisSessions beforeMulti(Consumer<RedisSessions.Session> action) {
        return new RedisSessions(client) {
            @Override
            public <T> T execute(Function<Session, T> operation) {
                return super.execute(connection -> {
                    var intercepted = mock(Session.class, delegatesTo(connection));
                    doAnswer(invocation -> {
                        action.accept(connection);
                        return connection.command(RedisCommands.MULTI);
                    }).when(intercepted).command(eq(RedisCommands.MULTI));
                    return operation.apply(intercepted);
                });
            }
        };
    }

    @Test
    void concurrentOverlappingHoldsProduceOnlyOneHoldAndItsEvent() throws Exception {
        var holds = new SeatHoldRepository(redisTemplate, jsonMapper, sessions);
        var outbox = new HoldOutboxRepository(redisTemplate, jsonMapper);
        SeatHold first = hold("hold-1", List.of(10L, 11L));
        SeatHold second = hold("hold-2", List.of(11L, 12L));
        var start = new CountDownLatch(1);

        try (var executor = Executors.newFixedThreadPool(2)) {
            var firstResult = executor.submit(() -> {
                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Concurrent test did not start");
                }
                return holds.createWithEvent(first, event(first));
            });
            var secondResult = executor.submit(() -> {
                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Concurrent test did not start");
                }
                return holds.createWithEvent(second, event(second));
            });
            start.countDown();

            boolean firstCreated = firstResult.get(10, TimeUnit.SECONDS);
            boolean secondCreated = secondResult.get(10, TimeUnit.SECONDS);
            assertThat(firstCreated).isNotEqualTo(secondCreated);

            SeatHold winner = firstCreated ? first : second;
            SeatHold loser = firstCreated ? second : first;
            assertThat(holds.findById(winner.id())).contains(winner);
            assertThat(holds.findById(loser.id())).isEmpty();
            for (Long seatId : winner.seatIds()) {
                assertThat(redisTemplate.opsForValue().get("seat-hold:5:" + seatId))
                        .isEqualTo(winner.id());
            }
            for (Long seatId : loser.seatIds()) {
                if (!winner.seatIds().contains(seatId)) {
                    assertThat(holds.isHeld(5L, seatId)).isFalse();
                }
            }
            var records = outbox.findAfter("0-0");
            assertThat(records).hasSize(1);
            assertThat(outbox.deserialize(records.getFirst()).getAggregateId())
                    .isEqualTo(winner.id());
        }
    }

    @Test
    void failedDeliveryRemainsPendingAndIsRetriedSuccessfully() {
        var holds = new SeatHoldRepository(redisTemplate, jsonMapper, sessions);
        var outbox = new HoldOutboxRepository(redisTemplate, jsonMapper);
        var notifications = mock(NotificationService.class);
        doThrow(new IllegalStateException("Simulated delivery failure"))
                .doNothing().when(notifications).deliver(any(OutboxEvent.class));
        var processor = new HoldOutboxProcessor(outbox, notifications);
        SeatHold hold = hold("hold-1", List.of(10L));
        assertThat(holds.createWithEvent(hold, event(hold))).isTrue();

        processor.deliverPending();

        assertThat(outbox.findAfter("0-0")).hasSize(1);
        verify(notifications).deliver(any(OutboxEvent.class));

        // Finish the first scan, then revisit the failed entry on the next scan.
        processor.deliverPending();
        processor.deliverPending();

        assertThat(outbox.findAfter("0-0")).isEmpty();
        verify(notifications, times(2)).deliver(any(OutboxEvent.class));
        assertThat(holds.findById(hold.id())).contains(hold);
    }

    @Test
    void retriesDeliveryWhenDeletingTheEventFails() {
        var holds = new SeatHoldRepository(redisTemplate, jsonMapper, sessions);
        var outbox = new HoldOutboxRepository(redisTemplate, jsonMapper);
        var failingOutbox = spy(outbox);
        var notifications = mock(NotificationService.class);
        SeatHold hold = hold("hold-1", List.of(10L));
        OutboxEvent event = event(hold);
        assertThat(holds.createWithEvent(hold, event)).isTrue();

        // Reproduce the failure window: notification exists, queue deletion fails.
        doThrow(new IllegalStateException("Simulated queue deletion failure"))
                .when(failingOutbox).deleteDelivered(any(RecordId.class));
        new HoldOutboxProcessor(failingOutbox, notifications).deliverPending();

        verify(notifications).deliver(any(OutboxEvent.class));
        assertThat(outbox.findAfter("0-0")).hasSize(1);

        // A new processor has no in-memory cursor, as after a backend restart.
        new HoldOutboxProcessor(outbox, notifications).deliverPending();

        assertThat(outbox.findAfter("0-0")).isEmpty();
        verify(notifications, times(2)).deliver(any(OutboxEvent.class));
    }

    @Test
    void experimentalWaitWithoutReplicasKeepsHoldAndEvent() {
        var holds = new SeatHoldRepository(redisTemplate, jsonMapper, sessions);
        var outbox = new HoldOutboxRepository(redisTemplate, jsonMapper);
        SeatHold hold = hold("hold-wait", List.of(10L));

        var result = holds.createWithReplicationCheck(hold, event(hold), true);

        assertThat(result.created()).isTrue();
        assertThat(result.waitStatus()).isEqualTo("NOT_ACKNOWLEDGED");
        assertThat(result.replicasAcked()).isZero();
        assertThat(holds.findById(hold.id())).contains(hold);
        assertThat(outbox.findAfter("0-0")).hasSize(1);

        SeatHold conflicting = hold("hold-conflict", List.of(10L));
        assertThat(holds.createWithReplicationCheck(conflicting, event(conflicting), true).created()).isFalse();
        assertThat(outbox.findAfter("0-0")).hasSize(1);
    }

    @Test
    void attachesReplicaAndWaitAcknowledgesTheCommittedHold() {
        var definition = new RedisTopologyProperties.Node();
        definition.setId("replica");
        definition.setRole(RedisNodeRole.REPLICA);
        definition.setHost(REPLICA.getHost());
        definition.setPort(REPLICA.getMappedPort(6379));
        RedissonClient replicaClient = RedisTestSupport.client(definition.getHost(), definition.getPort());
        try (var replica = RedisNodeClient.of(definition, replicaClient,
                new StringRedisTemplate(new RedissonConnectionFactory(replicaClient)))) {
            var registry = mock(RedisNodeRegistry.class);
            var primary = mock(RedisNodeClient.class);
            when(primary.host()).thenReturn("redis-primary");
            when(primary.port()).thenReturn(6379);
            when(registry.primary()).thenReturn(primary);
            when(registry.requireReplica("replica")).thenReturn(replica);
            var topology = new ReplicationTopologyService(registry);

            try {
                assertThat(topology.attach("replica").linkUp()).isEqualTo("up");
                var holds = new SeatHoldRepository(redisTemplate, jsonMapper, sessions);
                var hold = hold("hold-replicated", List.of(10L, 11L));
                var measured = holds.createWithReplicationCheck(hold, event(hold), true);
                assertThat(measured.created()).isTrue();
                assertThat(measured.replicasAcked()).isEqualTo(1L);
                assertThat(measured.waitStatus()).isEqualTo("ACKNOWLEDGED");
                assertThat(replica.template().opsForValue().get("seat-hold:5:11")).isEqualTo(hold.id());
            } finally {
                assertThat(topology.detach("replica").role()).isEqualTo("master");
            }
        }
    }

    @Test
    void cachesCategoryAndCategoryList() {
        CategoryCacheRepository repository = new CategoryCacheRepository(redisTemplate, jsonMapper, reader);
        Category category = new Category(1L, "Бронирование", "Изменения состояния билета");

        repository.put(category, Duration.ofMinutes(5));
        repository.putAll(List.of(category), Duration.ofMinutes(5));

        assertThat(repository.findById(1L)).contains(category);
        assertThat(repository.findAll()).contains(List.of(category));
        assertThat(repository.getRemainingTtlSeconds(1L)).isPositive();

        repository.delete(1L);
        repository.deleteList();

        assertThat(repository.findById(1L)).isEmpty();
        assertThat(repository.findAll()).isEmpty();
    }

    private SeatHold hold(String id, List<Long> seatIds) {
        Instant now = Instant.now();
        return new SeatHold(id, 1L, 5L, seatIds, now, now.plusSeconds(60));
    }

    private OutboxEvent event(SeatHold hold) {
        return new OutboxEventFactory().holdCreated(hold, "client01");
    }

}
