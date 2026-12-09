package org.seitmolabs.modules.notification.controller;

import java.time.Instant;

import lombok.RequiredArgsConstructor;
import org.seitmolabs.modules.auth.authorization.RequireRole;
import org.seitmolabs.modules.notification.audit.NotificationAuditHistory;
import org.seitmolabs.modules.notification.audit.NotificationAuditActorHistory;
import org.seitmolabs.modules.notification.audit.NotificationAuditType;
import org.seitmolabs.modules.user.enums.Role;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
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

}
