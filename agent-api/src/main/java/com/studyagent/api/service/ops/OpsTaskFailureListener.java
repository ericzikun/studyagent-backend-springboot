package com.studyagent.api.service.ops;

import com.studyagent.service.application.verla.notification.OpsTaskFailureEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 在 Verla inbox 事务提交后，把失败告警投递到独立线程池。
 *
 * <p>这里只做一次 execute()，不查询 DB、不发 HTTP，保证不会阻塞 MQ 消费线程
 * 和原有业务链路。队列满时 AbortPolicy 直接拒绝并记日志。</p>
 */
@Slf4j
@Component
public class OpsTaskFailureListener {

    private final OpsAlertService opsAlertService;
    private final Executor opsAlertExecutor;

    public OpsTaskFailureListener(OpsAlertService opsAlertService,
                                  @Qualifier("opsAlertExecutor") Executor opsAlertExecutor) {
        this.opsAlertService = opsAlertService;
        this.opsAlertExecutor = opsAlertExecutor;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onFailure(OpsTaskFailureEvent event) {
        if (event == null) {
            return;
        }
        try {
            opsAlertExecutor.execute(() -> {
                try {
                    opsAlertService.handle(event);
                } catch (Exception e) {
                    log.warn("[ops-alert] async handle failed sessionId={} type={}: {}",
                            event.sessionId(), event.eventType(), e.getMessage());
                }
            });
        } catch (RejectedExecutionException e) {
            log.warn("[ops-alert] executor rejected sessionId={} type={}",
                    event.sessionId(), event.eventType());
        } catch (Exception e) {
            log.warn("[ops-alert] submit failed sessionId={} type={}: {}",
                    event.sessionId(), event.eventType(), e.getMessage());
        }
    }
}
