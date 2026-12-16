package com.studyagent.api.service.ops;

import com.studyagent.service.domain.verla.VerlaSession;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OpsAlertClassifierTest {

    private final OpsAlertClassifier classifier = new OpsAlertClassifier();

    @Test
    void assignmentRunFailure_isRunFailed() {
        OpsAlertKind kind = classifier.classify("ASSIGNMENT_AGENT_FLOW_FAILED", session("ASSIGNMENT", "ASSIGNMENT"));

        assertThat(kind).isNotNull();
        assertThat(kind.alertType()).isEqualTo("RUN_FAILED");
        assertThat(kind.severity()).isEqualTo("error");
        assertThat(kind.preRun()).isFalse();
        assertThat(kind.capability()).isFalse();
    }

    @Test
    void initFailure_isPreRun() {
        OpsAlertKind kind = classifier.classify("ASSIGNMENT_INIT_FAILED", session("ASSIGNMENT", "ASSIGNMENT"));

        assertThat(kind).isNotNull();
        assertThat(kind.alertType()).isEqualTo("PRE_RUN_FAILED");
        assertThat(kind.severity()).isEqualTo("warn");
        assertThat(kind.preRun()).isTrue();
    }

    @Test
    void simulationFailure_isRunFailed() {
        OpsAlertKind kind = classifier.classify("SIMULATION_FAILED", session("SIMULATION", "SIMULATION"));

        assertThat(kind).isNotNull();
        assertThat(kind.alertType()).isEqualTo("RUN_FAILED");
        assertThat(kind.severity()).isEqualTo("error");
    }

    @Test
    void detectionFailure_isCapability() {
        OpsAlertKind kind = classifier.classify("AI_DETECTION_FAILED", session("ASSIGNMENT", "AI_DETECTION"));

        assertThat(kind).isNotNull();
        assertThat(kind.alertType()).isEqualTo("CAPABILITY_FAILED");
        assertThat(kind.capability()).isTrue();
    }

    @Test
    void agentFailed_humanizer_isCapability() {
        OpsAlertKind kind = classifier.classify("AGENT_FAILED", session("ASSIGNMENT", "AI_HUMANIZER"));

        assertThat(kind).isNotNull();
        assertThat(kind.alertType()).isEqualTo("CAPABILITY_FAILED");
        assertThat(kind.capability()).isTrue();
    }

    @Test
    void agentFailed_assignment_isRunFailed() {
        OpsAlertKind kind = classifier.classify("AGENT_FAILED", session("ASSIGNMENT", "ASSIGNMENT"));

        assertThat(kind).isNotNull();
        assertThat(kind.alertType()).isEqualTo("RUN_FAILED");
    }

    @Test
    void agentFailed_simulation_isRunFailed() {
        OpsAlertKind kind = classifier.classify("AGENT_FAILED", session("SIMULATION", "SIMULATION"));

        assertThat(kind).isNotNull();
        assertThat(kind.alertType()).isEqualTo("RUN_FAILED");
    }

    @Test
    void agentFailed_chatAndPlan_areIgnored() {
        assertThat(classifier.classify("AGENT_FAILED", session("ASSIGNMENT_CHAT", "ASSIGNMENT"))).isNull();
        assertThat(classifier.classify("AGENT_FAILED", session("FILE_CHAT", "ASSIGNMENT"))).isNull();
        assertThat(classifier.classify("AGENT_FAILED", session("PLAN", "ASSIGNMENT"))).isNull();
        assertThat(classifier.classify("AGENT_FAILED", session("TASK_NAME", "ASSIGNMENT"))).isNull();
    }

    @Test
    void noteAndExamPrepFailures_areClassifiedDistinctly() {
        OpsAlertKind noteKind = classifier.classify("NOTE_FAILED", session("NOTE", "demo_note_maker"), false);
        OpsAlertKind examKind = classifier.classify("NOTE_FAILED", session("NOTE", "demo_note_maker"), true);

        assertThat(noteKind).isNotNull();
        assertThat(noteKind.alertType()).isEqualTo("CAPABILITY_FAILED");
        assertThat(noteKind.label()).isEqualTo("AI Note 失败");
        assertThat(noteKind.capability()).isTrue();

        assertThat(examKind).isNotNull();
        assertThat(examKind.alertType()).isEqualTo("CAPABILITY_FAILED");
        assertThat(examKind.label()).isEqualTo("Exam Prep 失败");
        assertThat(examKind.capability()).isTrue();
    }

    @Test
    void unknownEvent_isIgnored() {
        assertThat(classifier.classify("SOMETHING_FAILED", session("ASSIGNMENT", "ASSIGNMENT"))).isNull();
    }

    private static VerlaSession session(String kind, String featureCode) {
        return VerlaSession.builder()
                .id(123L)
                .kind(kind)
                .featureCode(featureCode)
                .status("FAILED")
                .build();
    }
}
