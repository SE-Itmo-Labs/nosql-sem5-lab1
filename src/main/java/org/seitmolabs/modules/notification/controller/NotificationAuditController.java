package org.seitmolabs.modules.notification.controller;

import java.time.Instant;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.seitmolabs.modules.auth.authorization.RequireRole;
import org.seitmolabs.modules.notification.audit.NotificationAuditById;
import org.seitmolabs.modules.notification.audit.NotificationAuditHistory;
import org.seitmolabs.modules.notification.audit.NotificationAuditActorHistory;
import org.seitmolabs.modules.notification.audit.NotificationAuditOutboxRepository;
import org.seitmolabs.modules.notification.audit.NotificationAuditOutboxRepository.RecipientPage;
import org.seitmolabs.modules.notification.audit.NotificationAuditType;
import org.seitmolabs.modules.user.enums.Role;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/audit/events")
@RequireRole(Role.ROLE_ADMIN)
@RequiredArgsConstructor
public class NotificationAuditController {
    private final NotificationAuditHistory history;
    private final NotificationAuditActorHistory actorHistory;
    private final NotificationAuditById notificationHistory;
    private final NotificationAuditOutboxRepository outbox;

    @GetMapping
    public NotificationAuditHistory.Page search(
            @RequestParam("type") NotificationAuditType type,
            @RequestParam("from") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam("to") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(name = "limit", defaultValue = "50") int limit,
            @RequestParam(name = "cursor", required = false) String cursor) {
        return history.search(type, from, to, limit, cursor);
    }
    @GetMapping("/by-actor")
    public NotificationAuditActorHistory.Page searchByActor(
            @RequestParam("actorId") String actorId,
            @RequestParam("from") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam("to") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(name = "limit", defaultValue = "50") int limit,
            @RequestParam(name = "cursor", required = false) String cursor) {
        return actorHistory.search(actorId, from, to, limit, cursor);
    }

    @GetMapping("/by-notification")
    public NotificationAuditHistory.Page searchByNotification(
            @Valid @ModelAttribute @ParameterObject HistoryQuery query) {
        return notificationHistory.search(query.notificationId(), query.limit() == null ? 20 : query.limit(),
                query.cursor());
    }

    public record HistoryQuery(@NotNull @Positive Long notificationId, @Min(1) @Max(100) Integer limit, String cursor) {
    }

    @GetMapping("/notifications")
    public RecipientPage findNotifications(@Valid @ModelAttribute @ParameterObject RecipientQuery query) {
        return outbox.findNotifications(query.username().strip(), query.before());
    }

    public record RecipientQuery(@NotBlank @Size(max = 40) String username, @Positive Long before) {
    }
}
