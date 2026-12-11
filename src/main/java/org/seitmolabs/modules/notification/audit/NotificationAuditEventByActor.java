package org.seitmolabs.modules.notification.audit;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import org.springframework.data.cassandra.core.cql.Ordering;
import org.springframework.data.cassandra.core.cql.PrimaryKeyType;
import org.springframework.data.cassandra.core.mapping.Column;
import org.springframework.data.cassandra.core.mapping.PrimaryKey;
import org.springframework.data.cassandra.core.mapping.PrimaryKeyClass;
import org.springframework.data.cassandra.core.mapping.PrimaryKeyColumn;
import org.springframework.data.cassandra.core.mapping.Table;

@Table("notification_events_by_actor_day")
public record NotificationAuditEventByActor(
        @PrimaryKey Key key,
        @Column("notification_id") Long notificationId,
        @Column("event_type") String eventType,
        @Column("user_id") String userId,
        @Column("rule_id") Long ruleId) {

    @PrimaryKeyClass
    public record Key(
            @PrimaryKeyColumn(name = "actor_id", ordinal = 0, type = PrimaryKeyType.PARTITIONED) String actorId,
            @PrimaryKeyColumn(name = "day", ordinal = 1, type = PrimaryKeyType.PARTITIONED) LocalDate day,
            @PrimaryKeyColumn(name = "bucket_id", ordinal = 2, type = PrimaryKeyType.PARTITIONED) Long bucketId,
            @PrimaryKeyColumn(name = "occurred_at", ordinal = 3, type = PrimaryKeyType.CLUSTERED,
                    ordering = Ordering.DESCENDING) Instant occurredAt,
            @PrimaryKeyColumn(name = "event_id", ordinal = 4, type = PrimaryKeyType.CLUSTERED) UUID eventId) {
    }
}
