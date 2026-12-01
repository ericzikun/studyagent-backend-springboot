package com.studyagent.service.application.verla;

import com.studyagent.common.verla.enums.VerlaAgentEventType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Produces frontend-facing Verla event payloads without changing persisted session results.
 */
public final class VerlaFrontendPayloadSanitizer {

    /** requirementForm 中的 schema 定义数组 key：前端据此渲染字段 label（按 Output Language 生成）。 */
    private static final String FIELDS_KEY = "fields";

    /** 用户可见的 Assignment 需求字段白名单；output_language 是内部对话/Agent 语言，不进入表单。 */
    private static final List<VisibleRequirementField> VISIBLE_REQUIREMENT_FIELDS = List.of(
            new VisibleRequirementField("subject", List.of("subject")),
            new VisibleRequirementField("academic_level", List.of("academic_level", "academicLevel")),
            new VisibleRequirementField("citation_style", List.of("citation_style", "citationStyle")),
            new VisibleRequirementField("estimated_length", List.of("estimated_length", "estimatedLength", "pageLength")),
            new VisibleRequirementField("deliverable_language", List.of("deliverable_language", "deliverableLanguage"))
    );

    private VerlaFrontendPayloadSanitizer() {
    }

    public static Map<String, Object> sanitize(String eventType, Map<String, Object> payload) {
        if (payload == null || payload.isEmpty()) {
            return payload;
        }
        if (!shouldFilterRequirementForm(eventType)) {
            return payload;
        }
        if (isSchemaBackedRequirementForm(payload.get("requirementForm"))) {
            return payload;
        }
        Map<String, Object> sanitized = new LinkedHashMap<>(payload);
        sanitized.put("requirementForm", filterRequirementForm(payload.get("requirementForm")));
        return sanitized;
    }

    private static boolean shouldFilterRequirementForm(String eventType) {
        return VerlaAgentEventType.ASSIGNMENT_DEEP_UNDERSTANDING_COMPLETED.name().equals(eventType)
                || VerlaAgentEventType.ASSIGNMENT_CLARIFY_FORM_READY.name().equals(eventType);
    }

    private static boolean isSchemaBackedRequirementForm(Object rawRequirementForm) {
        return rawRequirementForm instanceof Map<?, ?> rawMap && rawMap.containsKey("schema");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> filterRequirementForm(Object rawRequirementForm) {
        if (!(rawRequirementForm instanceof Map<?, ?> rawMap)) {
            return Map.of();
        }
        Map<String, Object> source = (Map<String, Object>) rawMap;
        Map<String, Object> visible = new LinkedHashMap<>();
        for (VisibleRequirementField field : VISIBLE_REQUIREMENT_FIELDS) {
            Object value = firstPresent(source, field.aliases());
            if (value != null) {
                visible.put(field.outputKey(), value);
            }
        }
        // 保留 schema 定义数组（含按 Output Language 生成的字段 label / helpText），
        // 前端 buildFieldFromDefinition 优先使用后端 label 渲染表单字段名。
        // 其中的 output_language 字段定义属于内部 Agent 语言，必须在这里剥掉。
        Object fields = source.get(FIELDS_KEY);
        if (fields instanceof List<?> list && !list.isEmpty()) {
            List<Object> visibleFields = new ArrayList<>();
            for (Object item : list) {
                if (!isOutputLanguageFieldDefinition(item)) {
                    visibleFields.add(item);
                }
            }
            if (!visibleFields.isEmpty()) {
                visible.put(FIELDS_KEY, visibleFields);
            }
        }
        return visible;
    }

    private static boolean isOutputLanguageFieldDefinition(Object item) {
        if (!(item instanceof Map<?, ?> definition)) {
            return false;
        }
        for (String key : List.of("backendKey", "backend_key", "key", "id")) {
            Object raw = definition.get(key);
            if (!(raw instanceof String text)) {
                continue;
            }
            String normalized = text.trim().toLowerCase().replace("_", "").replace("-", "");
            if (normalized.startsWith("field")) {
                normalized = normalized.substring("field".length());
            }
            if ("outputlanguage".equals(normalized)) {
                return true;
            }
        }
        return false;
    }

    private static Object firstPresent(Map<String, Object> source, List<String> aliases) {
        for (String alias : aliases) {
            if (source.containsKey(alias)) {
                return source.get(alias);
            }
        }
        return null;
    }

    private record VisibleRequirementField(String outputKey, List<String> aliases) {
    }
}
