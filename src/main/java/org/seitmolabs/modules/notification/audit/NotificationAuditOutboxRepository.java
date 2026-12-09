package org.seitmolabs.modules.notification.audit;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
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
