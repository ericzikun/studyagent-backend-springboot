package com.studyagent.api.service.ops;

import com.studyagent.api.config.OpsAlertProperties;
import com.studyagent.api.service.robot.RobotNotifyRouteKind;
import com.studyagent.api.service.robot.RobotNotifyService;
import com.studyagent.infra.mq.OutboxDispatchTransactions.Exhausted;
import com.studyagent.service.application.NotifyApplicationService;
import com.studyagent.service.application.VerlaSharedState;
import com.studyagent.service.config.NotifyConfig;
import com.studyagent.service.domain.notify.NotifySendResult;
import com.studyagent.service.domain.notify.NotifySender;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.*;

class DispatchAlertsTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final VerlaSharedState shared = mock(VerlaSharedState.class);
    private final OpsAlertProperties ops = new OpsAlertProperties();
    private final RobotNotifyService robot = mock(RobotNotifyService.class);
    private final DispatchAlerts alerts = new DispatchAlerts(db, shared, ops, robot, Runnable::run);

    @Test
    void onlyDueOwnersSendLongOccupancyAlerts() {
        ops.setEnabled(true);
        ops.setDryRun(false);
        alerts.assignment = 90;
        alerts.repeat = 60;
        when(db.queryForList(anyString())).thenReturn(List.of(
                Map.of("pool_code", "assignment", "session_id", 1, "age_minutes", 89),
                Map.of("pool_code", "assignment", "session_id", 2, "age_minutes", 90,
                        "occupied", 2, "max_concurrency", 4, "status", "CANCELLING")));
        when(shared.claim("dispatch:long:online:assignment:2", Duration.ofHours(1))).thenReturn("owner", (String) null);
        alerts.scan();
        alerts.scan();
        verify(shared, times(2)).claim(anyString(), any());
        verify(robot).dispatch(eq(RobotNotifyRouteKind.OPS), anyString(), eq("dispatch"), eq("warn"),
                contains("长期占用"), contains("2/4"), anyMap());
        verifyNoMoreInteractions(robot);
    }

    @Test
    void exhaustionHonorsSwitchDryRunAndRateLimit() {
        var event = new Exhausted(1, "cmd.assignment.run", 2L, true, true);
        alerts.exhausted(event);
        verifyNoInteractions(shared, robot);
        ops.setEnabled(true);
        when(shared.countThisMinute(anyString())).thenReturn(1, 8, 9);
        alerts.exhausted(event);
        verifyNoInteractions(robot);
        ops.setDryRun(false);
        alerts.exhausted(event);
        alerts.exhausted(event);
        verify(robot).dispatch(eq(RobotNotifyRouteKind.OPS), eq("exhausted:1"), eq("dispatch"), eq("warn"),
                contains("重试耗尽"), contains("保留并发名额"), anyMap());
        verifyNoMoreInteractions(robot);
    }

    @Test
    void allDispatchAlertsPassNotificationValidation() {
        ops.setEnabled(true);
        ops.setDryRun(false);
        ops.setEnv("staging");
        var config = new NotifyConfig();
        config.setEnabled(true);
        config.setApiToken("test-token");
        config.setDefaultEnv("test");
        config.getRobotTarget().setOps("staging-ops");
        var sender = mock(NotifySender.class);
        when(sender.supportsTarget("staging-ops")).thenReturn(true);
        when(sender.send(any())).thenReturn(NotifySendResult.builder().success(true).build());
        when(shared.claim(anyString(), any())).thenReturn("owner");
        when(shared.countThisMinute(anyString())).thenReturn(1);
        var service = new NotifyApplicationService(config, sender, shared);
        var dispatch = new DispatchAlerts(db, shared, ops, new RobotNotifyService(service, config), Runnable::run);
        when(db.queryForList(anyString())).thenReturn(List.of(Map.of("pool_code", "assignment",
                "session_id", 2, "age_minutes", 95, "status", "RUNNING", "occupied", 1, "max_concurrency", 8)));
        when(db.queryForList(DispatchAlerts.GAP_SQL)).thenReturn(List.of(Map.of("session_id", 3,
                "age_minutes", 12, "missing_seq", 2, "first_seq", 3, "last_seq", 4, "backlog", 2, "business", "assignment")));

        dispatch.exhausted(new Exhausted(1, "cmd.assignment.run", 2L, true, true));
        dispatch.scan();
        dispatch.scanGaps();

        for (String title : List.of("重试耗尽", "长期占用", "事件序号缺口")) {
            verify(sender).send(argThat(m -> "warn".equals(m.getLevel()) && "staging-ops".equals(m.getTarget())
                    && m.getTitle().startsWith("[staging]") && m.getTitle().contains(title)));
        }
    }
}
