package org.seitmolabs.modules.notification.audit;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.datastax.oss.driver.api.core.DefaultConsistencyLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.data.cassandra.core.CassandraAdminTemplate;
import org.springframework.data.cassandra.core.InsertOptions;
import org.springframework.data.cassandra.core.convert.CassandraConverter;
import org.springframework.stereotype.Component;
import org.seitmolabs.modules.audit.AuditDelivery;

@Component
@RequiredArgsConstructor
public class NotificationAuditDelivery implements AuditDelivery<NotificationAuditOutbox> {
    private final NotificationAuditOutboxRepository outbox;

    @Override
    public List<NotificationAuditOutbox> findPending() {
        return outbox.findPending();
    }

    @Override
    public void prepare(CassandraAdminTemplate cassandra, CassandraConverter converter) {
        var table = converter.getMappingContext().getRequiredPersistentEntity(NotificationAuditEvent.class).getTableName();
        cassandra.createTable(true, table, NotificationAuditEvent.class, Map.of());
        var typeTable = converter.getMappingContext().getRequiredPersistentEntity(NotificationAuditEventByType.class).getTableName();
        cassandra.createTable(true, typeTable, NotificationAuditEventByType.class, Map.of());
        var actorTable = converter.getMappingContext().getRequiredPersistentEntity(NotificationAuditEventByActor.class).getTableName();
        cassandra.createTable(true, actorTable, NotificationAuditEventByActor.class, Map.of());
    }

    @Override
    public void deliver(NotificationAuditOutbox event, CassandraAdminTemplate cassandra) {
        event = outbox.assignBucket(event);
        if (event == null) {
            throw new IllegalStateException("Audit outbox event was removed");
        }
        var key = new NotificationAuditEvent.Key(event.notificationId(), event.occurredAt(), UUID.fromString(event.id()));
        var audit = new NotificationAuditEvent(key, event.eventType().name(), event.actorId(), event.userId(), event.ruleId());
        cassandra.insert(audit, InsertOptions.builder().consistencyLevel(DefaultConsistencyLevel.QUORUM).build());
        var typeKey = new NotificationAuditEventByType.Key(event.eventType().name(), LocalDate.parse(event.bucketDay()), event.dailyBucketId(),
                event.occurredAt(), UUID.fromString(event.id()));
        var byType = new NotificationAuditEventByType(typeKey, event.notificationId(), event.actorId(),
                event.userId(), event.ruleId());
        cassandra.insert(byType, InsertOptions.builder().consistencyLevel(DefaultConsistencyLevel.QUORUM).build());
        var actorKey = new NotificationAuditEventByActor.Key(event.actorId(), LocalDate.parse(event.bucketDay()),
                event.actorBucketId(), event.occurredAt(), UUID.fromString(event.id()));
        var byActor = new NotificationAuditEventByActor(actorKey, event.notificationId(), event.eventType().name(),
                event.userId(), event.ruleId());
        cassandra.insert(byActor, InsertOptions.builder().consistencyLevel(DefaultConsistencyLevel.QUORUM).build());
    }

    @Override
    public void markDelivered(NotificationAuditOutbox event) {
        outbox.markDelivered(event.id(), Instant.now());
    }
}
