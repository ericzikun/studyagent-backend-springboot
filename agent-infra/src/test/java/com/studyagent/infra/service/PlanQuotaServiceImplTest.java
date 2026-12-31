package com.studyagent.infra.service;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.stripe.Stripe;
import com.stripe.model.Subscription;
import com.studyagent.common.datetime.DateTimeFormats;
import com.studyagent.infra.entity.AiFeatureDefsEntity;
import com.studyagent.infra.entity.QuotaLedgerEntity;
import com.studyagent.infra.entity.SubscriptionPlanEntity;
import com.studyagent.infra.entity.UserAiQuotaEntity;
import com.studyagent.infra.entity.UserSubscriptionEntity;
import com.studyagent.infra.mapper.AiFeatureDefsMapper;
import com.studyagent.infra.mapper.QuotaLedgerMapper;
import com.studyagent.infra.mapper.SubscriptionPlanMapper;
import com.studyagent.infra.mapper.UserAiQuotaMapper;
import com.studyagent.infra.mapper.UserSubscriptionMapper;
import com.studyagent.infra.service.simulation.SimulationQuotaLedgerService;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

@ExtendWith(MockitoExtension.class)
class PlanQuotaServiceImplTest {
    @Mock
    private SubscriptionPlanMapper subscriptionPlanMapper;
    @Mock
    private AiFeatureDefsMapper aiFeatureDefsMapper;
    @Mock
    private UserAiQuotaMapper userAiQuotaMapper;
    @Mock
    private QuotaLedgerMapper quotaLedgerMapper;
    @Mock
    private UserSubscriptionMapper userSubscriptionMapper;
    @Mock
    private QuotaGrantAnalyticsPublisher quotaGrantAnalyticsPublisher;

    @Test
    void explicitResetAndClearUseSnapshotTimeWithoutResolvingStripeTime() {
        var service=org.mockito.Mockito.spy(new PlanQuotaServiceImpl(subscriptionPlanMapper,aiFeatureDefsMapper,userAiQuotaMapper,quotaLedgerMapper,userSubscriptionMapper));
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan("basic_monthly",3L,3L,2L));
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(
                quota(11L,"task_create",0L,0L,0L),quota(12L,"ai_detection",0L,0L,0L),quota(13L,"humanizer",0L,0L,0L),quota(14L,"note_infographic",0L,0L,0L),quota(15L,"exam_prep_infographic",0L,0L,0L));
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        var business=Instant.parse("2026-12-09T02:00:00Z");
        service.resetFromPaidInvoiceAt("user","sub","basic_monthly",business,business.plusSeconds(86400),"in",business);
        service.clearPlanQuotaAt("user","sub","basic_monthly","clear",business);
        verify(service,never()).resolveRefreshTime(any(String.class),any());
        var ledgers=ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper,times(5)).insert(ledgers.capture());
        assertEquals(java.util.Set.of("task_create","ai_detection","humanizer","note_infographic","exam_prep_infographic"),
                ledgers.getAllValues().stream().map(QuotaLedgerEntity::getFeatureCode).collect(java.util.stream.Collectors.toSet()));
        for(var ledger:ledgers.getAllValues())assertEquals(DateTimeFormats.fromInstant(business),ledger.getCreatedAt());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,()->service.resetFromPaidInvoiceAt("user","sub","basic_monthly",business,business,"in",null));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,()->service.clearPlanQuotaAt("user","sub","basic_monthly","clear",null));
    }

    @Test
    void simulationDisplayLedgerReceivesGrantAndClear() {
        SubscriptionPlanEntity plan = plan("basic_monthly", 3L, 3L, 2L);
        UserAiQuotaEntity assignment = quota(11L, "task_create", 0L, 0L, 0L);
        UserAiQuotaEntity detection = quota(12L, "ai_detection", 0L, 0L, 0L);
        UserAiQuotaEntity humanizer = quota(13L, "humanizer", 0L, 0L, 0L);
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setClerkUserId("user");
        subscription.setStripeSubscriptionId("sub");
        subscription.setPlanCode("basic_monthly");
        subscription.setQuotaPeriodStart(LocalDateTime.of(2026, 11, 22, 9, 17));
        subscription.setQuotaPeriodEnd(LocalDateTime.of(2026, 12, 22, 9, 17));

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class)))
                .thenReturn(assignment, detection, humanizer);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);
        SimulationQuotaLedgerService simulationLedger = mock(SimulationQuotaLedgerService.class);
        ReflectionTestUtils.setField(service, "simulationQuotaLedgerService", simulationLedger);

        Instant start = Instant.parse("2026-11-22T09:17:00Z");
        Instant end = Instant.parse("2026-12-22T09:17:00Z");
        Instant businessNow = Instant.parse("2026-11-22T10:00:00Z");
        service.resetFromPaidInvoice("user", "sub", "basic_monthly", start, end, "in_1");
        verify(simulationLedger).recordPlanGrant(
                eq("user"), eq("sub"), eq("basic_monthly"), eq("plan_reset"),
                eq("invoice"), eq("in_1"), eq("invoice"), eq(false), eq(3L),
                any(LocalDateTime.class), any(LocalDateTime.class), any(LocalDateTime.class));

        service.clearPlanQuotaAt("user", "sub", "basic_monthly", "subscription:sub:deleted", businessNow);
        verify(simulationLedger).recordPlanClear(
                eq("user"), eq("sub"), eq("basic_monthly"), eq(3L),
                any(LocalDateTime.class), eq("UTC"), any(LocalDateTime.class),
                eq("subscription:sub:deleted"), any(LocalDateTime.class));
    }

    @Test
    void simulationClearUsesCapturedWindowAfterSubscriptionNormalization() {
        SubscriptionPlanEntity plan = plan("basic_monthly", 3L, 3L, 2L);
        UserSubscriptionEntity normalized = new UserSubscriptionEntity();
        normalized.setClerkUserId("user");
        normalized.setStatus("canceled");

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(normalized);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);
        SimulationQuotaLedgerService simulationLedger = mock(SimulationQuotaLedgerService.class);
        ReflectionTestUtils.setField(service, "simulationQuotaLedgerService", simulationLedger);

        LocalDateTime capturedStart = LocalDateTime.of(2026, 11, 22, 11, 41, 14);
        LocalDateTime capturedEnd = capturedStart.plusMonths(1);
        service.clearPlanQuotaAt("user", "sub", "basic_monthly", "subscription:sub:deleted",
                Instant.parse("2026-11-22T11:42:29Z"),
                capturedStart, capturedEnd, "UTC");

        verify(simulationLedger).recordPlanClear(
                eq("user"), eq("sub"), eq("basic_monthly"), eq(3L),
                eq(capturedStart), eq("UTC"), eq(capturedEnd),
                eq("subscription:sub:deleted"), any(LocalDateTime.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"subscription_initial,false", "subscription_intro_trial,false",
            "subscription_intro_trial,true"})
    void delayedInitialReceiptPreservesAlreadyConsumedRefresh(String kind, boolean advanced) {
        com.studyagent.infra.testutil.MybatisPlusTableInfoTestHelper.initTableInfo(UserAiQuotaEntity.class);
        var service = new PlanQuotaServiceImpl(subscriptionPlanMapper, aiFeatureDefsMapper,
                userAiQuotaMapper, quotaLedgerMapper, userSubscriptionMapper);
        var simulation = mock(SimulationQuotaLedgerService.class);
        ReflectionTestUtils.setField(service, "simulationQuotaLedgerService", simulation);
        String code = "subscription_initial".equals(kind) ? "basic_monthly" : "pro_trial_to_monthly";
        var start = Instant.parse("2026-12-14T18:25:06Z");
        var end = start.plusSeconds(7 * 86400);
        var stamp = "subscription_initial".equals(kind) ? DateTimeFormats.fromInstant(start)
                : LocalDateTime.ofInstant(start, java.time.ZoneOffset.UTC);
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(plan(code, 1L, 3000L, 1000L));
        var prior = new java.util.ArrayList<QuotaLedgerEntity>();
        for (String feature : List.of("ai_detection", "simulation")) {
            var row = new QuotaLedgerEntity();
            row.setLedgerType("plan_refresh");
            row.setClerkUserId("user");
            row.setFeatureCode(feature);
            row.setSubscriptionId("sub");
            row.setSourceId("sub");
            row.setSourceType("subscription");
            row.setBizContext(String.format(
                    "{\"plan_code\":\"%s\",\"quota_period_start\":\"%s\",\"quota_period_end\":\"%s\"}",
                    code, stamp, stamp.plusDays(7)));
            prior.add(row);
        }
        org.mockito.Mockito.lenient().when(quotaLedgerMapper.selectList(any())).thenReturn(prior);
        var detection = quota(12L, "ai_detection", 0L, 44L, 0L);
        detection.setPlanPeriodStart(advanced ? stamp.plusDays(7) : stamp);
        detection.setPlanPeriodEnd(stamp.plusDays(advanced ? 37 : 7));
        when(userAiQuotaMapper.selectOne(any())).thenAnswer(call -> {
            var q = (com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<?>) call.getArgument(0);
            q.getSqlSegment();
            var values = q.getParamNameValuePairs().values();
            if (values.contains("ai_detection")) return detection;
            return quota(11L, "task_create", 0L, 0L, 0L);
        });
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        service.resetFromPaidInvoice("user", "sub", code, start, end, "in_trial", kind);
        assertEquals(44L, detection.getPlanBalance());
        assertEquals(advanced ? stamp.plusDays(7) : DateTimeFormats.fromInstant(start), detection.getPlanPeriodStart());
        assertEquals(advanced ? stamp.plusDays(37) : DateTimeFormats.fromInstant(end), detection.getPlanPeriodEnd());
        var ledger = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper, times(4)).insert(ledger.capture());
        assertTrue(ledger.getAllValues().stream().noneMatch(l -> "ai_detection".equals(l.getFeatureCode())));
        org.mockito.Mockito.verifyNoInteractions(simulation);
    }

    @Test
    void resetFromPaidInvoice_isIdempotent_perInvoiceAndFeature() {
        SubscriptionPlanEntity plan = plan("basic_monthly", 3L, 3L, 2L);
        UserAiQuotaEntity assignment = quota(11L, "task_create", 1L, 0L, 0L);
        UserAiQuotaEntity detection = quota(12L, "ai_detection", 1L, 1L, 0L);
        UserAiQuotaEntity humanizer = quota(13L, "humanizer", 1L, 5L, 0L);

        AtomicInteger ledgerChecks = new AtomicInteger();
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class)))
                .thenAnswer(invocation -> ledgerChecks.incrementAndGet() <= 3 ? null : new QuotaLedgerEntity());
        when(userAiQuotaMapper.selectOne(any(Wrapper.class)))
                .thenReturn(assignment, detection, humanizer);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);
        attachPublisher(service);

        Instant start = Instant.parse("2026-06-15T00:00:00Z");
        Instant end = Instant.parse("2026-07-15T00:00:00Z");
        service.resetFromPaidInvoice("user_1", "sub_1", "basic_monthly", start, end, "in_1", "subscription_initial");
        service.resetFromPaidInvoice("user_1", "sub_1", "basic_monthly", start, end, "in_1", "subscription_initial");

        ArgumentCaptor<UserAiQuotaEntity> quotaCaptor = ArgumentCaptor.forClass(UserAiQuotaEntity.class);
        verify(userAiQuotaMapper, times(3)).updateById(quotaCaptor.capture());
        List<UserAiQuotaEntity> updated = quotaCaptor.getAllValues();
        assertEquals(3L, updated.get(0).getPlanBalance());
        assertEquals(3L, updated.get(1).getPlanBalance());
        assertEquals(2L, updated.get(2).getPlanBalance());
        assertEquals(DateTimeFormats.fromInstant(end), updated.get(0).getPlanPeriodEnd());

        ArgumentCaptor<QuotaGrantAnalyticsEvent> analyticsCaptor = ArgumentCaptor.forClass(QuotaGrantAnalyticsEvent.class);
        verify(quotaGrantAnalyticsPublisher, times(3)).publishAfterCommit(analyticsCaptor.capture());
        assertTrue(analyticsCaptor.getAllValues().stream()
                .allMatch(event -> "subscription_initial".equals(event.grantType())));
    }

    @Test
    void normalizeResetGrantType_warnsAndFallsBackForUnknownValue() {
        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);
        Logger logger = (Logger) LoggerFactory.getLogger(PlanQuotaServiceImpl.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            String normalized = ReflectionTestUtils.invokeMethod(
                    service, "normalizeResetGrantType", "subscription_typo");

            assertEquals("subscription_renewal", normalized);
            assertTrue(appender.list.stream().anyMatch(event ->
                    event.getFormattedMessage().contains("subscription_typo")
                            && event.getFormattedMessage().contains("subscription_renewal")));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void addFullPlanForUpgrade_addsRemainingBalancePlusNewFullPlan() {
        SubscriptionPlanEntity plan = plan("basic_monthly", 3L, 3L, 2L);
        UserAiQuotaEntity assignment = quota(11L, "task_create", 1L, 2L, 0L);
        UserAiQuotaEntity detection = quota(12L, "ai_detection", 1L, 1L, 0L);
        UserAiQuotaEntity humanizer = quota(13L, "humanizer", 1L, 0L, 0L);
        UserAiQuotaEntity noteInfographic = quota(14L, "note_infographic", 0L, 0L, 0L);
        UserAiQuotaEntity examPrepInfographic = quota(15L, "exam_prep_infographic", 0L, 0L, 0L);

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class)))
                .thenReturn(assignment, detection, humanizer, noteInfographic, examPrepInfographic);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);
        attachPublisher(service);

        service.addFullPlanForUpgrade(
                "user_1",
                "sub_1",
                "basic_monthly",
                Instant.parse("2026-06-15T00:00:00Z"),
                Instant.parse("2026-07-15T00:00:00Z"),
                "in_upgrade_1");

        ArgumentCaptor<UserAiQuotaEntity> quotaCaptor = ArgumentCaptor.forClass(UserAiQuotaEntity.class);
        verify(userAiQuotaMapper, times(5)).updateById(quotaCaptor.capture());
        List<UserAiQuotaEntity> updated = quotaCaptor.getAllValues();
        assertEquals(5L, updated.get(0).getPlanBalance());
        assertEquals(4L, updated.get(1).getPlanBalance());
        assertEquals(2L, updated.get(2).getPlanBalance());
        ArgumentCaptor<QuotaGrantAnalyticsEvent> analyticsCaptor = ArgumentCaptor.forClass(QuotaGrantAnalyticsEvent.class);
        verify(quotaGrantAnalyticsPublisher, times(5)).publishAfterCommit(analyticsCaptor.capture());
        assertTrue(analyticsCaptor.getAllValues().stream()
                .allMatch(event -> "subscription_upgrade".equals(event.grantType())));
    }

    @Test
    void grantUpgradeFromCheckout_addsRemainingBalancePlusNewFullPlan() {
        SubscriptionPlanEntity plan = plan("basic_monthly", 3L, 3L, 2L);
        UserAiQuotaEntity assignment = quota(11L, "task_create", 1L, 2L, 0L);
        UserAiQuotaEntity detection = quota(12L, "ai_detection", 1L, 1L, 0L);
        UserAiQuotaEntity humanizer = quota(13L, "humanizer", 1L, 0L, 0L);
        UserAiQuotaEntity noteInfographic = quota(14L, "note_infographic", 0L, 0L, 0L);
        UserAiQuotaEntity examPrepInfographic = quota(15L, "exam_prep_infographic", 0L, 0L, 0L);

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class)))
                .thenReturn(assignment, detection, humanizer, noteInfographic, examPrepInfographic);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);

        service.grantUpgradeFromCheckout(
                "user_1",
                "sub_1",
                "basic_monthly",
                Instant.parse("2026-06-15T00:00:00Z"),
                Instant.parse("2026-07-15T00:00:00Z"),
                "upgrade_ord_1");

        ArgumentCaptor<UserAiQuotaEntity> quotaCaptor = ArgumentCaptor.forClass(UserAiQuotaEntity.class);
        verify(userAiQuotaMapper, times(5)).updateById(quotaCaptor.capture());
        List<UserAiQuotaEntity> updated = quotaCaptor.getAllValues();
        assertEquals(5L, updated.get(0).getPlanBalance());
        assertEquals(4L, updated.get(1).getPlanBalance());
        assertEquals(2L, updated.get(2).getPlanBalance());
    }

    @Test
    void resetFromPaidInvoice_usesSimulationTimeForLedgerCreatedAt() {
        SubscriptionPlanEntity plan = plan("basic_monthly", 3L, 3L, 2L);
        UserAiQuotaEntity assignment = quota(11L, "task_create", 1L, 0L, 0L);
        UserAiQuotaEntity detection = quota(12L, "ai_detection", 1L, 1L, 0L);
        UserAiQuotaEntity humanizer = quota(13L, "humanizer", 1L, 5L, 0L);
        UserAiQuotaEntity noteInfographic = quota(14L, "note_infographic", 0L, 0L, 0L);
        UserAiQuotaEntity examPrepInfographic = quota(15L, "exam_prep_infographic", 0L, 0L, 0L);

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class)))
                .thenReturn(assignment, detection, humanizer, noteInfographic, examPrepInfographic);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper) {
            @Override
            LocalDateTime resolveRefreshTime(UserSubscriptionEntity ignored, LocalDateTime fallbackNow) {
                return LocalDateTime.parse("2026-08-25T12:00:00");
            }
        };

        service.resetFromPaidInvoice(
                "user_1",
                "sub_test_clock",
                "basic_monthly",
                Instant.parse("2026-06-15T00:00:00Z"),
                Instant.parse("2026-07-15T00:00:00Z"),
                "in_1");

        ArgumentCaptor<QuotaLedgerEntity> ledgerCaptor = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper, times(5)).insert(ledgerCaptor.capture());
        List<QuotaLedgerEntity> ledgers = ledgerCaptor.getAllValues();
        assertEquals(LocalDateTime.parse("2026-08-25T12:00:00"), ledgers.get(0).getCreatedAt());
        assertEquals(LocalDateTime.parse("2026-08-25T12:00:00"), ledgers.get(1).getCreatedAt());
        assertEquals(LocalDateTime.parse("2026-08-25T12:00:00"), ledgers.get(2).getCreatedAt());
    }

    @Test
    void clearPlanQuotaIncludesBothInfographicWindowsAndPreservesOtherBalances() {
        com.studyagent.infra.testutil.MybatisPlusTableInfoTestHelper.initTableInfo(UserAiQuotaEntity.class);
        var note = quota(21L, "note_infographic", 2L, 235L, 7L);
        var exam = quota(22L, "exam_prep_infographic", 2L, 235L, 7L);
        var rows = List.of(note, exam);
        rows.forEach(row -> {
            row.setPlanPeriodStart(LocalDateTime.of(2026, 12, 23, 0, 0));
            row.setPlanPeriodEnd(row.getPlanPeriodStart().plusMonths(1));
        });
        when(userAiQuotaMapper.selectList(any(Wrapper.class))).thenAnswer(call -> {
            com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<?> query = call.getArgument(0);
            query.getSqlSegment();
            var values = query.getParamNameValuePairs().values();
            return rows.stream().filter(row -> values.contains(row.getFeatureCode())).toList();
        });
        when(userAiQuotaMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
        var service = new PlanQuotaServiceImpl(subscriptionPlanMapper, aiFeatureDefsMapper,
                userAiQuotaMapper, quotaLedgerMapper, userSubscriptionMapper);
        service.clearPlanQuotaAt("user_1", "sub_1", "pro_yearly", "refund:ch_1:plan",
                java.time.Instant.parse("2026-12-24T00:00:00Z"));
        for (var row : rows) {
            assertEquals(0L, row.getPlanBalance());
            assertNull(row.getPlanPeriodStart());
            assertNull(row.getPlanPeriodEnd());
            assertEquals(2L, row.getFreeBalance());
            assertEquals(7L, row.getPaidBalance());
        }
        var ledger = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper, times(2)).insert(ledger.capture());
        assertEquals(List.of("note_infographic", "exam_prep_infographic"),
                ledger.getAllValues().stream().map(QuotaLedgerEntity::getFeatureCode).toList());
        assertTrue(ledger.getAllValues().stream().allMatch(entry -> entry.getAmount() == -235L
                && "plan_clear".equals(entry.getLedgerType())));
    }

    @Test
    void clearPlanQuota_isIdempotent_andClearsPlanWindow() {
        UserAiQuotaEntity assignment = quota(11L, "task_create", 1L, 2L, 0L);
        assignment.setPlanPeriodStart(LocalDateTime.parse("2026-06-15T00:00:00"));
        assignment.setPlanPeriodEnd(LocalDateTime.parse("2026-07-15T00:00:00"));
        UserAiQuotaEntity detection = quota(12L, "ai_detection", 1L, 1L, 0L);
        detection.setPlanPeriodStart(LocalDateTime.parse("2026-06-15T00:00:00"));
        detection.setPlanPeriodEnd(LocalDateTime.parse("2026-07-15T00:00:00"));
        UserSubscriptionEntity subscription = subscription(
                "user_1",
                "basic_monthly",
                "active",
                LocalDateTime.parse("2026-06-15T00:00:00"),
                LocalDateTime.parse("2026-07-15T00:00:00"));
        subscription.setStripeSubscriptionId("sub_1");

        AtomicInteger ledgerChecks = new AtomicInteger();
        when(quotaLedgerMapper.selectOne(any(Wrapper.class)))
                .thenAnswer(invocation -> ledgerChecks.incrementAndGet() <= 2 ? null : new QuotaLedgerEntity());
        when(userAiQuotaMapper.selectList(any(Wrapper.class))).thenReturn(List.of(assignment, detection));
        when(userAiQuotaMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);

        service.clearPlanQuota("user_1", "sub_1", "basic_monthly", "subscription:sub_1:deleted");
        service.clearPlanQuota("user_1", "sub_1", "basic_monthly", "subscription:sub_1:deleted");

        verify(userAiQuotaMapper, times(2)).update(isNull(), any(Wrapper.class));
        verify(userAiQuotaMapper, never()).updateById(any(UserAiQuotaEntity.class));
        assertEquals(0L, assignment.getPlanBalance());
        assertNull(assignment.getPlanPeriodStart());
        assertNull(assignment.getPlanPeriodEnd());
        assertEquals(0L, detection.getPlanBalance());

        ArgumentCaptor<QuotaLedgerEntity> ledgerCaptor = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper, times(2)).insert(ledgerCaptor.capture());
        assertTrue(ledgerCaptor.getAllValues().get(0).getBizContext().contains("\"plan_code\":\"basic_monthly\""));
    }

    @Test
    void clearPlanQuota_usesSimulationTimeForLedgerCreatedAt() {
        UserAiQuotaEntity assignment = quota(11L, "task_create", 1L, 2L, 0L);
        assignment.setPlanPeriodStart(LocalDateTime.parse("2026-06-15T00:00:00"));
        assignment.setPlanPeriodEnd(LocalDateTime.parse("2026-07-15T00:00:00"));
        UserAiQuotaEntity detection = quota(12L, "ai_detection", 1L, 1L, 0L);
        detection.setPlanPeriodStart(LocalDateTime.parse("2026-06-15T00:00:00"));
        detection.setPlanPeriodEnd(LocalDateTime.parse("2026-07-15T00:00:00"));

        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(userAiQuotaMapper.selectList(any(Wrapper.class))).thenReturn(List.of(assignment, detection));
        when(userAiQuotaMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper) {
            @Override
            LocalDateTime resolveRefreshTime(UserSubscriptionEntity ignored, LocalDateTime fallbackNow) {
                return LocalDateTime.parse("2026-08-25T12:00:00");
            }
        };

        service.clearPlanQuota("user_1", "sub_test_clock", null, "subscription:sub_test_clock:deleted");

        ArgumentCaptor<QuotaLedgerEntity> ledgerCaptor = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper, times(2)).insert(ledgerCaptor.capture());
        List<QuotaLedgerEntity> ledgers = ledgerCaptor.getAllValues();
        assertEquals(LocalDateTime.parse("2026-08-25T12:00:00"), ledgers.get(0).getCreatedAt());
        assertEquals(LocalDateTime.parse("2026-08-25T12:00:00"), ledgers.get(1).getCreatedAt());
    }

    @Test
    void clearPlanQuota_usesExplicitPlanCodeWhenDeletedSubscriptionCanNoLongerBeLoaded() {
        UserAiQuotaEntity assignment = quota(11L, "task_create", 1L, 2L, 0L);
        assignment.setPlanPeriodStart(LocalDateTime.parse("2026-06-15T00:00:00"));
        assignment.setPlanPeriodEnd(LocalDateTime.parse("2026-07-15T00:00:00"));
        UserAiQuotaEntity detection = quota(12L, "ai_detection", 1L, 1L, 0L);
        detection.setPlanPeriodStart(LocalDateTime.parse("2026-06-15T00:00:00"));
        detection.setPlanPeriodEnd(LocalDateTime.parse("2026-07-15T00:00:00"));

        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(userAiQuotaMapper.selectList(any(Wrapper.class))).thenReturn(List.of(assignment, detection));
        when(userAiQuotaMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(null);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);

        service.clearPlanQuota("user_1", "sub_deleted", "basic_monthly", "subscription:sub_deleted:deleted");

        ArgumentCaptor<QuotaLedgerEntity> ledgerCaptor = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper, times(2)).insert(ledgerCaptor.capture());
        assertTrue(ledgerCaptor.getAllValues().get(0).getBizContext().contains("\"plan_code\":\"basic_monthly\""));
    }

    @Test
    void refreshPlanQuotaIfNeeded_rollsAnnualPlanWindowForwardFromAnchor() {
        SubscriptionPlanEntity plan = plan("pro_yearly", 3L, 3L, 2L);
        plan.setBillingInterval("year");

        UserSubscriptionEntity subscription = subscription(
                "user_1",
                "pro_yearly",
                "active",
                LocalDateTime.parse("2026-01-15T00:00:00"),
                LocalDateTime.parse("2026-12-15T00:00:00"));

        UserAiQuotaEntity quota = quota(11L, "task_create", 1L, 0L, 0L);
        quota.setPlanPeriodStart(LocalDateTime.parse("2026-01-15T00:00:00"));
        quota.setPlanPeriodEnd(LocalDateTime.parse("2026-02-15T00:00:00"));

        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(subscription);
        when(userSubscriptionMapper.update(any(), any(Wrapper.class))).thenReturn(1);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota, quota);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);
        attachPublisher(service);

        service.refreshPlanQuotaIfNeeded("user_1", "task_create", LocalDateTime.parse("2026-03-20T12:00:00"));

        ArgumentCaptor<UserAiQuotaEntity> quotaCaptor = ArgumentCaptor.forClass(UserAiQuotaEntity.class);
        verify(userAiQuotaMapper).updateById(quotaCaptor.capture());
        UserAiQuotaEntity updated = quotaCaptor.getValue();
        assertEquals(3L, updated.getPlanBalance());
        assertEquals(LocalDateTime.parse("2026-03-15T00:00:00"), updated.getPlanPeriodStart());
        assertEquals(LocalDateTime.parse("2026-04-15T00:00:00"), updated.getPlanPeriodEnd());
        ArgumentCaptor<QuotaGrantAnalyticsEvent> analyticsCaptor = ArgumentCaptor.forClass(QuotaGrantAnalyticsEvent.class);
        verify(quotaGrantAnalyticsPublisher).publishAfterCommit(analyticsCaptor.capture());
        assertEquals("subscription_renewal", analyticsCaptor.getValue().grantType());
        assertEquals("task_create", analyticsCaptor.getValue().featureCode());
        assertEquals(3L, analyticsCaptor.getValue().quotaAmount());
    }

    @Test
    void quotaRefreshRechecksCurrentRecoveryAfterUserRowLockInsteadOfEarlierSnapshot() {
        var subscription = subscription("user_recovery", "pro_yearly", "active", LocalDateTime.parse("2026-01-01T00:00:00"), LocalDateTime.parse("2027-01-01T00:00:00"));
        subscription.setStripeSubscriptionId("sub_old");
        when(userSubscriptionMapper.selectByUser("user_recovery")).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_recovery")).thenReturn(subscription);
        var quota = quota(11L, "task_create", 0L, 0L, 0L);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        var resolver = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class);
        when(resolver.resolveForUpdate("user_recovery", "sub_old")).thenReturn(
                new com.studyagent.service.domain.billing.PaymentRecoveryAccess(true, false, null, null, null));
        var service = new PlanQuotaServiceImpl(subscriptionPlanMapper, aiFeatureDefsMapper, userAiQuotaMapper, quotaLedgerMapper, userSubscriptionMapper);
        ReflectionTestUtils.setField(service, "paymentRecoveryAccessService", resolver);
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> service.refreshPlanQuotaIfNeeded("user_recovery", "task_create", LocalDateTime.parse("2026-03-20T00:00:00")));
        verify(resolver).resolveForUpdate("user_recovery", "sub_old");
        verifyNoQuotaGrantOrPlanLookup();
    }

    private void verifyNoQuotaGrantOrPlanLookup() {
        org.mockito.Mockito.verifyNoInteractions(subscriptionPlanMapper, quotaLedgerMapper);
        verify(userAiQuotaMapper, never()).updateById(any(UserAiQuotaEntity.class));
    }

    @Test
    void recoveredAnnualPaymentRefreshesMonthlyQuotaDespitePastDueStripeStatus() {
        var subscription = subscription("user_paid", "pro_yearly", "past_due", LocalDateTime.parse("2025-01-01T00:00:00"), LocalDateTime.parse("2026-01-01T00:00:00"));
        subscription.setStripeSubscriptionId("sub_paid");
        when(userSubscriptionMapper.selectByUser("user_paid")).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_paid")).thenReturn(subscription);
        var resolver = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class);
        var summary = new com.studyagent.service.domain.billing.PaymentRecoverySummary("91", "PAID", false,
                "pro", "pro_yearly", 100L, 100L, 0L, "usd", null, null, null, List.of(), "PENDING", null, null);
        when(resolver.resolve("user_paid", "sub_paid")).thenReturn(new com.studyagent.service.domain.billing.PaymentRecoveryAccess(false, true,
                LocalDateTime.parse("2026-01-15T00:00:00").atZone(DateTimeFormats.APP_ZONE).toInstant(), LocalDateTime.parse("2027-01-15T00:00:00").atZone(DateTimeFormats.APP_ZONE).toInstant(), summary));
        when(resolver.resolveForUpdate("user_paid", "sub_paid")).thenAnswer(call -> resolver.resolve("user_paid", "sub_paid"));
        var annual = plan("pro_yearly", 3L, 3L, 2L); annual.setBillingInterval("year");
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(annual);
        var quota = quota(11L, "task_create", 0L, 0L, 0L);
        quota.setPlanPeriodStart(LocalDateTime.parse("2026-01-15T00:00:00")); quota.setPlanPeriodEnd(LocalDateTime.parse("2026-02-15T00:00:00"));
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userSubscriptionMapper.update(any(), any(Wrapper.class))).thenReturn(1);
        var service = new PlanQuotaServiceImpl(subscriptionPlanMapper, aiFeatureDefsMapper, userAiQuotaMapper, quotaLedgerMapper, userSubscriptionMapper);
        attachPublisher(service); ReflectionTestUtils.setField(service, "paymentRecoveryAccessService", resolver);
        service.refreshPlanQuotaIfNeeded("user_paid", "task_create", LocalDateTime.parse("2026-03-20T00:00:00"));
        assertEquals(3L, quota.getPlanBalance());
        assertEquals(LocalDateTime.parse("2026-03-15T00:00:00"), quota.getPlanPeriodStart());
        assertEquals(LocalDateTime.parse("2026-04-15T00:00:00"), quota.getPlanPeriodEnd());
        assertEquals("past_due", subscription.getStatus());
    }

    @Test
    void refreshPlanQuotaIfNeeded_doesNotRefreshPastDueSubscription() {
        UserSubscriptionEntity subscription = subscription(
                "user_1",
                "pro_yearly",
                "past_due",
                LocalDateTime.parse("2026-01-15T00:00:00"),
                LocalDateTime.parse("2026-12-15T00:00:00"));
        subscription.setGraceEndAt(LocalDateTime.parse("2026-03-23T12:00:00"));

        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(subscription);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);

        service.refreshPlanQuotaIfNeeded("user_1", "task_create", LocalDateTime.parse("2026-03-20T12:00:00"));

        verify(userSubscriptionMapper, never()).selectByUserForUpdate("user_1");
        verify(userAiQuotaMapper, never()).updateById(any(UserAiQuotaEntity.class));
        verify(quotaLedgerMapper, never()).insert(any(QuotaLedgerEntity.class));
    }

    @Test
    void refreshPlanQuotaIfNeeded_resetsTrialingYearlyUpgradeCarryoverAfterFirstMonth() {
        SubscriptionPlanEntity plan = plan("pro_yearly", 16L, 100_000L, 60_000L);
        plan.setBillingInterval("year");

        UserSubscriptionEntity subscription = subscription(
                "user_1",
                "pro_yearly",
                "trialing",
                LocalDateTime.parse("2026-06-24T14:29:25"),
                LocalDateTime.parse("2027-06-24T14:29:25"));

        UserAiQuotaEntity quota = quota(11L, "task_create", 0L, 19L, 0L);
        quota.setPlanPeriodStart(LocalDateTime.parse("2026-06-24T14:29:25"));
        quota.setPlanPeriodEnd(LocalDateTime.parse("2026-07-24T14:29:25"));

        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(subscription);
        when(userSubscriptionMapper.update(any(), any(Wrapper.class))).thenReturn(1);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota, quota);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);

        service.refreshPlanQuotaIfNeeded("user_1", "task_create", LocalDateTime.parse("2026-07-25T12:00:00"));

        ArgumentCaptor<UserAiQuotaEntity> quotaCaptor = ArgumentCaptor.forClass(UserAiQuotaEntity.class);
        verify(userAiQuotaMapper).updateById(quotaCaptor.capture());
        UserAiQuotaEntity updated = quotaCaptor.getValue();
        assertEquals(16L, updated.getPlanBalance());
        assertEquals(LocalDateTime.parse("2026-07-24T14:29:25"), updated.getPlanPeriodStart());
        assertEquals(LocalDateTime.parse("2026-08-24T14:29:25"), updated.getPlanPeriodEnd());
    }

    @Test
    void refreshPlanQuotaIfNeeded_advancesAnnualSubscriptionQuotaWindowForScheduler() {
        SubscriptionPlanEntity plan = plan("pro_yearly", 16L, 100_000L, 60_000L);
        plan.setBillingInterval("year");

        UserSubscriptionEntity subscription = subscription(
                "user_1",
                "pro_yearly",
                "trialing",
                LocalDateTime.parse("2026-06-24T14:29:25"),
                LocalDateTime.parse("2027-06-24T14:29:25"));

        UserAiQuotaEntity quota = quota(11L, "task_create", 0L, 19L, 0L);
        quota.setPlanPeriodStart(LocalDateTime.parse("2026-06-24T14:29:25"));
        quota.setPlanPeriodEnd(LocalDateTime.parse("2026-07-24T14:29:25"));

        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(subscription);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota, quota);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userSubscriptionMapper.update(any(), any(Wrapper.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);

        service.refreshPlanQuotaIfNeeded("user_1", "task_create", LocalDateTime.parse("2026-07-25T12:00:00"));

        verify(userSubscriptionMapper).update(any(), any(Wrapper.class));
        assertEquals(LocalDateTime.parse("2026-07-24T14:29:25"), subscription.getQuotaPeriodStart());
        assertEquals(LocalDateTime.parse("2026-08-24T14:29:25"), subscription.getQuotaPeriodEnd());
    }

    @Test
    void refreshPlanQuotaIfNeeded_usesSimulationTimeForTrialingYearlySubscriptions() {
        SubscriptionPlanEntity plan = plan("pro_yearly", 16L, 100_000L, 60_000L);
        plan.setBillingInterval("year");

        UserSubscriptionEntity subscription = subscription(
                "user_1",
                "pro_yearly",
                "trialing",
                LocalDateTime.parse("2026-06-24T14:29:25"),
                LocalDateTime.parse("2027-06-24T14:29:25"));
        subscription.setStripeSubscriptionId("sub_test_clock");

        UserAiQuotaEntity quota = quota(11L, "task_create", 0L, 19L, 0L);
        quota.setPlanPeriodStart(LocalDateTime.parse("2026-06-24T14:29:25"));
        quota.setPlanPeriodEnd(LocalDateTime.parse("2026-07-24T14:29:25"));

        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(subscription);
        when(userSubscriptionMapper.update(any(), any(Wrapper.class))).thenReturn(1);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota, quota);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper) {
            @Override
            LocalDateTime resolveRefreshTime(UserSubscriptionEntity ignored, LocalDateTime fallbackNow) {
                return LocalDateTime.parse("2026-08-25T12:00:00");
            }
        };

        service.refreshPlanQuotaIfNeeded("user_1", "task_create");

        ArgumentCaptor<UserAiQuotaEntity> quotaCaptor = ArgumentCaptor.forClass(UserAiQuotaEntity.class);
        verify(userAiQuotaMapper).updateById(quotaCaptor.capture());
        UserAiQuotaEntity updated = quotaCaptor.getValue();
        assertEquals(16L, updated.getPlanBalance());
        assertEquals(LocalDateTime.parse("2026-08-24T14:29:25"), updated.getPlanPeriodStart());
        assertEquals(LocalDateTime.parse("2026-09-24T14:29:25"), updated.getPlanPeriodEnd());
    }

    @Test
    void missingClockPausesQuotaRefreshWithoutClearingOrExpiringPaidBalances() {
        var member=new UserSubscriptionEntity();member.setClerkUserId("user_clock");member.setStripeSubscriptionId("sub_clock");member.setPaymentRecoveryId(91L);member.setStatus("active");member.setPlanCode("pro_yearly");when(userSubscriptionMapper.selectByUser("user_clock")).thenReturn(member);
        var roots=mock(com.studyagent.infra.mapper.SubscriptionPaymentRecoveryMapper.class);var root=new com.studyagent.infra.entity.SubscriptionPaymentRecoveryEntity();root.setId(91L);root.setClerkUserId("user_clock");root.setStripeSubscriptionId("sub_clock");root.setStatus("PAID");root.setGrantState("GRANTED");root.setDisplayTier("pro");root.setPlanCode("pro_yearly");root.setContractSnapshot("registered_test_clock_controlled_operation");when(roots.selectById(91L)).thenReturn(root);
        var access=new com.studyagent.infra.service.billing.PaymentRecoveryAccessServiceImpl(userSubscriptionMapper,roots,mock(com.studyagent.infra.mapper.SubscriptionRecoveryActionMapper.class),mock(com.studyagent.infra.mapper.SubscriptionRecoveryReplacementMapper.class));
        var service=new PlanQuotaServiceImpl(subscriptionPlanMapper,aiFeatureDefsMapper,userAiQuotaMapper,quotaLedgerMapper,userSubscriptionMapper);ReflectionTestUtils.setField(service,"paymentRecoveryAccessService",access);
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(()->service.refreshAllPlanQuotasIfNeeded("user_clock"));org.mockito.Mockito.verifyNoInteractions(userAiQuotaMapper,quotaLedgerMapper,subscriptionPlanMapper);assertEquals("PAID",root.getStatus());assertEquals("GRANTED",root.getGrantState());
    }

    @Test
    void registeredOperatorClockUsesOnlyLocalEvidenceEvenWithRestrictedTestKey() throws Exception {
        var service=spy(new PlanQuotaServiceImpl(subscriptionPlanMapper,aiFeatureDefsMapper,userAiQuotaMapper,quotaLedgerMapper,userSubscriptionMapper));
        var support=mock(com.studyagent.infra.service.billing.RecoveryTestClockSupport.class);
        var subscription=new UserSubscriptionEntity();subscription.setClerkUserId("user_owned");subscription.setStripeSubscriptionId("sub_owned");subscription.setStripeCustomerId("cus_owned");
        var observed=Instant.parse("2027-01-31T23:00:00Z");when(support.localTime("user_owned","sub_owned","cus_owned")).thenReturn(observed);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"recoveryTestClockSupport",support);
        assertEquals(DateTimeFormats.fromInstant(observed),service.resolveRefreshTime(subscription,LocalDateTime.parse("2026-11-18T12:00:00")));
        verify(service,never()).retrieveStripeSubscription(anyString());verify(service,never()).retrieveTestClockFrozenTime(anyString());
    }

    @Test
    void resolveRefreshTime_prefersStripeTestClockFrozenTimeInTestMode() throws Exception {
        String originalApiKey = Stripe.apiKey;
        Stripe.apiKey = "sk_test_123";
        try {
            UserSubscriptionEntity subscription = subscription(
                    "user_1",
                    "pro_yearly",
                    "trialing",
                    LocalDateTime.parse("2026-06-24T14:29:25"),
                    LocalDateTime.parse("2027-06-24T14:29:25"));
            subscription.setStripeSubscriptionId("sub_test_clock");

            Subscription stripeSubscription = new Subscription();
            stripeSubscription.setTestClock("clock_123");

            PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                    subscriptionPlanMapper,
                    aiFeatureDefsMapper,
                    userAiQuotaMapper,
                    quotaLedgerMapper,
                    userSubscriptionMapper) {
                @Override
                Subscription retrieveStripeSubscription(String subscriptionId) {
                    return stripeSubscription;
                }

                @Override
                Long retrieveTestClockFrozenTime(String testClockId) {
                    return Instant.parse("2026-08-25T12:00:00Z").getEpochSecond();
                }
            };

            LocalDateTime resolved = service.resolveRefreshTime(
                    subscription,
                    LocalDateTime.parse("2026-06-24T12:00:00"));

            assertEquals(DateTimeFormats.fromInstant(Instant.parse("2026-08-25T12:00:00Z")), resolved);
        } finally {
            Stripe.apiKey = originalApiKey;
        }
    }

    @Test
    void refreshPlanQuotaIfNeeded_skipsLockWhenPlanWindowStillValid() {
        UserSubscriptionEntity subscription = subscription(
                "user_1",
                "basic_monthly",
                "active",
                LocalDateTime.parse("2026-06-15T00:00:00"),
                LocalDateTime.parse("2026-07-15T00:00:00"));

        UserAiQuotaEntity quota = quota(11L, "task_create", 1L, 2L, 0L);
        quota.setPlanPeriodStart(LocalDateTime.parse("2026-06-15T00:00:00"));
        quota.setPlanPeriodEnd(LocalDateTime.parse("2026-07-15T00:00:00"));

        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(subscription);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);

        service.refreshPlanQuotaIfNeeded("user_1", "task_create", LocalDateTime.parse("2026-07-01T12:00:00"));

        verify(userSubscriptionMapper).selectByUser("user_1");
        verify(userSubscriptionMapper, never()).selectByUserForUpdate("user_1");
        verify(subscriptionPlanMapper, never()).selectOne(any(Wrapper.class));
        verify(userAiQuotaMapper, times(1)).selectOne(any(Wrapper.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"month", "year"})
    void expiredContractCannotRefreshOrCarryTheFinalBalance(String interval) {
        var end = LocalDateTime.parse("2026-07-15T00:00:00");
        var code = "year".equals(interval) ? "basic_yearly" : "basic_monthly";
        var plan = plan(code, 3L, 3L, 2L);
        plan.setBillingInterval(interval);
        var subscription = subscription("user_1", code, "active", end.minusMonths(1), end);
        subscription.setCurrentPeriodEnd(end);
        subscription.setCurrentPeriodTimeZone("UTC");
        subscription.setStripeSubscriptionId("sub_old");
        var quota = quota(11L, "task_create", 1L, 30L, 7L);
        quota.setPlanPeriodStart(end.minusMonths(1));
        quota.setPlanPeriodEnd(end.plusHours(8));
        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(subscription);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
        var service = new PlanQuotaServiceImpl(subscriptionPlanMapper, aiFeatureDefsMapper,
                userAiQuotaMapper, quotaLedgerMapper, userSubscriptionMapper);
        service.refreshPlanQuotaIfNeeded("user_1", "task_create", end.plusHours(7));
        assertEquals(30L, quota.getPlanBalance());
        service.refreshPlanQuotaIfNeeded("user_1", "task_create", end.plusHours(9));
        service.refreshPlanQuotaIfNeeded("user_1", "task_create", end.plusHours(10));
        assertEquals(0L, quota.getPlanBalance());
        assertEquals(7L, quota.getPaidBalance());
        var ledger = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper).insert(ledger.capture());
        assertEquals("plan_expired", ledger.getValue().getLedgerType());
        assertEquals(-30L, ledger.getValue().getAmount());
        verify(userAiQuotaMapper, never()).updateById(any(UserAiQuotaEntity.class));
    }

    @Test
    void refreshPlanQuotaIfNeeded_expiresMonthlyPlanWithoutRefill() {
        SubscriptionPlanEntity plan = plan("basic_monthly", 3L, 3L, 2L);
        plan.setBillingInterval("month");

        UserSubscriptionEntity subscription = subscription(
                "user_1",
                "basic_monthly",
                "active",
                LocalDateTime.parse("2026-06-15T00:00:00"),
                LocalDateTime.parse("2026-07-15T00:00:00"));

        UserAiQuotaEntity quota = quota(11L, "task_create", 1L, 2L, 0L);
        quota.setPlanPeriodStart(LocalDateTime.parse("2026-06-15T00:00:00"));
        quota.setPlanPeriodEnd(LocalDateTime.parse("2026-07-15T00:00:00"));

        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(subscription);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota, quota);
        when(userAiQuotaMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);

        service.refreshPlanQuotaIfNeeded("user_1", "task_create", LocalDateTime.parse("2026-07-20T12:00:00"));

        verify(userAiQuotaMapper).update(isNull(), any(Wrapper.class));
        verify(userAiQuotaMapper, never()).updateById(any(UserAiQuotaEntity.class));
        ArgumentCaptor<QuotaLedgerEntity> ledgerCaptor = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper).insert(ledgerCaptor.capture());
        QuotaLedgerEntity ledger = ledgerCaptor.getValue();
        assertEquals("plan_expired", ledger.getLedgerType());
        assertEquals(-2L, ledger.getAmount());
    }

    @Test
    void refreshAllPlanQuotasIfNeeded_reusesSingleSubscriptionAndPlanLookupForAllFeatures() {
        SubscriptionPlanEntity plan = plan("pro_yearly", 3L, 4L, 2L);
        plan.setBillingInterval("year");

        UserSubscriptionEntity subscription = subscription(
                "user_1",
                "pro_yearly",
                "active",
                LocalDateTime.parse("2026-01-15T00:00:00"),
                LocalDateTime.parse("2026-12-15T00:00:00"));

        UserAiQuotaEntity taskQuota = quota(11L, "task_create", 1L, 0L, 0L);
        taskQuota.setPlanPeriodStart(LocalDateTime.parse("2026-01-15T00:00:00"));
        taskQuota.setPlanPeriodEnd(LocalDateTime.parse("2026-02-15T00:00:00"));

        UserAiQuotaEntity detectionQuota = quota(12L, "ai_detection", 1L, 0L, 0L);
        detectionQuota.setPlanPeriodStart(LocalDateTime.parse("2026-01-15T00:00:00"));
        detectionQuota.setPlanPeriodEnd(LocalDateTime.parse("2026-02-15T00:00:00"));

        UserAiQuotaEntity humanizerQuota = quota(13L, "humanizer", 1L, 0L, 0L);
        humanizerQuota.setPlanPeriodStart(LocalDateTime.parse("2026-01-15T00:00:00"));
        humanizerQuota.setPlanPeriodEnd(LocalDateTime.parse("2026-02-15T00:00:00"));

        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(subscription);
        when(userSubscriptionMapper.update(any(), any(Wrapper.class))).thenReturn(1);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userAiQuotaMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(taskQuota, detectionQuota, humanizerQuota, quota(14L, "note_infographic", 1L, 0L, 0L), quota(15L, "exam_prep_infographic", 1L, 0L, 0L)))
                .thenReturn(List.of(taskQuota, detectionQuota, humanizerQuota, quota(14L, "note_infographic", 1L, 0L, 0L), quota(15L, "exam_prep_infographic", 1L, 0L, 0L)));
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);

        service.refreshAllPlanQuotasIfNeeded("user_1", LocalDateTime.parse("2026-03-20T12:00:00"));

        verify(userSubscriptionMapper, times(1)).selectByUser("user_1");
        verify(userSubscriptionMapper, times(1)).selectByUserForUpdate("user_1");
        verify(subscriptionPlanMapper, times(1)).selectOne(any(Wrapper.class));
        verify(userAiQuotaMapper, times(2)).selectList(any(Wrapper.class));
        verify(userAiQuotaMapper, times(5)).updateById(any(UserAiQuotaEntity.class));
        verify(quotaLedgerMapper, times(5)).insert(any(QuotaLedgerEntity.class));
    }

    @Test
    void refreshAllPlanQuotasIfNeeded_skipsLockWhenNoFeatureNeedsRefresh() {
        UserSubscriptionEntity subscription = subscription(
                "user_1",
                "pro_yearly",
                "active",
                LocalDateTime.parse("2026-01-15T00:00:00"),
                LocalDateTime.parse("2026-12-15T00:00:00"));

        UserAiQuotaEntity taskQuota = quota(11L, "task_create", 1L, 3L, 0L);
        taskQuota.setPlanPeriodStart(LocalDateTime.parse("2026-06-15T00:00:00"));
        taskQuota.setPlanPeriodEnd(LocalDateTime.parse("2026-07-15T00:00:00"));

        UserAiQuotaEntity detectionQuota = quota(12L, "ai_detection", 1L, 4L, 0L);
        detectionQuota.setPlanPeriodStart(LocalDateTime.parse("2026-06-15T00:00:00"));
        detectionQuota.setPlanPeriodEnd(LocalDateTime.parse("2026-07-15T00:00:00"));

        UserAiQuotaEntity humanizerQuota = quota(13L, "humanizer", 1L, 2L, 0L);
        humanizerQuota.setPlanPeriodStart(LocalDateTime.parse("2026-06-15T00:00:00"));
        humanizerQuota.setPlanPeriodEnd(LocalDateTime.parse("2026-07-15T00:00:00"));

        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(subscription);
        UserAiQuotaEntity noteQuota = quota(14L, "note_infographic", 1L, 5L, 0L);
        noteQuota.setPlanPeriodStart(LocalDateTime.parse("2026-06-15T00:00:00"));
        noteQuota.setPlanPeriodEnd(LocalDateTime.parse("2026-07-15T00:00:00"));
        UserAiQuotaEntity examPrepQuota = quota(15L, "exam_prep_infographic", 1L, 5L, 0L);
        examPrepQuota.setPlanPeriodStart(LocalDateTime.parse("2026-06-15T00:00:00"));
        examPrepQuota.setPlanPeriodEnd(LocalDateTime.parse("2026-07-15T00:00:00"));
        when(userAiQuotaMapper.selectList(any(Wrapper.class))).thenReturn(List.of(taskQuota, detectionQuota, humanizerQuota, noteQuota, examPrepQuota));

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);

        service.refreshAllPlanQuotasIfNeeded("user_1", LocalDateTime.parse("2026-07-01T12:00:00"));

        verify(userSubscriptionMapper).selectByUser("user_1");
        verify(userSubscriptionMapper, never()).selectByUserForUpdate("user_1");
        verify(subscriptionPlanMapper, never()).selectOne(any(Wrapper.class));
        verify(userAiQuotaMapper, times(1)).selectList(any(Wrapper.class));
    }

    @Test
    void refreshAllPlanQuotasIfNeeded_createsMissingQuotaRowsForActivePlan() {
        SubscriptionPlanEntity plan = plan("basic_monthly", 3L, 3L, 2L);
        plan.setBillingInterval("month");

        UserSubscriptionEntity subscription = subscription(
                "user_1",
                "basic_monthly",
                "active",
                LocalDateTime.parse("2026-06-27T04:06:06"),
                LocalDateTime.parse("2026-07-27T04:06:06"));
        subscription.setStripeSubscriptionId("sub_1");

        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(subscription);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userAiQuotaMapper.selectList(any(Wrapper.class))).thenReturn(List.of(), List.of());
        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class)))
                .thenReturn(featureDef("task_create", 1L), featureDef("ai_detection", 3000L), featureDef("humanizer", 1000L), featureDef("note_infographic", 0L), featureDef("exam_prep_infographic", 0L));
        AtomicInteger quotaIds = new AtomicInteger(100);
        when(userAiQuotaMapper.insert(any(UserAiQuotaEntity.class))).thenAnswer(invocation -> {
            UserAiQuotaEntity quota = invocation.getArgument(0);
            quota.setId((long) quotaIds.incrementAndGet());
            quota.setVersion(0);
            return 1;
        });
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenAnswer(invocation -> {
            UserAiQuotaEntity quota = invocation.getArgument(0);
            quota.setVersion(quota.getVersion() == null ? 1 : quota.getVersion() + 1);
            return 1;
        });
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        PlanQuotaServiceImpl service = new PlanQuotaServiceImpl(
                subscriptionPlanMapper,
                aiFeatureDefsMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userSubscriptionMapper);

        service.refreshAllPlanQuotasIfNeeded("user_1", LocalDateTime.parse("2026-06-27T12:00:00"));

        verify(userSubscriptionMapper).selectByUser("user_1");
        verify(userSubscriptionMapper).selectByUserForUpdate("user_1");
        verify(subscriptionPlanMapper).selectOne(any(Wrapper.class));
        verify(userAiQuotaMapper, times(5)).insert(any(UserAiQuotaEntity.class));
        verify(userAiQuotaMapper, times(5)).updateById(any(UserAiQuotaEntity.class));
        verify(quotaLedgerMapper, times(5)).insert(any(QuotaLedgerEntity.class));
    }

    private SubscriptionPlanEntity plan(String code, long assignment, long detection, long humanizer) {
        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode(code);
        plan.setAssignmentQuota(assignment);
        plan.setDetectionQuota(detection);
        plan.setHumanizerQuota(humanizer);
        plan.setNoteInfographicQuota(5L);
        plan.setExamPrepInfographicQuota(5L);
        plan.setIsActive(true);
        return plan;
    }

    private void attachPublisher(PlanQuotaServiceImpl service) {
        ReflectionTestUtils.setField(service, "quotaGrantAnalyticsPublisher", quotaGrantAnalyticsPublisher);
    }

    private UserAiQuotaEntity quota(Long id, String featureCode, long free, long plan, long paid) {
        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(id);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode(featureCode);
        quota.setFreeBalance(free);
        quota.setPlanBalance(plan);
        quota.setPaidBalance(paid);
        quota.setVersion(0);
        return quota;
    }

    private UserSubscriptionEntity subscription(
            String clerkUserId,
            String planCode,
            String status,
            LocalDateTime quotaPeriodStart,
            LocalDateTime quotaPeriodEnd) {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setClerkUserId(clerkUserId);
        subscription.setPlanCode(planCode);
        subscription.setStatus(status);
        subscription.setQuotaPeriodStart(quotaPeriodStart);
        subscription.setQuotaPeriodEnd(quotaPeriodEnd);
        return subscription;
    }

    @SuppressWarnings("unused")
    private AiFeatureDefsEntity featureDef(String featureCode, long freeAmount) {
        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode(featureCode);
        featureDef.setFreeQuotaAmount(freeAmount);
        featureDef.setFreeQuotaPeriod("monthly");
        featureDef.setIsActive(true);
        return featureDef;
    }

    @Test void annualWindowUsesContractTimeThroughFinalMonth() {
        var start=LocalDateTime.parse("2026-01-15T00:00:00");
        var end=start.plusYears(1);
        var plan=plan("basic_yearly",3L,3L,2L);
        plan.setBillingInterval("year"); plan.setPriceCents(61900);
        var plus=plan("plus_yearly",6L,6L,4L);
        plus.setBillingInterval("year"); plus.setPriceCents(119900);
        var sub=subscription("user_1","basic_yearly","active",start,start.plusMonths(1));
        sub.setCurrentPeriodStart(start);sub.setCurrentPeriodEnd(end);
        sub.setCurrentPeriodTimeZone("UTC");sub.setQuotaPeriodTimeZone("UTC");
        sub.setStripeSubscriptionId("sub_yearly");
        var row=quota(11L,"task_create",0L,0L,0L);
        row.setPlanPeriodStart(start.plusHours(8));row.setPlanPeriodEnd(start.plusMonths(1).plusHours(8));
        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(sub);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(sub);
        when(userSubscriptionMapper.update(any(),any(Wrapper.class))).thenReturn(1);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(row);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userAiQuotaMapper.update(isNull(),any(Wrapper.class))).thenReturn(1);
        var keys=new java.util.HashSet<String>();
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenAnswer(i->{
            var key=((QuotaLedgerEntity)i.getArgument(0)).getIdempotencyKey();
            assertEquals(true,keys.add(key));return 1;
        });
        var service=new PlanQuotaServiceImpl(subscriptionPlanMapper,aiFeatureDefsMapper,userAiQuotaMapper,quotaLedgerMapper,userSubscriptionMapper);
        service.refreshPlanQuotaIfNeeded("user_1","task_create",start.plusMonths(1).plusHours(9));
        var mar=start.plusMonths(2);
        assertEquals(start.plusMonths(1),sub.getQuotaPeriodStart());
        assertEquals(mar.plusHours(8),row.getPlanPeriodEnd());
        row.setPlanBalance(0L);
        var nowUtc=mar.minusHours(7);
        var quoteType=com.studyagent.infra.service.billing.UpgradeChargeCalculator.class;
        java.util.function.Supplier<com.studyagent.infra.service.billing.UpgradeChargeQuote> calc=()->ReflectionTestUtils.invokeMethod(
               quoteType,"quoteFromUtc",plan,plus,sub.getQuotaPeriodStart(),end,nowUtc,61900,"in_1",0,java.time.ZoneId.of(sub.getQuotaPeriodTimeZone()));
        assertEquals(68317,calc.get().getAmountCents());
        service.refreshPlanQuotaIfNeeded("user_1","task_create",mar.plusHours(1));
        assertEquals(start.plusMonths(1),sub.getQuotaPeriodStart());
        assertEquals(0L,row.getPlanBalance());
        assertEquals("UTC",sub.getQuotaPeriodTimeZone());
        assertEquals(68317,calc.get().getAmountCents());
        sub.setCancelAtPeriodEnd(true);
        for(int n=2;n<12;n++){
            row.setPlanBalance(0L);
            service.refreshPlanQuotaIfNeeded("user_1","task_create",start.plusMonths(n).plusHours(9));
        }
        assertEquals(11,keys.size());
        assertEquals(end.plusHours(8),row.getPlanPeriodEnd());
        row.setPlanBalance(0L);
        service.refreshPlanQuotaIfNeeded("user_1","task_create",end.plusHours(1));
        assertEquals(end.minusMonths(1),sub.getQuotaPeriodStart());assertEquals(end.plusHours(8),row.getPlanPeriodEnd());
        assertEquals(0L,row.getPlanBalance());
        service.refreshPlanQuotaIfNeeded("user_1","task_create",end.plusHours(9));
        assertEquals(0L,row.getPlanBalance());
        assertEquals(end.minusMonths(1),sub.getQuotaPeriodStart());
    }

    @Test void paidRecoveryHonorsFirstAllowanceEndAcrossUtcMonthBoundary() {
        var start = LocalDateTime.parse("2027-03-01T01:00");
        var firstEnd = LocalDateTime.parse("2027-03-29T01:00");
        var sub = subscription("user_1", "basic_yearly", "active", start, firstEnd);
        sub.setCurrentPeriodStart(start);
        sub.setCurrentPeriodEnd(start.plusYears(1));
        sub.setQuotaPeriodTimeZone("Asia/Shanghai");
        sub.setCurrentPeriodTimeZone("Asia/Shanghai");
        sub.setStripeSubscriptionId("sub_replaced");
        var plan = plan("basic_yearly", 3L, 3L, 2L);
        plan.setBillingInterval("year");
        var row = quota(11L, "task_create", 0L, 0L, 0L);
        row.setPlanPeriodStart(start); row.setPlanPeriodEnd(firstEnd);
        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(sub);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(sub);
        when(userSubscriptionMapper.update(any(),any(Wrapper.class))).thenReturn(1);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(row);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        var service = new PlanQuotaServiceImpl(subscriptionPlanMapper, aiFeatureDefsMapper,
                userAiQuotaMapper, quotaLedgerMapper, userSubscriptionMapper);
        service.refreshPlanQuotaIfNeeded("user_1", "task_create", firstEnd);
        assertEquals(firstEnd, row.getPlanPeriodStart());
        row.setPlanBalance(1L);
        service.refreshPlanQuotaIfNeeded("user_1", "task_create", start.plusMonths(1).plusHours(1));
        assertEquals(1L, row.getPlanBalance());
    }
}
