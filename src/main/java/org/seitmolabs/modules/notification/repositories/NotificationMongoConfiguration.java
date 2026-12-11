package org.seitmolabs.modules.notification.repositories;

import java.util.List;

import com.mongodb.MongoCommandException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.BsonType;
import org.bson.Document;
import org.seitmolabs.modules.notification.domain.Notification;
import org.seitmolabs.modules.notification.audit.NotificationAuditOutbox;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.core.mapping.event.BeforeConvertCallback;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class NotificationMongoConfiguration implements BeforeConvertCallback<Notification>, InitializingBean {

    private static final String SEQUENCES = "sequences";
    public static final String DELIVERIES = "notification_deliveries";

    private final MongoDatabaseFactory databaseFactory;

    @Override
    public void afterPropertiesSet() {
        var database = databaseFactory.getMongoDatabase();
        // Collections must exist before they are written in a snapshot transaction.
        for (String collection : List.of(NotificationSearchCache.VERSIONS, DELIVERIES,
                NotificationAuditOutbox.COLLECTION_NAME, "notification_audit_bucket_sequences", "notification_audit_daily_sequences", "notification_audit_actor_sequences")) {
            try {
                database.createCollection(collection);
            } catch (MongoCommandException exception) {
                if (exception.getErrorCode() != 48) { // NamespaceExists
                    throw exception;
                }
            }
        }
        database.getCollection(NotificationAuditOutbox.COLLECTION_NAME)
                .createIndex(Indexes.ascending("eventType", "occurredAt"));
        database.getCollection(NotificationAuditOutbox.COLLECTION_NAME)
                .createIndex(Indexes.ascending("actorId", "occurredAt"));
        database.getCollection(NotificationAuditOutbox.COLLECTION_NAME)
                .createIndex(Indexes.compoundIndex(Indexes.ascending("userId"),
                        Indexes.descending("notificationId", "occurredAt", "_id")));
        var notifications = database.getCollection(Notification.COLLECTION_NAME);
        notifications.createIndex(Indexes.ascending("sourceEventId"), new IndexOptions()
                .name("sourceEventId")
                .unique(true)
                .partialFilterExpression(Filters.type("sourceEventId", "string")));
        ensureCategorySearchIndex(notifications);
        ensureRuleSearchIndex(notifications);

        long migrated = NotificationTagsMigration.migrate(notifications);
        NotificationTagsMigration.installValidator(database);
        log.info("Notification tag migration updated {} documents", migrated);

        // Backfill the sort and filter field once per legacy notification.
        notifications.updateMany(
                Filters.and(Filters.eq("updatedAt", null), Filters.type("createdAt", BsonType.DATE_TIME)),
                List.of(new Document("$set", new Document("updatedAt", "$createdAt"))));

        // Resume above existing numeric IDs without moving a previously used counter backwards.
        var lastNotification = notifications
                .find(Filters.or(Filters.type("_id", BsonType.INT32), Filters.type("_id", BsonType.INT64)))
                .sort(Sorts.descending("_id"))
                .projection(Projections.include("_id"))
                .first();
        long lastId = lastNotification == null ? 0L : lastNotification.get("_id", Number.class).longValue();
        database.getCollection(SEQUENCES).updateOne(Filters.eq("_id", Notification.COLLECTION_NAME),
                Updates.max("value", lastId), new UpdateOptions().upsert(true));
    }

    public static void ensureCategorySearchIndex(MongoCollection<Document> notifications) {
        notifications.createIndex(Indexes.compoundIndex(
                Indexes.ascending("userId", "categoryId"),
                Indexes.descending("createdAt", "_id")),
                new IndexOptions().name("notifications_user_category_created_id"));
    }

    public static void ensureRuleSearchIndex(MongoCollection<Document> notifications) {
        notifications.createIndex(Indexes.compoundIndex(
                Indexes.ascending("userId", "processingRuleId"),
                Indexes.descending("updatedAt", "_id")),
                new IndexOptions().name("notifications_user_rule_updated_id"));
    }

    @Override
    public Notification onBeforeConvert(Notification notification, String collection) {
        if (notification.getId() == null) {
            notification.setId(reserveIds(1));
        }
        return notification;
    }

    /** Atomically allocates a contiguous range and returns its first ID. */
    public long reserveIds(int count) {
        var sequence = databaseFactory.getMongoDatabase().getCollection(SEQUENCES).findOneAndUpdate(
                Filters.eq("_id", Notification.COLLECTION_NAME), Updates.inc("value", (long) count),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        if (sequence == null || !(sequence.get("value") instanceof Number value)) {
            throw new IllegalStateException("Не удалось получить ID уведомления");
        }
        return value.longValue() - count + 1;
    }
}
