package com.studyagent.infra.service.billing.review;

import com.studyagent.infra.service.notify.RobotNotifySender;
import com.studyagent.service.domain.notify.NotifyMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.time.Instant;
import java.util.Set;

/** Explicit review routes only. No payment channel fallback and no personal or payment identifiers. */
@Component
final class ReviewDelivery {
    private final RobotNotifySender sender;
    private final String route,backup;
    private final boolean enabled;

    ReviewDelivery(RobotNotifySender sender,@Value("${notify.enabled:false}") String notify,
                   @Value("${billing.review.reminders:false}") String reminders,
                   @Value("${billing.review.route:}") String route,@Value("${billing.review.backup:}") String backup) {
        this.sender=sender;
        this.route=route.trim().toLowerCase(java.util.Locale.ROOT);
        this.backup=backup.trim().toLowerCase(java.util.Locale.ROOT);
        enabled="true".equalsIgnoreCase(notify) && "true".equalsIgnoreCase(reminders)
                && !this.route.isBlank() && !this.backup.isBlank() && !this.route.equals(this.backup);
    }
    boolean enabled() {
        try {return enabled && sender.supportsTarget(route) && sender.supportsTarget(backup);}
        catch(RuntimeException unavailable) {return false;}
    }
    String send(BillingReviewPatrol.Dispatch d) {
        if(!enabled) return "OFF";
        boolean escalation=Set.of("OVERDUE","BACKUP").contains(d.stage());
        String target=escalation?backup:route;
        if(!sender.supportsTarget(target)) return "FAILED";
        String reason=switch(d.stage()) {
            case "OVERDUE" -> "已逾期，需替补跟进";
            case "BACKUP" -> "尚未认领，请替补接手";
            case "SOON" -> "即将到期";
            default -> "有新待办";
        };
        var result=sender.send(NotifyMessage.builder().sourceService("B31").target(target)
                .title("计费审核 · "+d.env()).level(escalation?"error":"warn").contentType("text")
                .timestamp(Instant.now().toString()).content((d.queue().equals("FINANCE")?"资金":"技术")+"队列"+reason+
                        "，请前往受保护的审核站核实。案件号 "+d.caseRef()).build());
        return result.isSuccess()?"SENT":result.isRetryable()?"UNKNOWN":"FAILED";
    }
}
