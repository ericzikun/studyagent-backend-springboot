package com.studyagent.api.service.ops;

import com.studyagent.api.config.OpsAlertProperties;
import com.studyagent.api.service.robot.RobotNotifyRouteKind;
import com.studyagent.api.service.robot.RobotNotifyService;
import com.studyagent.infra.mq.OutboxDispatchTransactions.Exhausted;
import com.studyagent.service.application.VerlaSharedState;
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
        verify(robot).dispatch(eq(RobotNotifyRouteKind.OPS), anyString(), eq("dispatch"), eq("warning"),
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
        verify(robot).dispatch(eq(RobotNotifyRouteKind.OPS), eq("exhausted:1"), eq("dispatch"), eq("warning"),
                contains("重试耗尽"), contains("保留并发名额"), anyMap());
        verifyNoMoreInteractions(robot);
    }
}
