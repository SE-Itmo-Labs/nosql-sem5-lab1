package org.seitmolabs.modules.booking.hold.repository;

import lombok.RequiredArgsConstructor;
import org.seitmolabs.modules.notification.outbox.domain.OutboxEvent;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

@Repository
@RequiredArgsConstructor
public class HoldOutboxRepository {

    public static final String STREAM_KEY = "outbox:seat-holds";

    // Keep stream IDs as strings: Redis accepts unsigned components larger than Java long.
    private static final DefaultRedisScript<List> READ_BATCH = new DefaultRedisScript<>(
            "return redis.call('XRANGE', KEYS[1], '(' .. ARGV[1], '+', 'COUNT', 20)", List.class);

    private final StringRedisTemplate redisTemplate;
    private final JsonMapper jsonMapper;

    public List<MapRecord<String, String, String>> findAfter(String recordId) {
        List<?> rows = redisTemplate.execute(READ_BATCH, List.of(STREAM_KEY), recordId);
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        var records = new ArrayList<MapRecord<String, String, String>>(rows.size());
        for (Object row : rows) {
            var entry = (List<?>) row;
            var fields = (List<?>) entry.get(1);
            var values = new LinkedHashMap<String, String>();
            for (int i = 0; i < fields.size(); i += 2) {
                values.put((String) fields.get(i), (String) fields.get(i + 1));
            }
            records.add(MapRecord.create(STREAM_KEY, values).withId(RecordId.of((String) entry.getFirst())));
        }
        return records;
    }

    public OutboxEvent deserialize(MapRecord<String, String, String> record) {
        String payload = record.getValue().get("payload");

        if (payload == null) {
            throw new IllegalStateException(
                    "Нет payload у события " + record.getId()
            );
        }

        return jsonMapper.readValue(payload, OutboxEvent.class);
    }

    public void deleteDelivered(RecordId recordId) {
        redisTemplate.opsForStream().delete(STREAM_KEY, recordId);
    }
}
