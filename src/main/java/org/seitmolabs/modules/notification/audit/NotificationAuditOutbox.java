package org.seitmolabs.modules.notification.audit;

import java.time.Instant;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

@Document(collection = NotificationAuditOutbox.COLLECTION_NAME)
public record NotificationAuditOutbox(
        @Id String id,
        Long notificationId,
        String userId,
        String title,
        NotificationAuditType eventType,
        String actorId,
        Instant occurredAt,
        Long ruleId,
        Instant deliveredAt,
        Long bucketId,
        Long generation,
        String bucketDay,
        Long dailyBucketId,
        Long actorBucketId) {

    public static final String COLLECTION_NAME = "notification_audit_outbox";
}
