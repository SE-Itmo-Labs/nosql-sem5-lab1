package org.seitmolabs.modules.notification.audit;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.DateTimeException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import com.datastax.oss.driver.api.core.DefaultConsistencyLevel;
import lombok.RequiredArgsConstructor;
import org.seitmolabs.common.exceptions.BadRequestException;
import org.seitmolabs.modules.audit.AuditProcessor;
import org.springframework.data.annotation.Id;
import org.springframework.data.cassandra.core.cql.QueryOptions;
import org.springframework.data.cassandra.core.query.Query;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class NotificationAuditActorHistory {
    private static final Comparator<Event> ORDER = Comparator.comparing(Event::occurredAt).reversed()
            .thenComparing(event -> event.eventId().toString());
    private final MongoTemplate mongo;
    private final AuditProcessor audit;

    public Page search(String actor, Instant from, Instant to, int limit, String cursor) {
        if (actor == null || actor.isBlank() || actor.contains("|") || !from.isBefore(to) || from.getNano() % 1_000_000 != 0 || to.getNano() % 1_000_000 != 0
                || limit < 1 || limit > 100) {
            throw new BadRequestException("Expected from < to, millisecond precision and limit between 1 and 100");
        }
        String scope = actor + "|" + from + "|" + to + "|";
        Position position = decode(cursor, scope, from, to);
        // MongoDB identifies candidate partitions. Cassandra supplies all returned events.
        var criteria = Criteria.where("actorId").is(actor).and("deliveredAt").ne(null)
                .and("occurredAt").gte(Date.from(from)).lt(Date.from(to))
                .and("bucketDay").ne(null).and("actorBucketId").ne(null);
        var buckets = mongo.aggregate(Aggregation.newAggregation(Aggregation.match(criteria),
                        Aggregation.group("bucketDay", "actorBucketId")),
                NotificationAuditOutbox.COLLECTION_NAME, BucketGroup.class).getMappedResults();

        List<Event> candidates = new ArrayList<>();
        for (BucketGroup group : buckets) {
            Bucket bucket = group.id();
            Query partition = Query.query(
                    org.springframework.data.cassandra.core.query.Criteria.where("actor_id").is(actor),
                    org.springframework.data.cassandra.core.query.Criteria.where("day").is(LocalDate.parse(bucket.bucketDay())),
                    org.springframework.data.cassandra.core.query.Criteria.where("bucket_id").is(bucket.actorBucketId()))
                    .limit(limit + 1)
                    .queryOptions(QueryOptions.builder().consistencyLevel(DefaultConsistencyLevel.QUORUM).build());
            if (position != null) {
                Query sameTime = partition
                        .and(org.springframework.data.cassandra.core.query.Criteria.where("occurred_at").is(position.at()))
                        .and(org.springframework.data.cassandra.core.query.Criteria.where("event_id").gt(position.id()));
                merge(candidates, read(sameTime), limit);
            }
            Query earlier = partition
                    .and(org.springframework.data.cassandra.core.query.Criteria.where("occurred_at").gte(from))
                    .and(org.springframework.data.cassandra.core.query.Criteria.where("occurred_at")
                            .lt(position == null ? to : position.at()));
            merge(candidates, read(earlier), limit);
        }
        if (candidates.size() <= limit) {
            return new Page(List.copyOf(candidates), null);
        }
        Event last = candidates.get(limit - 1);
        String next = Base64.getUrlEncoder().withoutPadding().encodeToString(
                (scope + last.occurredAt() + "|" + last.eventId()).getBytes(StandardCharsets.UTF_8));
        return new Page(List.copyOf(candidates.subList(0, limit)), next);
    }

    private List<Event> read(Query query) {
        return audit.template().select(query, NotificationAuditEventByActor.class).stream()
                .map(row -> new Event(row.key().eventId(), row.eventType(), row.key().occurredAt(),
                        row.notificationId(), row.key().actorId(), row.userId(), row.ruleId()))
                .toList();
    }

    private void merge(List<Event> candidates, List<Event> rows, int limit) {
        candidates.addAll(rows);
        candidates.sort(ORDER);
        if (candidates.size() > limit + 1) {
            candidates.subList(limit + 1, candidates.size()).clear();
        }
    }

    private Position decode(String cursor, String scope, Instant from, Instant to) {
        if (cursor == null) {
            return null;
        }
        try {
            if (cursor.length() > 512) {
                throw new IllegalArgumentException();
            }
            String value = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (!value.startsWith(scope)) {
                throw new IllegalArgumentException();
            }
            String[] parts = value.substring(scope.length()).split("[|]", -1);
            if (parts.length != 2) {
                throw new IllegalArgumentException();
            }
            Instant at = Instant.parse(parts[0]);
            UUID id = UUID.fromString(parts[1]);
            if (at.isBefore(from) || !at.isBefore(to) || at.getNano() % 1_000_000 != 0 || id.version() != 4) {
                throw new IllegalArgumentException();
            }
            return new Position(at, id);
        } catch (IllegalArgumentException | DateTimeException exception) {
            throw new BadRequestException("Invalid cursor for this search");
        }
    }

    private record Position(Instant at, UUID id) {}
    private record Bucket(String bucketDay, long actorBucketId) {}
    private record BucketGroup(@Id Bucket id) {}

    public record Event(UUID eventId, String eventType, Instant occurredAt, Long notificationId,
                        String actorId, String userId, Long ruleId) {}
    public record Page(List<Event> events, String nextCursor) {}
}
