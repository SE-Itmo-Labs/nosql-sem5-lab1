package org.seitmolabs.modules.booking.hold.repository;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import org.seitmolabs.modules.booking.hold.domain.SeatHold;
import org.seitmolabs.modules.catalog.seat.domain.Seat;
import org.seitmolabs.modules.notification.outbox.domain.OutboxEvent;
import org.seitmolabs.modules.notification.outbox.domain.OutboxEventType;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Repository
@RequiredArgsConstructor
public class SeatHoldRepository {

    private static final String HOLD_PREFIX = "hold:";
    private static final String SEAT_HOLD_PREFIX = "seat-hold:";

    // WATCH handles concurrent reservations. This single queued command compensates write failures
    // because Redis EXEC does not roll back commands that have already succeeded.
    private static final byte[] WRITE_HOLD = utf8("""
            local event = ARGV[4]
            local lastHoldKey = event and #KEYS - 1 or #KEYS
            local time = redis.call('TIME')
            if tonumber(ARGV[1]) <= tonumber(time[1]) * 1000 + math.floor(time[2] / 1000) then
                return redis.error_reply('Hold expiration must be in the future')
            end
            if event then
                local streamType = redis.call('TYPE', KEYS[#KEYS]).ok
                if streamType ~= 'none' and streamType ~= 'stream' then
                    return redis.error_reply('Outbox key must be a stream')
                end
                if streamType == 'stream' and redis.call('PTTL', KEYS[#KEYS]) ~= -1 then
                    return redis.error_reply('Outbox stream must not expire')
                end
            end

            local failure
            for index = 1, lastHoldKey do
                local value = index == 1 and ARGV[2] or ARGV[3]
                local result = redis.pcall('SET', KEYS[index], value, 'PXAT', ARGV[1])
                if type(result) == 'table' and result.err then
                    failure = result.err
                    break
                end
            end
            if event and not failure then
                local result = redis.pcall('XADD', KEYS[#KEYS], '*', 'payload', event)
                if type(result) == 'table' then
                    failure = result.err
                end
            end
            if failure then
                for index = 1, lastHoldKey do
                    redis.call('DEL', KEYS[index])
                end
                return redis.error_reply(failure)
            end
            return 1
            """);

    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1]) == 0 then
                return 0
            end
            for index = 2, #KEYS do
                if redis.call('GET', KEYS[index]) == ARGV[1] then
                    redis.call('DEL', KEYS[index])
                end
            end
            redis.call('DEL', KEYS[1])
            return 1
            """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final JsonMapper jsonMapper;

    public boolean createWithEvent(SeatHold hold, OutboxEvent event) {
        return createWithReplicationCheck(hold, event, false).created();
    }

    public record MeasuredCreation(boolean created, Long replicasAcked, long waitDurationMs, String waitStatus) {}

    public MeasuredCreation createWithReplicationCheck(SeatHold hold, OutboxEvent event, boolean wait) {
        if (event.getEventType() != OutboxEventType.SEAT_HOLD_CREATED
                || !hold.id().equals(event.getAggregateId())) {
            throw new IllegalArgumentException("Событие должно относиться к создаваемому удержанию");
        }
        return createOptimistically(hold, hold.expiresAt(), serialize(event), wait);
    }

    public boolean create(SeatHold hold, Duration ttl) {
        return createOptimistically(hold, Instant.now().plus(ttl), null, false).created();
    }

    private MeasuredCreation createOptimistically(SeatHold hold, Instant expiresAt, String eventJson, boolean wait) {
        if (hold.seatIds().isEmpty()) {
            throw new IllegalArgumentException("Список мест не должен быть пустым");
        }

        List<String> holdKeys = keys(hold);
        List<String> command = new ArrayList<>(holdKeys);
        if (eventJson != null) {
            command.add(HoldOutboxRepository.STREAM_KEY);
        }
        int keyCount = command.size();
        command.add(Long.toString(expiresAt.toEpochMilli()));
        command.add(serialize(hold));
        command.add(hold.id());
        if (eventJson != null) {
            command.add(eventJson);
        }

        byte[][] watchedKeys = holdKeys.stream().map(SeatHoldRepository::utf8).toArray(byte[][]::new);
        byte[][] keysAndArgs = command.stream().map(SeatHoldRepository::utf8).toArray(byte[][]::new);
        MeasuredCreation result = redisTemplate.execute((RedisCallback<MeasuredCreation>) connection ->
                watchAndCreate(connection, watchedKeys, keyCount, keysAndArgs, wait));
        if (result == null) {
            throw new IllegalStateException("Redis не вернул результат создания удержания");
        }
        return result;
    }

    private MeasuredCreation watchAndCreate(RedisConnection connection, byte[][] watchedKeys, int keyCount,
            byte[][] keysAndArgs, boolean wait) {
        connection.watch(watchedKeys);
        boolean execStarted = false;
        try {
            Long existing = connection.keyCommands().exists(watchedKeys);
            if (existing == null) {
                throw new IllegalStateException("Redis не вернул результат проверки ключей удержания");
            }
            if (existing > 0) {
                return new MeasuredCreation(false, null, 0L, "NOT_REQUESTED");
            }

            connection.multi();
            connection.scriptingCommands().eval(WRITE_HOLD, ReturnType.INTEGER, keyCount, keysAndArgs);

            // Capture the dedicated transaction connection before EXEC switches Lettuce back to the shared one.
            @SuppressWarnings("unchecked")
            var commands = wait ? (RedisClusterAsyncCommands<byte[], byte[]>) connection.getNativeConnection() : null;
            execStarted = true;
            List<Object> committed = connection.exec();
            if (committed == null || committed.isEmpty()) {
                return new MeasuredCreation(false, null, 0L, "NOT_REQUESTED");
            }
            if (!Long.valueOf(1).equals(committed.getFirst())) {
                throw new IllegalStateException("Redis вернул неожиданный результат создания удержания");
            }
            return commands == null ? new MeasuredCreation(true, null, 0L, "NOT_REQUESTED")
                    : waitForReplica(commands);
        } finally {
            if (connection.isQueueing()) {
                connection.discard();
            } else if (!execStarted) {
                connection.unwatch();
            }
        }
    }

    private MeasuredCreation waitForReplica(RedisClusterAsyncCommands<byte[], byte[]> commands) {
        long started = System.nanoTime();
        try {
            Long acked = commands.waitForReplication(1, 500).get(2, TimeUnit.SECONDS);
            long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            if (acked == null) {
                return new MeasuredCreation(true, null, duration, "UNKNOWN");
            }
            return new MeasuredCreation(true, acked, duration, acked >= 1 ? "ACKNOWLEDGED" : "NOT_ACKNOWLEDGED");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException | RuntimeException exception) {
            // EXEC already committed the hold. A failed WAIT must not trigger another attempt.
        }
        return new MeasuredCreation(true, null, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), "UNKNOWN");
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    public Optional<SeatHold> findById(String holdId) {
        String json = redisTemplate.opsForValue().get(holdKey(holdId));
        if (json == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(jsonMapper.readValue(json, SeatHold.class));
        } catch (JacksonException exception) {
            throw new IllegalStateException("Не удалось прочитать удержание мест", exception);
        }
    }

    public boolean isHeld(Long screeningId, Long seatId) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(seatKey(screeningId, seatId)));
    }

    public void release(SeatHold hold) {
        redisTemplate.execute(RELEASE_SCRIPT, keys(hold), hold.id());
    }

    public List<String> keys(SeatHold hold) {
        List<String> keys = new ArrayList<>(hold.seatIds().size() + 1);
        keys.add(holdKey(hold.id()));
        hold.seatIds().stream()
                .map(seatId -> seatKey(hold.screeningId(), seatId))
                .forEach(keys::add);
        return keys;
    }

    private String serialize(Object value) {
        try {
            return jsonMapper.writeValueAsString(value);
        } catch (JacksonException exception) {
            throw new IllegalStateException(
                    "Не удалось сериализовать удержание или событие",
                    exception
            );
        }
    }

    private String holdKey(String holdId) {
        return HOLD_PREFIX + holdId;
    }

    private String seatKey(Long screeningId, Long seatId) {
        return SEAT_HOLD_PREFIX + screeningId + ":" + seatId;
    }
}
