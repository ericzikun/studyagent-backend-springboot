package com.studyagent.service.application.verla.notification;

import java.util.Set;

/**
 * Failure event types that are eligible for the ops bot.
 *
 * <p>Chat/plan/title failures are intentionally excluded: they are not task
 * runs and would turn the ops group into noise.</p>
 */
public final class OpsAlertEventTypes {

    private static final Set<String> ALERTABLE = Set.of(
            "ASSIGNMENT_AGENT_FLOW_FAILED",
            "ASSIGNMENT_FAILED",
            "ASSIGNMENT_INIT_FAILED",
            "ASSIGNMENT_DEEP_UNDERSTANDING_FAILED",
            "ASSIGNMENT_CLARIFY_FAILED",
            "SIMULATION_FAILED",
            "AI_DETECTION_FAILED",
            "AI_HUMANIZER_FAILED",
            "NOTE_FAILED",
            "AGENT_FAILED"
    );

    private OpsAlertEventTypes() {
    }

    public static boolean isAlertable(String eventType) {
        return eventType != null && ALERTABLE.contains(eventType);
    }
}
