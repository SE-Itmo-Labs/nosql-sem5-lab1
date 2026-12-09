package org.seitmolabs.modules.notification.audit;

import java.time.Instant;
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
    }

    @Override
    public void deliver(NotificationAuditOutbox event, CassandraAdminTemplate cassandra) {
        var key = new NotificationAuditEvent.Key(event.notificationId(), event.occurredAt(), UUID.fromString(event.id()));
        var audit = new NotificationAuditEvent(key, event.eventType().name(), event.actorId(), event.userId(), event.ruleId());
        cassandra.insert(audit, InsertOptions.builder().consistencyLevel(DefaultConsistencyLevel.QUORUM).build());
    }

    @Override
    public void markDelivered(NotificationAuditOutbox event) {
        outbox.markDelivered(event.id(), Instant.now());
    }
}
