package org.seitmolabs.modules.notification.audit;

import java.util.ArrayList;

import com.datastax.oss.driver.api.core.DefaultConsistencyLevel;
import com.datastax.oss.driver.api.core.cql.PagingState;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import lombok.RequiredArgsConstructor;
import org.seitmolabs.common.exceptions.BadRequestException;
import org.seitmolabs.modules.audit.AuditProcessor;
import org.seitmolabs.modules.notification.audit.NotificationAuditHistory.Event;
import org.seitmolabs.modules.notification.audit.NotificationAuditHistory.Page;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class NotificationAuditById {
    private final AuditProcessor audit;

    public Page search(long notificationId, int limit, String cursor) {
        var statement = SimpleStatement.newInstance("""
                SELECT event_id, event_type, occurred_at, actor_id, user_id, rule_id
                FROM notification_events_by_notification WHERE notification_id = ?
                """, notificationId).setPageSize(limit).setConsistencyLevel(DefaultConsistencyLevel.QUORUM);
        if (cursor != null) {
            statement = withCursor(statement, cursor);
        }

        var rows = audit.template().getCqlOperations().queryForResultSet(statement);
        var next = rows.getExecutionInfo().getSafePagingState();
        int size = rows.getAvailableWithoutFetching();
        var events = new ArrayList<Event>(size);
        for (int i = 0; i < size; i++) {
            var row = rows.one();
            events.add(new Event(row.getUuid("event_id"), row.getString("event_type"), row.getInstant("occurred_at"),
                    notificationId, row.getString("actor_id"), row.getString("user_id"), row.get("rule_id", Long.class)));
        }
        return new Page(events, next == null ? null : next.toString());
    }

    private SimpleStatement withCursor(SimpleStatement statement, String cursor) {
        if (cursor.length() > 1024) {
            throw new BadRequestException("Некорректный курсор истории");
        }
        try {
            return statement.setPagingState(PagingState.fromString(cursor));
        } catch (RuntimeException exception) {
            throw new BadRequestException("Некорректный курсор истории");
        }
    }
}
