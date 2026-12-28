package com.studyagent.api.service.robot;

import com.studyagent.infra.service.billing.RenewalCancellationAlerts;
import com.studyagent.infra.service.billing.RenewalCancellationAlerts.Kind;
import com.studyagent.infra.service.billing.RenewalCancellationAlerts.Notice;
import com.studyagent.infra.service.notify.RobotWebhookConfigLoader;
import com.studyagent.service.application.NotifyApplicationService;
import com.studyagent.service.application.request.NotifyDispatchRequest;
import com.studyagent.service.config.NotifyConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "notify.enabled", havingValue = "true")
public class RenewalCancellationAlertJob {
    private final RenewalCancellationAlerts alerts;
    private final RobotWebhookConfigLoader routes;
    private final NotifyConfig config;
    private final NotifyApplicationService sender;

    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean missingConfig = new AtomicBoolean();
    private static final DateTimeFormatter BEIJING = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));

    @Scheduled(cron = "${billing.renewal-cancellation.alert-cron:15 * * * * ?}")
    @Async("robotNotifyExecutor")
    public void check() {
        if (!running.compareAndSet(false, true)) return;
        try {
            if (!hasPaymentRoute()) {
                if (missingConfig.compareAndSet(false, true))
                    log.error("Cancellation alerts inactive: verify payment robot target");
                return;
            }
            missingConfig.set(false);
            alerts.scan(Instant.now().getEpochSecond(), this::send);
        } catch (RuntimeException failure) {
            log.error("Cancellation alert scan unavailable: verify migration 115 and robot configuration, reason={}",
                    failure.getClass().getSimpleName());
        } finally {
            running.set(false);
        }
    }

    private String target() {
        return config.getRobotTarget().getAssignment();
    }

    private boolean hasPaymentRoute() {
        String key = target();
        return key != null && !key.isBlank() && routes.hasTarget(key);
    }

    private static boolean validId(String id) {
        return id != null && !id.equalsIgnoreCase("all") && id.matches("[a-zA-Z0-9_-]{1,64}");
    }

    // Mentions are optional. Never send a partial pair or tag the entire group.
    private String ownerMentions() {
        var endpoint = routes.getEndpoint(target());
        String business = endpoint.getReviewBusinessUserId();
        String tech = endpoint.getReviewTechnicalUserId();
        if (!validId(business) || !validId(tech) || business.equalsIgnoreCase(tech)) return "";
        return "业务 <at id=" + business + "></at>  技术 <at id=" + tech + "></at>\n";
    }

    // Use the same route and sender as payment broadcasts, but wait for the actual provider result.
    boolean send(Notice n) {
        if (!hasPaymentRoute()) return false;
        String title = switch (n.kind()) {
            case FIRST -> "订阅取消结果待核实";
            case URGENT -> "紧急核对 · 订阅取消结果待核实";
            case REMINDER -> "已满 2 小时 · 订阅取消结果待核实";
            case ESCALATION -> "已满 24 小时 · 订阅取消升级处理";
            case CLOSED -> "订阅取消核对任务已关闭";
        };
        boolean closed = n.kind() == Kind.CLOSED;
        String body = "**核对单 #" + n.id() + "**  发票 " + safe(n.invoice()) + "\n";
        if (closed) {
            body += "原补偿任务已移除，停止提醒。最终续费状态以用户最新操作和 Stripe 为准。";
        } else {
            body += ownerMentions() + "用户 " + safe(n.user()) + "  订阅 " + safe(n.subscription())
                    + "\n已尝试 " + n.attempts() + " 次，系统仍无法确认取消结果。付款和续费状态待核实。"
                    + "\n本地周期截止（北京时间）" + (n.periodEnd() == null ? "未知" : BEIJING.format(Instant.ofEpochSecond(n.periodEnd())))
                    + "，实际扣款时间请查 Stripe。"
                    + "\n请先核实用户是否后来恢复续费，再核对原票与当前订阅。"
                    + "若已付清且取消意愿仍有效，保留本期权益并核实到期停续。请勿重复退款或补扣。";
        }
        var result = sender.dispatch(NotifyDispatchRequest.builder()
                .eventId(n.eventId()).sourceService("springboot_backend").scene("notify.billing.cancellation-review")
                .target(target()).env(config.getDefaultEnv()).level(closed ? "info" : "error")
                .title("[" + config.getDefaultEnv() + "] " + title).contentType("markdown").content(body).build(),
                config.getApiToken());
        return result != null && result.getCode() == 0 && result.getData() != null
                && "sent".equals(result.getData().getStatus());
    }

    private static String safe(String id) {
        return id != null && id.matches("[a-zA-Z0-9_-]{1,128}") ? id : "待核实";
    }
}
