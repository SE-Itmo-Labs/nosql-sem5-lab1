package org.seitmolabs.modules.notification.audit;

import java.time.Instant;
import java.util.UUID;

import org.springframework.data.cassandra.core.cql.Ordering;
import org.springframework.data.cassandra.core.cql.PrimaryKeyType;
import org.springframework.data.cassandra.core.mapping.Column;
import org.springframework.data.cassandra.core.mapping.PrimaryKey;
import org.springframework.data.cassandra.core.mapping.PrimaryKeyClass;
import org.springframework.data.cassandra.core.mapping.PrimaryKeyColumn;
import org.springframework.data.cassandra.core.mapping.Table;

@Table("notification_events_by_notification")
public record NotificationAuditEvent(
        @PrimaryKey Key key,
        @Column("event_type") String eventType,
        @Column("actor_id") String actorId,
        @Column("user_id") String userId,
        @Column("rule_id") Long ruleId) {

    @PrimaryKeyClass
    public record Key(
            @PrimaryKeyColumn(name = "notification_id", ordinal = 0, type = PrimaryKeyType.PARTITIONED) Long notificationId,
            @PrimaryKeyColumn(name = "occurred_at", ordinal = 1, type = PrimaryKeyType.CLUSTERED,
                    ordering = Ordering.DESCENDING) Instant occurredAt,
            @PrimaryKeyColumn(name = "event_id", ordinal = 2, type = PrimaryKeyType.CLUSTERED) UUID eventId) {
    }
}
