package org.seitmolabs.modules.notification.audit;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import org.bson.Document;

@Repository
@RequiredArgsConstructor
public class NotificationAuditOutboxRepository {
    private final MongoTemplate mongo;
    private final TransactionTemplate transactions;
    private static final long BUCKET_SIZE = 100_000;
    private static final int RECIPIENT_PAGE_SIZE = 20;

    public RecipientPage findNotifications(String username, Long before) {
        Criteria criteria = Criteria.where("userId").is(username).and("deliveredAt").ne(null);
        if (before != null) {
            criteria.and("notificationId").lt(before);
        }
        var query = Aggregation.newAggregation(
                Aggregation.match(criteria),
                Aggregation.sort(Sort.Direction.DESC, "notificationId", "occurredAt", "_id"),
                Aggregation.group("notificationId")
                        .first("title").as("title")
                        .first("eventType").as("lastEventType")
                        .first("occurredAt").as("lastEventAt"),
                Aggregation.sort(Sort.Direction.DESC, "_id"),
                Aggregation.limit(RECIPIENT_PAGE_SIZE + 1L),
                Aggregation.stage("""
                        { "$project": { "_id": 0, "notificationId": { "$toString": "$_id" },
                          "title": 1, "lastEventType": 1, "lastEventAt": 1 } }
                        """)
        );
        var notifications = mongo.aggregate(query, NotificationAuditOutbox.COLLECTION_NAME,
                NotificationSummary.class).getMappedResults();
        if (notifications.size() <= RECIPIENT_PAGE_SIZE) {
            return new RecipientPage(notifications, null);
        }
        var page = List.copyOf(notifications.subList(0, RECIPIENT_PAGE_SIZE));
        return new RecipientPage(page, page.getLast().notificationId());
    }

    public record NotificationSummary(String notificationId, String title, String lastEventType, Instant lastEventAt) {
    }

    public record RecipientPage(List<NotificationSummary> notifications, String nextBefore) {
    }

    public List<NotificationAuditOutbox> findPending() {
        Query query = Query.query(new Criteria().orOperator(
                        Criteria.where("deliveredAt").is(null), Criteria.where("bucketDay").is(null),
                        Criteria.where("dailyBucketId").is(null), Criteria.where("actorBucketId").is(null)))
                .with(Sort.by("occurredAt", "id")).limit(50);
        return mongo.find(query, NotificationAuditOutbox.class);
    }

    public NotificationAuditOutbox assignBucket(NotificationAuditOutbox event) {
        if (event.bucketDay() != null && event.dailyBucketId() != null && event.actorBucketId() != null) {
            return event;
        }
        return transactions.execute(status -> {
            Query eventQuery = Query.query(Criteria.where("id").is(event.id()));
            NotificationAuditOutbox current = mongo.findOne(eventQuery, NotificationAuditOutbox.class);
            if (current == null || (current.bucketDay() != null && current.dailyBucketId() != null && current.actorBucketId() != null)) {
                return current;
            }
            // Sequence allocation and assignment commit together, including on concurrent retries.
            String day = current.occurredAt().atZone(ZoneOffset.UTC).toLocalDate().toString();
            Update assignment = new Update();
            if (current.dailyBucketId() == null) {
                Query counterQuery = Query.query(Criteria.where("_id").is(current.eventType().name() + ":" + day));
                Document counter = mongo.findAndModify(counterQuery, new Update().inc("value", 1L),
                        FindAndModifyOptions.options().upsert(true).returnNew(true), Document.class,
                        "notification_audit_daily_sequences");
                long sequence = counter.get("value", Number.class).longValue() - 1;
                assignment.set("bucketDay", day).set("dailyBucketId", sequence / BUCKET_SIZE);
            }
            if (current.actorBucketId() == null) {
                Query actorQuery = Query.query(Criteria.where("_id").is(
                        new Document("actorId", current.actorId()).append("day", day)));
                Document counter = mongo.findAndModify(actorQuery, new Update().inc("value", 1L),
                        FindAndModifyOptions.options().upsert(true).returnNew(true), Document.class,
                        "notification_audit_actor_sequences");
                long sequence = counter.get("value", Number.class).longValue() - 1;
                assignment.set("bucketDay", day).set("actorBucketId", sequence / BUCKET_SIZE);
            }
            assignment.unset("deliveredAt");
            return mongo.findAndModify(eventQuery, assignment,
                    FindAndModifyOptions.options().returnNew(true), NotificationAuditOutbox.class);
        });
    }

    public void markDelivered(String id, Instant deliveredAt) {
        Query query = Query.query(Criteria.where("id").is(id).and("deliveredAt").is(null));
        mongo.updateFirst(query, new Update().set("deliveredAt", deliveredAt), NotificationAuditOutbox.class);
    }
}
