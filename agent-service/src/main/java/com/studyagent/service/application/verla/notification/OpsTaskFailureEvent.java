package com.studyagent.service.application.verla.notification;

import java.util.Map;

/**
 * Event emitted after a terminal Verla failure event has been processed.
 *
 * <p>Only the platform-neutral identifiers and the original event payload are
 * carried; delivery details (bot target, message template, URLs) stay in the
 * API-layer listener.</p>
 */
public record OpsTaskFailureEvent(
        Long sessionId,
        Long conversationId,
        Long turnId,
        String eventType,
        Map<String, Object> payload) {
}
