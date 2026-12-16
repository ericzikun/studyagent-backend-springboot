package com.studyagent.api.service.ops;

import com.studyagent.service.domain.verla.VerlaSession;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * 把失败事件归类为可播报的业务类型。
 *
 * <p>{@code AGENT_FAILED} 是通用失败事件，humanizer / PPT 等链路都会发；
 * 必须再按 session.kind + featureCode 区分，否则会把文件对话、作业追问的失败也播出去。</p>
 */
@Component
public class OpsAlertClassifier {

    private static final OpsAlertKind RUN_FAILED = new OpsAlertKind(
            "RUN_FAILED", "作业执行失败", "error", "notify.ops.run.failed", false, false);
    private static final OpsAlertKind INIT_FAILED = new OpsAlertKind(
            "PRE_RUN_FAILED", "需求理解失败", "warn", "notify.ops.pre_run.failed", true, false);
    private static final OpsAlertKind DEEP_UNDERSTANDING_FAILED = new OpsAlertKind(
            "PRE_RUN_FAILED", "深度理解失败", "warn", "notify.ops.pre_run.failed", true, false);
    private static final OpsAlertKind CLARIFY_FAILED = new OpsAlertKind(
            "PRE_RUN_FAILED", "澄清表单失败", "warn", "notify.ops.pre_run.failed", true, false);
    private static final OpsAlertKind SIMULATION_FAILED = new OpsAlertKind(
            "RUN_FAILED", "Simulation 生成失败", "error", "notify.ops.simulation.failed", false, false);
    private static final OpsAlertKind DETECTION_FAILED = new OpsAlertKind(
            "CAPABILITY_FAILED", "AI Detection 失败", "warn", "notify.ops.capability.failed", false, true);
    private static final OpsAlertKind HUMANIZER_FAILED = new OpsAlertKind(
            "CAPABILITY_FAILED", "Humanizer 失败", "warn", "notify.ops.capability.failed", false, true);
    private static final OpsAlertKind MATERIALS_FAILED = new OpsAlertKind(
            "CAPABILITY_FAILED", "材料生成失败", "warn", "notify.ops.capability.failed", false, true);
    private static final OpsAlertKind NOTE_FAILED = new OpsAlertKind(
            "CAPABILITY_FAILED", "AI Note 失败", "warn", "notify.ops.capability.failed", false, true);
    private static final OpsAlertKind EXAM_PREP_FAILED = new OpsAlertKind(
            "CAPABILITY_FAILED", "Exam Prep 失败", "warn", "notify.ops.capability.failed", false, true);

    public OpsAlertKind classify(String eventType, VerlaSession session) {
        return classify(eventType, session, false);
    }

    public OpsAlertKind classify(String eventType, VerlaSession session, boolean isExamPrep) {
        if (eventType == null) {
            return null;
        }
        return switch (eventType) {
            case "ASSIGNMENT_AGENT_FLOW_FAILED", "ASSIGNMENT_FAILED" -> RUN_FAILED;
            case "ASSIGNMENT_INIT_FAILED" -> INIT_FAILED;
            case "ASSIGNMENT_DEEP_UNDERSTANDING_FAILED" -> DEEP_UNDERSTANDING_FAILED;
            case "ASSIGNMENT_CLARIFY_FAILED" -> CLARIFY_FAILED;
            case "SIMULATION_FAILED" -> SIMULATION_FAILED;
            case "AI_DETECTION_FAILED" -> DETECTION_FAILED;
            case "AI_HUMANIZER_FAILED" -> HUMANIZER_FAILED;
            case "NOTE_FAILED" -> isExamPrep ? EXAM_PREP_FAILED : NOTE_FAILED;
            case "AGENT_FAILED" -> classifyAgentFailed(session);
            default -> null;
        };
    }

    private OpsAlertKind classifyAgentFailed(VerlaSession session) {
        if (session == null) {
            return null;
        }
        String kind = upper(session.getKind());
        String feature = upper(session.getFeatureCode());

        if ("SIMULATION".equals(kind)) {
            return SIMULATION_FAILED;
        }
        if ("MATERIALS".equals(kind)) {
            return MATERIALS_FAILED;
        }
        if ("ASSIGNMENT".equals(kind)) {
            if ("AI_DETECTION".equals(feature)) {
                return DETECTION_FAILED;
            }
            if ("AI_HUMANIZER".equals(feature)) {
                return HUMANIZER_FAILED;
            }
            if (feature == null || feature.isBlank() || "ASSIGNMENT".equals(feature)) {
                return RUN_FAILED;
            }
        }
        // FILE_CHAT / ASSIGNMENT_CHAT / SIMULATION_CHAT / PLAN / TASK_NAME / NOTE 等不播报
        return null;
    }

    private static String upper(String value) {
        return value == null ? null : value.toUpperCase(Locale.ROOT);
    }
}
