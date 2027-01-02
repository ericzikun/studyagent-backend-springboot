package com.studyagent.infra.service.notify;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.studyagent.service.domain.notify.NotifyMessage;
import com.studyagent.service.domain.notify.NotifySendResult;
import com.studyagent.service.domain.notify.NotifySender;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Component
@RequiredArgsConstructor
public class RobotNotifySender implements NotifySender {

    private static final java.util.regex.Pattern CARD_HEADING =
            java.util.regex.Pattern.compile("^#{1,6}\\s+(.*)$");
    private static final java.util.regex.Pattern CARD_BARE_URL =
            java.util.regex.Pattern.compile("(?<!\\()(?<!\\[)(https?://[^\\s<>()]+)");

    private final WebClient webClient;
    private final RobotWebhookConfigLoader configLoader;

    @Override
    public boolean supportsTarget(String target) {
        return configLoader.hasTarget(target);
    }

    @Override
    public NotifySendResult send(NotifyMessage message) {
        boolean review = "B31".equals(message.getSourceService());
        RobotWebhookConfigLoader.RobotEndpoint endpoint = configLoader.getEndpoint(message.getTarget());
        Map<String, Object> payload = buildFeishuPayload(message, endpoint.getSecret());

        try {
            String responseBody = webClient.post()
                    .uri(endpoint.getWebhookUrl())
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(payload)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block(Duration.ofSeconds(10));

            if (!isFeishuSuccess(responseBody)) {
                // B31 records indeterminate outcomes for manual follow-up, never automatic replay.
                if (review) {
                    return NotifySendResult.builder().success(false)
                            .retryable(!explicitRejection(responseBody)).build();
                }
                log.warn("feishu send rejected: target={}, response={}", message.getTarget(), responseBody);
                return NotifySendResult.builder()
                        .success(false)
                        .errorMessage("feishu api rejected message")
                        .retryable(false)
                        .build();
            }

            return NotifySendResult.builder()
                    .success(true)
                    .deliveryId(generateDeliveryId())
                    .retryable(false)
                    .build();
        } catch (Exception ex) {
            if (review) return NotifySendResult.builder().success(false).retryable(true).build();
            log.error("feishu send error: target={}, message={}", message.getTarget(), ex.getMessage(), ex);
            return NotifySendResult.builder()
                    .success(false)
                    .errorMessage(ex.getMessage())
                    .retryable(true)
                    .build();
        }
    }

    Map<String, Object> buildFeishuPayload(NotifyMessage message, String secret) {
        String contentType = StringUtils.defaultIfBlank(message.getContentType(), "markdown");
        Map<String, Object> payload = new LinkedHashMap<>();

        if ("text".equalsIgnoreCase(contentType)) {
            payload.put("msg_type", "text");
            payload.put("content", Map.of("text", buildTextMessage(message)));
        } else {
            // 飞书 post 的 text 标签不渲染 Markdown；改用 interactive 卡片 + lark_md。
            payload.put("msg_type", "interactive");
            payload.put("card", Map.of(
                    "config", Map.of("wide_screen_mode", true),
                    "header", Map.of(
                            "title", Map.of("tag", "plain_text", "content", buildMarkdownTitle(message)),
                            "template", resolveHeaderTemplate(message.getLevel())
                    ),
                    "elements", List.of(Map.of(
                            "tag", "div",
                            "text", Map.of("tag", "lark_md", "content", buildCardMarkdown(message))
                    ))
            ));
        }

        if (StringUtils.isNotBlank(secret)) {
            long timestamp = System.currentTimeMillis() / 1000;
            payload.put("timestamp", String.valueOf(timestamp));
            payload.put("sign", buildFeishuSign(timestamp, secret));
        }
        return payload;
    }

    private String buildMarkdownTitle(NotifyMessage message) {
        return "【通知级别：" + resolveLevelLabel(message.getLevel()) + "】" + StringUtils.defaultString(message.getTitle());
    }

    /**
     * 飞书卡片 lark_md 的正文；标题由 card.header 承担，不再输出 #### 标题。
     */
    private String buildCardMarkdown(NotifyMessage message) {
        StringBuilder builder = new StringBuilder();
        builder.append("**通知级别**：").append(resolveLevelLabel(message.getLevel())).append("\n");
        builder.append("**来源服务**：").append(StringUtils.defaultString(message.getSourceService())).append("\n");
        builder.append("**触发时间**：").append(StringUtils.defaultString(message.getTimestamp())).append("\n\n");
        builder.append("**通知内容**：\n")
                .append(normalizeCardMarkdown(message.getContent()));

        if (message.getMetadata() != null && !message.getMetadata().isEmpty()) {
            builder.append("\n\n**补充信息**：\n");
            for (Map.Entry<String, Object> entry : message.getMetadata().entrySet()) {
                builder.append("- ")
                        .append(resolveMetadataDisplayKey(entry.getKey()))
                        .append("：")
                        .append(String.valueOf(entry.getValue()))
                        .append("\n");
            }
        }
        return builder.toString();
    }

    /**
     * 飞书卡片 lark_md 不支持标题语法；把 Markdown 标题降级为加粗，并把裸 URL 变成可点击链接。
     */
    static String normalizeCardMarkdown(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (String line : raw.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
            String normalized = line;
            var heading = CARD_HEADING.matcher(normalized);
            if (heading.matches()) {
                normalized = "**" + heading.group(1).trim() + "**";
            }
            if (normalized.startsWith("> ")) {
                normalized = normalized.substring(2);
            }
            normalized = CARD_BARE_URL.matcher(normalized).replaceAll("[$1]($1)");
            out.append(normalized).append('\n');
        }
        return out.toString().stripTrailing();
    }

    private String resolveHeaderTemplate(String rawLevel) {
        String level = StringUtils.lowerCase(StringUtils.defaultIfBlank(rawLevel, "info"));
        return switch (level) {
            case "warn" -> "orange";
            case "error", "critical" -> "red";
            default -> "blue";
        };
    }

    private String buildTextMessage(NotifyMessage message) {
        String levelLabel = resolveLevelLabel(message.getLevel());
        StringBuilder builder = new StringBuilder();
        builder.append("[通知级别：")
                .append(levelLabel)
                .append("] ")
                .append(StringUtils.defaultString(message.getTitle()))
                .append("\n来源服务：").append(StringUtils.defaultString(message.getSourceService()))
                .append("\n触发时间：").append(StringUtils.defaultString(message.getTimestamp()))
                .append("\n通知内容：").append(StringUtils.defaultString(message.getContent()));

        if (message.getMetadata() != null && !message.getMetadata().isEmpty()) {
            builder.append("\n补充信息：");
            for (Map.Entry<String, Object> entry : message.getMetadata().entrySet()) {
                builder.append("\n- ")
                        .append(resolveMetadataDisplayKey(entry.getKey()))
                        .append("：")
                        .append(String.valueOf(entry.getValue()));
            }
        }
        return builder.toString();
    }

    private String resolveLevelLabel(String rawLevel) {
        String level = StringUtils.lowerCase(StringUtils.defaultIfBlank(rawLevel, "info"));
        return switch (level) {
            case "warn" -> "警告";
            case "error" -> "错误";
            case "critical" -> "紧急";
            default -> "信息";
        };
    }

    private String resolveMetadataDisplayKey(String rawKey) {
        String key = StringUtils.lowerCase(StringUtils.defaultString(rawKey));
        return switch (key) {
            case "scene" -> "业务场景";
            case "env" -> "运行环境";
            case "operator" -> "触发人";
            case "service" -> "服务模块";
            default -> StringUtils.defaultString(rawKey);
        };
    }

    private boolean explicitRejection(String body) {
        try {
            JsonObject receipt = JsonParser.parseString(body).getAsJsonObject();
            var code = receipt.has("code") ? receipt.get("code") : receipt.get("StatusCode");
            return code != null && code.getAsInt() != 0;
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    private boolean isFeishuSuccess(String responseBody) {
        if (StringUtils.isBlank(responseBody)) {
            return false;
        }
        try {
            JsonObject jsonObject = JsonParser.parseString(responseBody).getAsJsonObject();
            if (jsonObject.has("code")) {
                return jsonObject.get("code").getAsInt() == 0;
            }
            if (jsonObject.has("StatusCode")) {
                return jsonObject.get("StatusCode").getAsInt() == 0;
            }
            return false;
        } catch (Exception ex) {
            return false;
        }
    }

    private String buildFeishuSign(long timestamp, String secret) {
        try {
            String stringToSign = timestamp + "\n" + secret;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(stringToSign.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getEncoder().encodeToString(mac.doFinal());
        } catch (Exception ex) {
            throw new IllegalStateException("failed to sign feishu request", ex);
        }
    }

    private String generateDeliveryId() {
        return "fs_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}
