package com.studyagent.api.service.ops;

/**
 * 一次失败告警的归类结果。
 *
 * @param alertType 去重用的稳定类型，例如 RUN_FAILED
 * @param label     展示用中文标签
 * @param severity  Notify level：error / warn
 * @param scene     Notify scene
 * @param preRun    是否前置阶段（INIT / 深度理解 / 澄清）
 * @param capability 是否能力型任务（Detection / Humanizer / Materials）
 */
public record OpsAlertKind(
        String alertType,
        String label,
        String severity,
        String scene,
        boolean preRun,
        boolean capability) {
}
