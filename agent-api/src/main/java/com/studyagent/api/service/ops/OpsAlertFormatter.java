package com.studyagent.api.service.ops;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.common.verla.id.VerlaPublicIdMapper;
import com.studyagent.service.domain.verla.VerlaConversation;
import com.studyagent.service.domain.verla.VerlaSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 组装 OPS 告警标题与正文，并对错误文本做脱敏/截断。
 */
@Component
public class OpsAlertFormatter {

    private static final int TITLE_MAX = 80;
    private static final int CONTENT_MAX = 1000;
    private static final int ERROR_MAX = 300;

    private static final Pattern SK_KEY = Pattern.compile("sk-[A-Za-z0-9_-]{8,}");
    private static final Pattern BEARER = Pattern.compile("(?i)bearer\\s+[A-Za-z0-9._-]+");
    private static final Pattern SECRET_PARAM = Pattern.compile(
            "(?i)(access_token|token|secret|password|api[_-]?key)=([^&\\s]+)");
    private static final Pattern EMAIL = Pattern.compile(
            "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

    private final String publicSiteUrl;
    private final ObjectMapper objectMapper;

    public OpsAlertFormatter(@Value("${app.public-site-url:https://verla.io}") String publicSiteUrl,
                             ObjectMapper objectMapper) {
        this.publicSiteUrl = stripTrailingSlash(publicSiteUrl);
        this.objectMapper = objectMapper;
    }

    public String buildTitle(OpsAlertKind kind, VerlaSession session, String env) {
        return buildTitle(kind, session, env, false);
    }

    public String buildTitle(OpsAlertKind kind, VerlaSession session, String env, boolean isExamPrep) {
        String title = String.format("【%s】%s · %s", kind.label(), featureLabel(session, isExamPrep), safeEnv(env));
        return truncate(title, TITLE_MAX);
    }

    public String buildContent(OpsAlertKind kind,
                               VerlaSession session,
                               VerlaConversation conversation,
                               Map<String, Object> payload,
                               String eventType) {
        return buildContent(kind, session, conversation, payload, eventType, false);
    }

    public String buildContent(OpsAlertKind kind,
                               VerlaSession session,
                               VerlaConversation conversation,
                               Map<String, Object> payload,
                               String eventType,
                               boolean isExamPrep) {
        String userId = conversation == null || conversation.getUserId() == null
                ? "—" : conversation.getUserId();
        String publicId = publicId(session.getConversationId());
        String conversationLabel = publicId == null
                ? String.valueOf(session.getConversationId())
                : publicId + "（id=" + session.getConversationId() + "）";

        StringBuilder sb = new StringBuilder();
        sb.append("- 会话：").append(conversationLabel).append('\n');
        sb.append("- 用户：").append(userId).append('\n');
        sb.append("- 阶段：").append(kind.label()).append('\n');
        sb.append("- 耗时：").append(formatDuration(session)).append('\n');
        sb.append("- 错误：").append(extractError(payload, session)).append('\n');
        sb.append("- 额度：").append(refundLabel(session)).append('\n');
        if (eventType != null && !eventType.isBlank()) {
            sb.append("- 事件：").append(eventType).append('\n');
        }
        String userPagePath = userPagePath(session, isExamPrep);
        if (publicId != null && userPagePath != null) {
            sb.append("- 用户页：").append(publicSiteUrl).append(userPagePath).append(publicId).append('\n');
        }
        if (session.getConversationId() != null) {
            sb.append("- 管理台：").append(publicSiteUrl)
                    .append("/admin/conversations/").append(session.getConversationId()).append("/view");
        }
        return truncate(sb.toString().trim(), CONTENT_MAX);
    }

    String extractError(Map<String, Object> payload, VerlaSession session) {
        String error = firstText(payload, "errorMessage", "finalResult", "message");
        if (isBlank(error)) {
            error = firstText(parseErrorJson(session == null ? null : session.getErrorJson()),
                    "errorMessage", "finalResult", "message");
        }
        if (isBlank(error)) {
            return "—";
        }
        return truncate(sanitize(error), ERROR_MAX);
    }

    static String sanitize(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s+", " ").trim();
        value = SK_KEY.matcher(value).replaceAll("sk-***");
        value = BEARER.matcher(value).replaceAll("Bearer ***");
        value = SECRET_PARAM.matcher(value).replaceAll("$1=***");
        value = EMAIL.matcher(value).replaceAll("***@***");
        return value;
    }

    static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        if (value.length() <= max) {
            return value;
        }
        return value.substring(0, Math.max(0, max - 1)) + "…";
    }

    private Map<String, Object> parseErrorJson(String errorJson) {
        if (isBlank(errorJson)) {
            return null;
        }
        try {
            return objectMapper.readValue(errorJson, new TypeReference<Map<String, Object>>() {});
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String firstText(Map<String, Object> source, String... keys) {
        if (source == null) {
            return null;
        }
        for (String key : keys) {
            Object value = source.get(key);
            if (value instanceof String text && !text.isBlank()) {
                return text;
            }
        }
        return null;
    }

    private String featureLabel(VerlaSession session, boolean isExamPrep) {
        if (session == null) {
            return "Task";
        }
        String kind = upper(session.getKind());
        String feature = upper(session.getFeatureCode());
        if ("SIMULATION".equals(kind)) {
            return "Simulation";
        }
        if ("MATERIALS".equals(kind)) {
            return "Materials";
        }
        if ("NOTE".equals(kind) || "DEMO_NOTE_MAKER".equals(feature)) {
            return isExamPrep ? "Exam Prep" : "AI Notes";
        }
        if ("AI_DETECTION".equals(feature)) {
            return "AI Detection";
        }
        if ("AI_HUMANIZER".equals(feature)) {
            return "Humanizer";
        }
        return "Assignment";
    }

    private static String userPagePath(VerlaSession session, boolean isExamPrep) {
        String kind = upper(session.getKind());
        String feature = upper(session.getFeatureCode());
        if ("NOTE".equals(kind) || "DEMO_NOTE_MAKER".equals(feature)) {
            return isExamPrep ? "/exam-prep/" : "/note-maker/";
        }
        if ("AI_DETECTION".equals(feature)) {
            return "/ai-detection/";
        }
        if ("AI_HUMANIZER".equals(feature)) {
            return "/humanizer/";
        }
        if ("ASSIGNMENT".equals(kind)) {
            return "/assignments/";
        }
        // Simulation / Materials 的前端路由未在本仓库确认，只给管理台链接
        return null;
    }

    private static String formatDuration(VerlaSession session) {
        LocalDateTime start = session.getStartedAt() != null ? session.getStartedAt() : session.getCreatedAt();
        if (start == null) {
            return "—";
        }
        LocalDateTime end = session.getEndedAt() != null ? session.getEndedAt() : LocalDateTime.now();
        long seconds = Math.max(0, Duration.between(start, end).getSeconds());
        if (seconds < 60) {
            return seconds + "s";
        }
        long minutes = seconds / 60;
        long rest = seconds % 60;
        if (minutes < 60) {
            return rest > 0 ? minutes + "m " + rest + "s" : minutes + "m";
        }
        long hours = minutes / 60;
        long restMinutes = minutes % 60;
        return restMinutes > 0 ? hours + "h " + restMinutes + "m" : hours + "h";
    }

    private static String refundLabel(VerlaSession session) {
        if (session.getQuotaLedgerId() == null) {
            return "—";
        }
        return "失败路径已触发退款（ledger " + session.getQuotaLedgerId() + "）";
    }

    private static String publicId(Long conversationId) {
        if (conversationId == null) {
            return null;
        }
        try {
            return VerlaPublicIdMapper.conversation(conversationId);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String safeEnv(String env) {
        return isBlank(env) ? "unknown" : env.trim();
    }

    private static String stripTrailingSlash(String url) {
        if (url == null || url.isBlank()) {
            return "https://verla.io";
        }
        String value = url.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    private static String upper(String value) {
        return value == null ? null : value.toUpperCase(java.util.Locale.ROOT);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
