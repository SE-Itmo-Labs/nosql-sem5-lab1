package org.seitmolabs.modules.notification.audit;

import java.time.Instant;
import java.util.List;

import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class NotificationAuditOutboxRepository {
    private final MongoTemplate mongo;

    public List<NotificationAuditOutbox> findPending() {
        Query query = Query.query(Criteria.where("deliveredAt").is(null))
                .with(Sort.by("occurredAt", "id")).limit(50);
        return mongo.find(query, NotificationAuditOutbox.class);
    }

    public void markDelivered(String id, Instant deliveredAt) {
        Query query = Query.query(Criteria.where("id").is(id).and("deliveredAt").is(null));
        mongo.updateFirst(query, new Update().set("deliveredAt", deliveredAt), NotificationAuditOutbox.class);
    }
}
