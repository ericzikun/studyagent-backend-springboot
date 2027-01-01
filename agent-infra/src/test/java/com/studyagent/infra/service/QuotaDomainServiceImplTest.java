package com.studyagent.infra.service;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.studyagent.common.datetime.DateTimeFormats;
import com.studyagent.infra.entity.AiFeatureDefsEntity;
import com.studyagent.infra.entity.QuotaLedgerAllocationEntity;
import com.studyagent.infra.entity.QuotaLedgerEntity;
import com.studyagent.infra.entity.UserAddonGrantEntity;
import com.studyagent.infra.entity.UserAiQuotaEntity;
import com.studyagent.infra.entity.UserSubscriptionEntity;
import com.studyagent.infra.mapper.AiFeatureDefsMapper;
import com.studyagent.infra.mapper.AiFeaturePackageMapper;
import com.studyagent.infra.mapper.QuotaLedgerAllocationMapper;
import com.studyagent.infra.mapper.QuotaLedgerMapper;
import com.studyagent.infra.mapper.UserAddonGrantMapper;
import com.studyagent.infra.mapper.UserAiQuotaMapper;
import com.studyagent.infra.mapper.UserSubscriptionMapper;
import com.studyagent.service.domain.quota.AddonGrantService;
import com.studyagent.service.domain.quota.ConsumeResult;
import com.studyagent.service.domain.quota.PlanQuotaService;
import com.studyagent.service.domain.quota.QuotaBalance;
import com.studyagent.service.domain.quota.QuotaLedgerPageResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class QuotaDomainServiceImplTest {
    @Mock
    private AiFeatureDefsMapper aiFeatureDefsMapper;
    @Mock
    private AiFeaturePackageMapper aiFeaturePackageMapper;
    @Mock
    private UserAiQuotaMapper userAiQuotaMapper;
    @Mock
    private QuotaLedgerMapper quotaLedgerMapper;
    @Mock
    private UserAddonGrantMapper userAddonGrantMapper;
    @Mock
    private QuotaLedgerAllocationMapper quotaLedgerAllocationMapper;
    @Mock
    private PlanQuotaService planQuotaService;
    @Mock
    private AddonGrantService addonGrantService;
    @Mock
    private UserSubscriptionMapper userSubscriptionMapper;

    @Test
    void taskSufficiencyPreflightReturnsTypedRecoveryBlockBeforeLegacyQuotaError() {
        var subscription = new UserSubscriptionEntity(); subscription.setStripeSubscriptionId("sub_locked");
        when(userSubscriptionMapper.selectByUser("locked_user")).thenReturn(subscription);
        var resolver = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class);
        when(resolver.resolve("locked_user", "sub_locked")).thenReturn(new com.studyagent.service.domain.billing.PaymentRecoveryAccess(true, false, null, null, null));
        var service = service(); org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryAccessService", resolver);
        var error = assertThrows(com.studyagent.common.exception.BusinessException.class,
                () -> service.canConsume("locked_user", "task_create", 1));
        assertEquals(1033, error.getCode());
        verifyNoInteractions(planQuotaService, userAiQuotaMapper, aiFeatureDefsMapper);
    }

    @Test
    void recoveryLockedBalanceHidesAllSpendablePoolsIncludingLegacyFreeCredits() {
        var subscription = new UserSubscriptionEntity(); subscription.setStripeSubscriptionId("sub_locked"); subscription.setStatus("past_due");
        when(userSubscriptionMapper.selectByUser("locked_user")).thenReturn(subscription);
        var resolver = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class);
        when(resolver.resolve("locked_user", "sub_locked")).thenReturn(new com.studyagent.service.domain.billing.PaymentRecoveryAccess(true, false, null, null, null));
        var feature = assignmentFeature(); feature.setFreeQuotaAmount(5L);
        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(feature);
        var quota = new UserAiQuotaEntity(); quota.setClerkUserId("locked_user"); quota.setFeatureCode("task_create");
        quota.setFreeBalance(5L); quota.setPlanBalance(10L); quota.setPaidBalance(0L);
        quota.setFreePeriodStart(LocalDateTime.now().minusDays(1)); quota.setFreePeriodEnd(LocalDateTime.now().plusDays(29));
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        var service = service(); org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryAccessService", resolver);
        var balance = service.getUserQuota("locked_user", "task_create");
        assertEquals(0L, balance.freeBalance()); assertEquals(0L, balance.paidBalance()); assertEquals(0L, balance.totalAvailable());
        assertEquals(5L, quota.getFreeBalance()); assertEquals(10L, quota.getPlanBalance());
    }

    @Test
    void newConsumptionRechecksRecoveryUnderUserLockBeforeQuotaLocks() {
        var subscription = new UserSubscriptionEntity();
        subscription.setStripeSubscriptionId("sub_locked");
        when(userSubscriptionMapper.selectByUserForUpdate("locked_user")).thenReturn(subscription);
        var resolver = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class);
        when(resolver.resolveForUpdate("locked_user", "sub_locked")).thenReturn(
                new com.studyagent.service.domain.billing.PaymentRecoveryAccess(true, false, null, null, null));
        var service = service();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryAccessService", resolver);
        var failure = assertThrows(com.studyagent.common.exception.BusinessException.class, () ->
                service.consume("locked_user", "task_create", 1, "task", "1", Map.of(), "new-key"));
        assertEquals(1033, failure.getCode());
        var order = org.mockito.Mockito.inOrder(userSubscriptionMapper, resolver);
        order.verify(userSubscriptionMapper).selectByUserForUpdate("locked_user");
        order.verify(resolver).resolveForUpdate("locked_user", "sub_locked");
        verify(resolver, never()).resolve(any(), any());
        verifyNoInteractions(userAiQuotaMapper, planQuotaService, addonGrantService);
    }

    @Test
    void idempotentConsumptionStillReturnsExistingResultDuringRecoveryLock() {
        var ledger = new QuotaLedgerEntity(); ledger.setId(91L);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(ledger);
        var service = service();
        com.studyagent.service.domain.billing.PaymentRecoveryAccessService recoveryAccess =
                (user, subscriptionId) -> new com.studyagent.service.domain.billing.PaymentRecoveryAccess(
                        true, false, null, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryAccessService", recoveryAccess);
        assertEquals(91L, service.consume("locked_user", "task_create", 1, "task", "1", Map.of(), "existing-key").ledgerId());
        verifyNoInteractions(userSubscriptionMapper, userAiQuotaMapper, planQuotaService, addonGrantService);
    }

    @Test
    void refundDuringRecoveryLockRestoresOriginalPoolsExactlyOnce() {
        assertRefundDuringRecoveryLockRestoresOriginalPoolsExactlyOnce(false);
    }

    @Test
    void refundByTaskIdDuringRecoveryLockRestoresOriginalPoolsExactlyOnce() {
        assertRefundDuringRecoveryLockRestoresOriginalPoolsExactlyOnce(true);
    }

    private void assertRefundDuringRecoveryLockRestoresOriginalPoolsExactlyOnce(boolean byTaskId) {
        var service = service();
        com.studyagent.service.domain.billing.PaymentRecoveryAccessService recoveryAccess =
                (user, subscriptionId) -> new com.studyagent.service.domain.billing.PaymentRecoveryAccess(
                        true, false, null, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryAccessService", recoveryAccess);

        // The same service must reject new work while allowing the old accepted debit to unwind.
        var blocked = assertThrows(com.studyagent.common.exception.BusinessException.class, () ->
                service.consume("locked_user", "task_create", 1, "task", "701", Map.of()));
        assertEquals(1033, blocked.getCode());
        verifyNoInteractions(userAiQuotaMapper, userAddonGrantMapper);

        var consumed = new QuotaLedgerEntity();
        consumed.setId(501L);
        consumed.setClerkUserId("locked_user");
        consumed.setFeatureCode("task_create");
        consumed.setLedgerType("consume");
        consumed.setAmount(-6L);
        consumed.setSourceType("task");
        consumed.setSourceId("700");

        var quota = new UserAiQuotaEntity();
        quota.setId(11L);
        quota.setClerkUserId("locked_user");
        quota.setFeatureCode("task_create");
        quota.setFreeBalance(4L);
        quota.setPlanBalance(5L);
        quota.setPaidBalance(0L);
        quota.setVersion(1);
        var grant = new UserAddonGrantEntity();
        grant.setId(99L);
        grant.setGrantType("addon");
        grant.setStatus("active");
        grant.setRemainingAmount(7L);
        grant.setExpiresAt(LocalDateTime.now().plusDays(7));

        var free = new QuotaLedgerAllocationEntity();
        free.setPoolType("free");
        free.setAmount(1L);
        var plan = new QuotaLedgerAllocationEntity();
        plan.setPoolType("plan");
        plan.setAmount(2L);
        var addon = new QuotaLedgerAllocationEntity();
        addon.setPoolType("addon");
        addon.setGrantId(99L);
        addon.setAmount(3L);
        addon.setSourcePeriodEnd(grant.getExpiresAt());

        var persistedRefund = new java.util.concurrent.atomic.AtomicReference<QuotaLedgerEntity>();
        var lookups = new AtomicInteger();
        when(quotaLedgerMapper.selectById(501L)).thenReturn(consumed);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenAnswer(invocation -> {
            int lookup = lookups.getAndIncrement();
            // refundByTaskId first resolves the accepted task debit, then refund checks its exact key.
            return byTaskId && lookup % 2 == 0 ? consumed : persistedRefund.get();
        });
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenAnswer(invocation -> {
            QuotaLedgerEntity refund = invocation.getArgument(0);
            refund.setId(601L);
            persistedRefund.set(refund);
            return 1;
        });
        when(quotaLedgerAllocationMapper.selectList(any(Wrapper.class))).thenReturn(List.of(free, plan, addon));
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectById(99L)).thenReturn(grant);
        when(userAddonGrantMapper.updateById(any(UserAddonGrantEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of(grant));

        for (int attempt = 0; attempt < 2; attempt++) {
            if (byTaskId) {
                service.refundByTaskId(700L, "task_failed");
            } else {
                service.refund(501L, "task_failed");
            }
            assertEquals(5L, quota.getFreeBalance());
            assertEquals(7L, quota.getPlanBalance());
            assertEquals(0L, quota.getPaidBalance());
            assertEquals(10L, grant.getRemainingAmount());
        }

        verify(userAiQuotaMapper).updateById(quota);
        verify(userAddonGrantMapper).updateById(grant);
        QuotaLedgerEntity refund = captureOnlyLedger();
        assertEquals("refund:501", refund.getIdempotencyKey());
        assertEquals("refund", refund.getLedgerType());
        assertEquals(6L, refund.getAmount());
        assertEquals("task", refund.getSourceType());
        assertEquals("700", refund.getSourceId());
        assertEquals(10L, refund.getAddonBalanceAfter());
        List<QuotaLedgerAllocationEntity> restored = captureAllocations(3);
        assertEquals(List.of("free", "plan", "addon"), restored.stream().map(QuotaLedgerAllocationEntity::getPoolType).toList());
        assertEquals(List.of(1L, 2L, 3L), restored.stream().map(QuotaLedgerAllocationEntity::getAmount).toList());
        assertEquals(99L, restored.get(2).getGrantId());
        assertTrue(restored.stream().allMatch(allocation -> Long.valueOf(601L).equals(allocation.getQuotaLedgerId())));
        verify(userAddonGrantMapper, never()).insert(any(UserAddonGrantEntity.class));
        verifyNoInteractions(planQuotaService, addonGrantService);
    }

    @Test
    void getLedgerPage_filtersAddonLifecycleRowsFromUsageHistory() {
        AiFeatureDefsEntity featureDef = assignmentFeature();

        QuotaLedgerEntity visible = new QuotaLedgerEntity();
        visible.setId(1L);
        visible.setClerkUserId("user_1");
        visible.setFeatureCode("task_create");
        visible.setLedgerType("consume");
        visible.setAmount(-1L);
        visible.setSourceType("verla_session");
        visible.setSourceId("session_1");
        visible.setCreatedAt(LocalDateTime.parse("2026-06-26T10:00:00"));

        QuotaLedgerEntity hidden = new QuotaLedgerEntity();
        hidden.setId(2L);
        hidden.setClerkUserId("user_1");
        hidden.setFeatureCode("addon");
        hidden.setLedgerType("addon_resume");
        hidden.setAmount(0L);
        hidden.setSourceType("subscription");
        hidden.setSourceId("sub_1");
        hidden.setCreatedAt(LocalDateTime.parse("2026-06-26T09:00:00"));

        Page<QuotaLedgerEntity> page = new Page<>(1, 20, 2);
        page.setRecords(List.of(visible, hidden));

        when(quotaLedgerMapper.selectPage(any(Page.class), any(Wrapper.class))).thenReturn(page);
        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(quotaLedgerAllocationMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        QuotaDomainServiceImpl service = service();

        QuotaLedgerPageResult result = service.getLedgerPage("user_1", null, 1, 20);

        assertEquals(1, result.items().size());
        assertEquals("consume", result.items().get(0).ledgerType());
    }

    @Test
    void getLedgerPage_filtersInternalGrantRowsFromUsageHistory() {
        AiFeatureDefsEntity featureDef = assignmentFeature();

        QuotaLedgerEntity visible = new QuotaLedgerEntity();
        visible.setId(11L);
        visible.setClerkUserId("user_1");
        visible.setFeatureCode("task_create");
        visible.setLedgerType("recharge");
        visible.setAmount(3L);
        visible.setSourceType("checkout");
        visible.setSourceId("cs_1");
        visible.setCreatedAt(LocalDateTime.parse("2026-06-26T10:00:00"));

        QuotaLedgerEntity hiddenCompensation = new QuotaLedgerEntity();
        hiddenCompensation.setId(12L);
        hiddenCompensation.setClerkUserId("user_1");
        hiddenCompensation.setFeatureCode("task_create");
        hiddenCompensation.setLedgerType("compensation_grant");
        hiddenCompensation.setAmount(1L);
        hiddenCompensation.setSourceType("system");
        hiddenCompensation.setSourceId("task_create");
        hiddenCompensation.setCreatedAt(LocalDateTime.parse("2026-06-26T09:30:00"));

        QuotaLedgerEntity hiddenMigration = new QuotaLedgerEntity();
        hiddenMigration.setId(13L);
        hiddenMigration.setClerkUserId("user_1");
        hiddenMigration.setFeatureCode("task_create");
        hiddenMigration.setLedgerType("legacy_migration_grant");
        hiddenMigration.setAmount(10000L);
        hiddenMigration.setSourceType("system");
        hiddenMigration.setSourceId("task_create");
        hiddenMigration.setCreatedAt(LocalDateTime.parse("2026-06-26T09:00:00"));

        QuotaLedgerEntity hiddenMigrationRefund = new QuotaLedgerEntity();
        hiddenMigrationRefund.setId(14L);
        hiddenMigrationRefund.setClerkUserId("user_1");
        hiddenMigrationRefund.setFeatureCode("task_create");
        hiddenMigrationRefund.setLedgerType("legacy_migration_refund_grant");
        hiddenMigrationRefund.setAmount(10000L);
        hiddenMigrationRefund.setSourceType("system");
        hiddenMigrationRefund.setSourceId("task_create");
        hiddenMigrationRefund.setCreatedAt(LocalDateTime.parse("2026-06-26T08:30:00"));

        Page<QuotaLedgerEntity> page = new Page<>(1, 20, 4);
        page.setRecords(List.of(
                visible,
                hiddenCompensation,
                hiddenMigration,
                hiddenMigrationRefund));

        when(quotaLedgerMapper.selectPage(any(Page.class), any(Wrapper.class))).thenReturn(page);
        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(quotaLedgerAllocationMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        QuotaDomainServiceImpl service = service();

        QuotaLedgerPageResult result = service.getLedgerPage("user_1", null, 1, 20);

        assertEquals(1, result.items().size());
        assertEquals("recharge", result.items().get(0).ledgerType());
    }

    @Test
    void getLedgerPage_mapsStructuredDisplayFieldsForVisibleRows() {
        AiFeatureDefsEntity featureDef = detectionFeature();

        QuotaLedgerEntity visible = new QuotaLedgerEntity();
        visible.setId(21L);
        visible.setClerkUserId("user_1");
        visible.setFeatureCode("ai_detection");
        visible.setLedgerType("plan_refresh");
        visible.setAmount(10_000L);
        visible.setSourceType("subscription");
        visible.setSourceId("sub_1");
        visible.setBizContext("{\"plan_code\":\"basic_monthly\"}");
        visible.setCreatedAt(LocalDateTime.parse("2026-07-01T10:00:00"));

        Page<QuotaLedgerEntity> page = new Page<>(1, 20, 1);
        page.setRecords(List.of(visible));

        when(quotaLedgerMapper.selectPage(any(Page.class), any(Wrapper.class))).thenReturn(page);
        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(quotaLedgerAllocationMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        QuotaDomainServiceImpl service = service();

        QuotaLedgerPageResult result = service.getLedgerPage("user_1", null, 1, 20);

        assertEquals(1, result.items().size());
        assertEquals("plan_refresh", result.items().get(0).displayType().code());
        assertEquals("basic", result.items().get(0).planTier().code());
    }

    @Test
    void getLedgerPage_includesPlanLifecycleRowsWithStructuredDisplayTypes() {
        AiFeatureDefsEntity featureDef = assignmentFeature();

        QuotaLedgerEntity visible = new QuotaLedgerEntity();
        visible.setId(31L);
        visible.setClerkUserId("user_1");
        visible.setFeatureCode("task_create");
        visible.setLedgerType("plan_reset");
        visible.setAmount(3L);
        visible.setSourceType("invoice");
        visible.setSourceId("in_1");
        visible.setBizContext("{\"plan_code\":\"plus_monthly\"}");
        visible.setCreatedAt(LocalDateTime.parse("2026-07-02T10:00:00"));

        QuotaLedgerEntity hiddenClear = new QuotaLedgerEntity();
        hiddenClear.setId(32L);
        hiddenClear.setClerkUserId("user_1");
        hiddenClear.setFeatureCode("task_create");
        hiddenClear.setLedgerType("plan_clear");
        hiddenClear.setAmount(-3L);
        hiddenClear.setSourceType("subscription");
        hiddenClear.setSourceId("sub_1");
        hiddenClear.setBizContext("{\"plan_code\":\"basic_monthly\"}");
        hiddenClear.setCreatedAt(LocalDateTime.parse("2026-07-02T09:00:00"));

        QuotaLedgerEntity hiddenExpired = new QuotaLedgerEntity();
        hiddenExpired.setId(33L);
        hiddenExpired.setClerkUserId("user_1");
        hiddenExpired.setFeatureCode("task_create");
        hiddenExpired.setLedgerType("plan_expired");
        hiddenExpired.setAmount(-3L);
        hiddenExpired.setSourceType("subscription");
        hiddenExpired.setSourceId("sub_1");
        hiddenExpired.setBizContext("{\"plan_code\":\"plus_monthly\"}");
        hiddenExpired.setCreatedAt(LocalDateTime.parse("2026-07-02T08:00:00"));

        QuotaLedgerEntity addonExpired = new QuotaLedgerEntity();
        addonExpired.setId(34L);
        addonExpired.setClerkUserId("user_1");
        addonExpired.setFeatureCode("task_create");
        addonExpired.setLedgerType("addon_expired");
        addonExpired.setAmount(-2L);
        addonExpired.setSourceType("system");
        addonExpired.setSourceId("401");
        addonExpired.setCreatedAt(LocalDateTime.parse("2026-07-02T07:00:00"));

        Page<QuotaLedgerEntity> page = new Page<>(1, 20, 4);
        page.setRecords(List.of(visible, hiddenClear, hiddenExpired, addonExpired));

        when(quotaLedgerMapper.selectPage(any(Page.class), any(Wrapper.class))).thenReturn(page);
        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(quotaLedgerAllocationMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        QuotaDomainServiceImpl service = service();

        QuotaLedgerPageResult result = service.getLedgerPage("user_1", null, 1, 20);

        assertEquals(4, result.items().size());
        assertEquals("plan_reset", result.items().get(0).ledgerType());
        assertEquals("plan_grant", result.items().get(0).displayType().code());
        assertEquals("plus", result.items().get(0).planTier().code());
        assertEquals("plan_clear", result.items().get(1).ledgerType());
        assertEquals("clear", result.items().get(1).displayType().code());
        assertEquals("basic", result.items().get(1).planTier().code());
        assertEquals("plan_expired", result.items().get(2).ledgerType());
        assertEquals("expire", result.items().get(2).displayType().code());
        assertEquals("plus", result.items().get(2).planTier().code());
        assertEquals("addon_expired", result.items().get(3).ledgerType());
        assertEquals("addon_expire", result.items().get(3).displayType().code());
    }

    @Test
    void getUserQuota_migratesLegacyDetectionBalanceIntoAddonWords() {
        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode("ai_detection");
        featureDef.setFeatureName("AI Detection");
        featureDef.setQuotaUnit("words");
        featureDef.setFreeQuotaPeriod("daily");
        featureDef.setFreeQuotaAmount(1L);
        featureDef.setIsActive(true);

        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(12L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("ai_detection");
        quota.setFreeBalance(1L);
        quota.setPlanBalance(30_000L);
        quota.setPaidBalance(210_000L);
        quota.setVersion(0);

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        UserAddonGrantEntity migratedGrant = new UserAddonGrantEntity();
        migratedGrant.setId(301L);
        migratedGrant.setGrantType("legacy_migration");
        migratedGrant.setStatus("active");
        migratedGrant.setInitialAmount(210_000L);
        migratedGrant.setRemainingAmount(210_000L);
        migratedGrant.setExpiresAt(LocalDateTime.now().plusMonths(6));

        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of(migratedGrant));
        when(userAddonGrantMapper.insert(any(UserAddonGrantEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        QuotaDomainServiceImpl service = new QuotaDomainServiceImpl(
                aiFeatureDefsMapper,
                aiFeaturePackageMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userAddonGrantMapper,
                quotaLedgerAllocationMapper,
                planQuotaService,
                addonGrantService,
                userSubscriptionMapper);

        QuotaBalance balance = service.getUserQuota("user_1", "ai_detection");

        verify(addonGrantService).expireEligible("user_1", "ai_detection", "balance_query");
        assertEquals(210_000L, balance.addonBalance());
        assertEquals(0L, balance.legacyBalance());
        assertEquals(210_000L, balance.paidBalance());
        assertEquals(210_001L, balance.totalAvailable());
    }

    @Test
    void getUserQuotaWithoutSubscriptionExposesOnlyExplicitLegacyEntitlements() {
        AiFeatureDefsEntity featureDef = assignmentFeature();
        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(12L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("task_create");
        quota.setFreeBalance(0L);
        quota.setPlanBalance(5L);
        quota.setPaidBalance(0L);
        quota.setVersion(0);
        UserAddonGrantEntity regularGrant = new UserAddonGrantEntity();
        regularGrant.setId(301L);
        regularGrant.setGrantType("addon");
        regularGrant.setStatus("active");
        regularGrant.setRemainingAmount(3L);
        regularGrant.setExpiresAt(LocalDateTime.now().plusMonths(1));
        UserAddonGrantEntity legacyGrant = new UserAddonGrantEntity();
        legacyGrant.setId(302L);
        legacyGrant.setGrantType("legacy_migration_refund");
        legacyGrant.setStatus("active");
        legacyGrant.setRemainingAmount(2L);
        legacyGrant.setExpiresAt(LocalDateTime.now().plusMonths(1));
        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAddonGrantMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(regularGrant, legacyGrant));

        QuotaBalance balance = service().getUserQuota("user_1", "task_create");

        assertEquals(0L, balance.planBalance());
        assertEquals(2L, balance.addonBalance());
        assertEquals(2L, balance.totalAvailable());
        assertEquals(1, balance.addonItems().size());
    }

    @Test
    void getUserQuota_usesResolvedSimulationTimeForFreeRefresh() {
        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode("task_create");
        featureDef.setFeatureName("Assignment");
        featureDef.setQuotaUnit("count");
        featureDef.setFreeQuotaPeriod("daily");
        featureDef.setFreeQuotaAmount(3L);
        featureDef.setIsActive(true);

        LocalDateTime fallbackNow = LocalDateTime.parse("2026-06-25T10:00:00");
        LocalDateTime simulatedNow = fallbackNow.plusDays(2);

        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(15L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("task_create");
        quota.setFreeBalance(1L);
        quota.setFreePeriodStart(fallbackNow.minusDays(1));
        quota.setFreePeriodEnd(fallbackNow.plusHours(2));
        quota.setPlanBalance(0L);
        quota.setPaidBalance(0L);
        quota.setVersion(0);

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        QuotaDomainServiceImpl service = serviceWithResolvedNow(simulatedNow);

        QuotaBalance balance = service.getUserQuota("user_1", "task_create");

        assertEquals(3L, balance.freeBalance());
        verify(userAiQuotaMapper).updateById(any(UserAiQuotaEntity.class));
    }

    @Test
    void getUserQuota_writesFreeRefreshLedgerWithFullQuotaAmount() {
        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode("task_create");
        featureDef.setFeatureName("Assignment");
        featureDef.setQuotaUnit("count");
        featureDef.setFreeQuotaPeriod("daily");
        featureDef.setFreeQuotaAmount(3L);
        featureDef.setIsActive(true);

        LocalDateTime resolvedNow = LocalDateTime.parse("2026-06-27T10:00:00");

        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(115L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("task_create");
        quota.setFreeBalance(1L);
        quota.setFreePeriodStart(resolvedNow.minusDays(2));
        quota.setFreePeriodEnd(resolvedNow.minusHours(1));
        quota.setPlanBalance(0L);
        quota.setPaidBalance(0L);
        quota.setVersion(0);

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        QuotaDomainServiceImpl service = serviceWithResolvedNow(resolvedNow);

        service.getUserQuota("user_1", "task_create");

        ArgumentCaptor<QuotaLedgerEntity> ledgerCaptor = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper).insert(ledgerCaptor.capture());
        QuotaLedgerEntity ledger = ledgerCaptor.getValue();
        assertEquals("free_refresh", ledger.getLedgerType());
        assertEquals(3L, ledger.getAmount());
        assertEquals(3L, ledger.getFreeBalanceAfter());
    }

    @Test
    void getUserQuota_writesFreeRefreshLedgerEvenWhenBalanceWasAlreadyFull() {
        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode("task_create");
        featureDef.setFeatureName("Assignment");
        featureDef.setQuotaUnit("count");
        featureDef.setFreeQuotaPeriod("daily");
        featureDef.setFreeQuotaAmount(3L);
        featureDef.setIsActive(true);

        LocalDateTime resolvedNow = LocalDateTime.parse("2026-06-27T10:00:00");

        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(116L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("task_create");
        quota.setFreeBalance(3L);
        quota.setFreePeriodStart(resolvedNow.minusDays(2));
        quota.setFreePeriodEnd(resolvedNow.minusHours(1));
        quota.setPlanBalance(0L);
        quota.setPaidBalance(0L);
        quota.setVersion(0);

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        QuotaDomainServiceImpl service = serviceWithResolvedNow(resolvedNow);

        service.getUserQuota("user_1", "task_create");

        ArgumentCaptor<QuotaLedgerEntity> ledgerCaptor = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper).insert(ledgerCaptor.capture());
        QuotaLedgerEntity ledger = ledgerCaptor.getValue();
        assertEquals("free_refresh", ledger.getLedgerType());
        assertEquals(3L, ledger.getAmount());
        assertEquals(3L, ledger.getFreeBalanceAfter());
    }

    @Test
    void getUserQuota_usesResolvedSimulationTimeForAddonExpiry() {
        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode("task_create");
        featureDef.setFeatureName("Assignment");
        featureDef.setQuotaUnit("count");
        featureDef.setFreeQuotaPeriod("monthly");
        featureDef.setFreeQuotaAmount(0L);
        featureDef.setIsActive(true);

        LocalDateTime fallbackNow = LocalDateTime.parse("2026-06-25T10:00:00");
        LocalDateTime simulatedNow = fallbackNow.plusDays(5);

        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(16L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("task_create");
        quota.setFreeBalance(0L);
        quota.setPlanBalance(0L);
        quota.setPaidBalance(0L);
        quota.setVersion(0);

        UserAddonGrantEntity addonGrant = new UserAddonGrantEntity();
        addonGrant.setId(401L);
        addonGrant.setGrantType("addon");
        addonGrant.setStatus("active");
        addonGrant.setInitialAmount(3L);
        addonGrant.setRemainingAmount(3L);
        addonGrant.setExpiresAt(fallbackNow.plusDays(1));

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of(addonGrant));

        QuotaDomainServiceImpl service = serviceWithResolvedNow(simulatedNow);

        QuotaBalance balance = service.getUserQuota("user_1", "task_create");

        assertEquals(0L, balance.addonBalance());
        assertEquals(0L, balance.totalAvailable());
    }

    @Test
    void getUserQuota_reanchorsFutureFreeWindowBackToResolvedNow() {
        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode("task_create");
        featureDef.setFeatureName("Assignment");
        featureDef.setQuotaUnit("count");
        featureDef.setFreeQuotaPeriod("daily");
        featureDef.setFreeQuotaAmount(3L);
        featureDef.setIsActive(true);

        LocalDateTime resolvedNow = LocalDateTime.parse("2026-06-25T10:00:00");
        LocalDateTime futureStart = resolvedNow.plusDays(5);

        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(17L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("task_create");
        quota.setFreeBalance(1L);
        quota.setFreePeriodStart(futureStart);
        quota.setFreePeriodEnd(futureStart.plusDays(1));
        quota.setPlanBalance(0L);
        quota.setPaidBalance(0L);
        quota.setVersion(0);

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        QuotaDomainServiceImpl service = serviceWithResolvedNow(resolvedNow);

        QuotaBalance balance = service.getUserQuota("user_1", "task_create");

        assertEquals(3L, balance.freeBalance());
        assertEquals(resolvedNow.plusDays(1), balance.freePeriodEnd());

        ArgumentCaptor<UserAiQuotaEntity> quotaCaptor = ArgumentCaptor.forClass(UserAiQuotaEntity.class);
        verify(userAiQuotaMapper).updateById(quotaCaptor.capture());
        assertEquals(resolvedNow, quotaCaptor.getValue().getFreePeriodStart());
        assertEquals(resolvedNow.plusDays(1), quotaCaptor.getValue().getFreePeriodEnd());
    }

    @Test
    void getUserQuota_reanchorsFutureAddonGrantBackToResolvedNow() {
        stubActiveSubscription();
        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode("task_create");
        featureDef.setFeatureName("Assignment");
        featureDef.setQuotaUnit("count");
        featureDef.setFreeQuotaPeriod("monthly");
        featureDef.setFreeQuotaAmount(0L);
        featureDef.setIsActive(true);

        LocalDateTime resolvedNow = LocalDateTime.parse("2026-06-25T10:00:00");
        LocalDateTime futurePurchaseTime = resolvedNow.plusDays(5);

        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(18L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("task_create");
        quota.setFreeBalance(0L);
        quota.setPlanBalance(0L);
        quota.setPaidBalance(0L);
        quota.setVersion(0);

        UserAddonGrantEntity addonGrant = new UserAddonGrantEntity();
        addonGrant.setId(501L);
        addonGrant.setGrantType("addon");
        addonGrant.setStatus("active");
        addonGrant.setInitialAmount(3L);
        addonGrant.setRemainingAmount(3L);
        addonGrant.setPurchasedAt(futurePurchaseTime);
        addonGrant.setExpiresAt(futurePurchaseTime.plusDays(30));

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of(addonGrant));
        when(userAddonGrantMapper.updateById(any(UserAddonGrantEntity.class))).thenReturn(1);

        QuotaDomainServiceImpl service = serviceWithResolvedNow(resolvedNow);

        QuotaBalance balance = service.getUserQuota("user_1", "task_create");

        assertEquals(3L, balance.addonBalance());

        ArgumentCaptor<UserAddonGrantEntity> grantCaptor = ArgumentCaptor.forClass(UserAddonGrantEntity.class);
        verify(userAddonGrantMapper).updateById(grantCaptor.capture());
        assertEquals(resolvedNow, grantCaptor.getValue().getPurchasedAt());
        assertEquals(resolvedNow.plusDays(30), grantCaptor.getValue().getExpiresAt());
        assertEquals("active", grantCaptor.getValue().getStatus());
    }

    @Test
    void consume_debitsDetectionLegacyBalanceByWords() {
        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode("ai_detection");
        featureDef.setFeatureName("AI Detection");
        featureDef.setQuotaUnit("words");
        featureDef.setFreeQuotaPeriod("daily");
        featureDef.setFreeQuotaAmount(0L);
        featureDef.setIsActive(true);

        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(12L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("ai_detection");
        quota.setFreeBalance(0L);
        quota.setPlanBalance(0L);
        quota.setPaidBalance(210_000L);
        quota.setVersion(0);

        UserAddonGrantEntity migratedGrant = new UserAddonGrantEntity();
        migratedGrant.setId(302L);
        migratedGrant.setGrantType("legacy_migration");
        migratedGrant.setStatus("active");
        migratedGrant.setInitialAmount(210_000L);
        migratedGrant.setRemainingAmount(210_000L);
        migratedGrant.setExpiresAt(LocalDateTime.now().plusMonths(6));

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of(migratedGrant));
        when(userAddonGrantMapper.insert(any(UserAddonGrantEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.updateById(any(UserAddonGrantEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenAnswer(invocation -> {
            QuotaLedgerEntity ledger = invocation.getArgument(0);
            if (ledger.getId() == null) {
                ledger.setId("consume".equals(ledger.getLedgerType()) ? 601L : 600L);
            }
            return 1;
        });
        when(quotaLedgerAllocationMapper.insert(any(QuotaLedgerAllocationEntity.class))).thenReturn(1);

        QuotaDomainServiceImpl service = new QuotaDomainServiceImpl(
                aiFeatureDefsMapper,
                aiFeaturePackageMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userAddonGrantMapper,
                quotaLedgerAllocationMapper,
                planQuotaService,
                addonGrantService,
                userSubscriptionMapper);

        ConsumeResult result = service.consume(
                "user_1",
                "ai_detection",
                500L,
                "verla_session",
                "session_1",
                Map.of());

        assertEquals(601L, result.ledgerId());
        verify(addonGrantService).expireEligible("user_1", "ai_detection", "consume");

        ArgumentCaptor<UserAiQuotaEntity> quotaCaptor = ArgumentCaptor.forClass(UserAiQuotaEntity.class);
        verify(userAiQuotaMapper, times(2)).updateById(quotaCaptor.capture());
        assertEquals(0L, quotaCaptor.getAllValues().get(0).getPaidBalance());
        assertEquals(0L, quotaCaptor.getAllValues().get(1).getPaidBalance());

        ArgumentCaptor<QuotaLedgerEntity> ledgerCaptor = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper, times(2)).insert(ledgerCaptor.capture());
        QuotaLedgerEntity ledger = ledgerCaptor.getAllValues().stream()
                .filter(item -> "consume".equals(item.getLedgerType()))
                .findFirst()
                .orElseThrow();
        assertEquals(-500L, ledger.getAmount());
        assertEquals(0L, ledger.getPaidBalanceAfter());

        ArgumentCaptor<QuotaLedgerAllocationEntity> allocationCaptor =
                ArgumentCaptor.forClass(QuotaLedgerAllocationEntity.class);
        verify(quotaLedgerAllocationMapper).insert(allocationCaptor.capture());
        assertEquals("addon", allocationCaptor.getValue().getPoolType());
        assertEquals(500L, allocationCaptor.getValue().getAmount());
    }

    @Test
    void getAllUserQuotas_refreshesPlanQuotasOnceBeforeBuildingBalances() {
        AiFeatureDefsEntity assignment = new AiFeatureDefsEntity();
        assignment.setFeatureCode("task_create");
        assignment.setFeatureName("Assignment");
        assignment.setQuotaUnit("count");
        assignment.setFreeQuotaPeriod("monthly");
        assignment.setFreeQuotaAmount(1L);
        assignment.setIsActive(true);
        assignment.setDisplayOrder(1);

        AiFeatureDefsEntity detection = new AiFeatureDefsEntity();
        detection.setFeatureCode("ai_detection");
        detection.setFeatureName("AI Detection");
        detection.setQuotaUnit("words");
        detection.setFreeQuotaPeriod("monthly");
        detection.setFreeQuotaAmount(3000L);
        detection.setIsActive(true);
        detection.setDisplayOrder(2);

        UserAiQuotaEntity assignmentQuota = new UserAiQuotaEntity();
        assignmentQuota.setId(11L);
        assignmentQuota.setClerkUserId("user_1");
        assignmentQuota.setFeatureCode("task_create");
        assignmentQuota.setFreeBalance(1L);
        assignmentQuota.setPlanBalance(0L);
        assignmentQuota.setPaidBalance(0L);
        assignmentQuota.setVersion(0);

        UserAiQuotaEntity detectionQuota = new UserAiQuotaEntity();
        detectionQuota.setId(12L);
        detectionQuota.setClerkUserId("user_1");
        detectionQuota.setFeatureCode("ai_detection");
        detectionQuota.setFreeBalance(3000L);
        detectionQuota.setPlanBalance(0L);
        detectionQuota.setPaidBalance(0L);
        detectionQuota.setVersion(0);

        when(aiFeatureDefsMapper.selectList(any(Wrapper.class))).thenReturn(List.of(assignment, detection));
        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(assignment, detection);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(assignmentQuota, detectionQuota);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        QuotaDomainServiceImpl service = new QuotaDomainServiceImpl(
                aiFeatureDefsMapper,
                aiFeaturePackageMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userAddonGrantMapper,
                quotaLedgerAllocationMapper,
                planQuotaService,
                addonGrantService,
                userSubscriptionMapper);

        List<QuotaBalance> balances = service.getAllUserQuotas("user_1");

        assertEquals(2, balances.size());
        verify(planQuotaService, times(1)).refreshAllPlanQuotasIfNeeded("user_1");
        verify(planQuotaService, never()).refreshPlanQuotaIfNeeded(any(), any());
    }

    @Test
    void consume_prefersFree_thenPlan_thenAddon_thenLegacy() {
        stubActiveSubscription();
        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode("task_create");
        featureDef.setFeatureName("Assignment");
        featureDef.setQuotaUnit("count");
        featureDef.setFreeQuotaPeriod("monthly");
        featureDef.setFreeQuotaAmount(1L);
        featureDef.setIsActive(true);

        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(11L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("task_create");
        quota.setFreeBalance(1L);
        quota.setPlanBalance(2L);
        quota.setPlanPeriodEnd(LocalDateTime.parse("2026-07-15T00:00:00"));
        quota.setPaidBalance(0L);
        quota.setVersion(0);

        UserAddonGrantEntity addonGrant = new UserAddonGrantEntity();
        addonGrant.setId(99L);
        addonGrant.setClerkUserId("user_1");
        addonGrant.setFeatureCode("task_create");
        addonGrant.setAddonCode("addon_assignment_3");
        addonGrant.setGrantType("addon");
        addonGrant.setStatus("active");
        addonGrant.setInitialAmount(3L);
        addonGrant.setRemainingAmount(3L);
        addonGrant.setExpiresAt(LocalDateTime.now().plusDays(7));

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of(addonGrant));
        when(userAddonGrantMapper.updateById(any(UserAddonGrantEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenAnswer(invocation -> {
            QuotaLedgerEntity ledger = invocation.getArgument(0);
            if (ledger.getId() == null) {
                ledger.setId(501L);
            }
            return 1;
        });
        when(quotaLedgerAllocationMapper.insert(any(QuotaLedgerAllocationEntity.class))).thenReturn(1);

        QuotaDomainServiceImpl service = new QuotaDomainServiceImpl(
                aiFeatureDefsMapper,
                aiFeaturePackageMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userAddonGrantMapper,
                quotaLedgerAllocationMapper,
                planQuotaService,
                addonGrantService,
                userSubscriptionMapper);

        ConsumeResult result = service.consume(
                "user_1",
                "task_create",
                5L,
                "verla_session",
                "session_1",
                Map.of("conversation_id", 123L));

        assertEquals(501L, result.ledgerId());

        ArgumentCaptor<QuotaLedgerEntity> ledgerCaptor = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper).insert(ledgerCaptor.capture());
        QuotaLedgerEntity ledger = ledgerCaptor.getValue();
        assertEquals(0L, ledger.getFreeBalanceAfter());
        assertEquals(0L, ledger.getPlanBalanceAfter());
        assertEquals(1L, ledger.getAddonBalanceAfter());
        assertEquals(0L, ledger.getPaidBalanceAfter());

        ArgumentCaptor<QuotaLedgerAllocationEntity> allocationCaptor =
                ArgumentCaptor.forClass(QuotaLedgerAllocationEntity.class);
        verify(quotaLedgerAllocationMapper, times(3)).insert(allocationCaptor.capture());

        List<QuotaLedgerAllocationEntity> allocations = allocationCaptor.getAllValues();
        assertEquals("free", allocations.get(0).getPoolType());
        assertEquals(1L, allocations.get(0).getAmount());
        assertEquals("plan", allocations.get(1).getPoolType());
        assertEquals(2L, allocations.get(1).getAmount());
        assertEquals(quota.getPlanPeriodEnd(), allocations.get(1).getSourcePeriodEnd());
        assertEquals("addon", allocations.get(2).getPoolType());
        assertEquals(99L, allocations.get(2).getGrantId());
        assertEquals(2L, allocations.get(2).getAmount());
        assertEquals(addonGrant.getExpiresAt(), allocations.get(2).getSourcePeriodEnd());
    }

    @Test
    void consume_shouldStampLedgerCreatedAtWithResolvedAppTime() {
        LocalDateTime resolvedNow = LocalDateTime.of(2026, 6, 26, 13, 23, 4);

        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode("humanizer");
        featureDef.setFeatureName("Humanizer");
        featureDef.setQuotaUnit("words");
        featureDef.setFreeQuotaPeriod("monthly");
        featureDef.setFreeQuotaAmount(1000L);
        featureDef.setIsActive(true);

        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(21L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("humanizer");
        quota.setFreeBalance(1000L);
        quota.setPlanBalance(10L);
        quota.setPaidBalance(0L);
        quota.setVersion(0);

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenAnswer(invocation -> {
            QuotaLedgerEntity ledger = invocation.getArgument(0);
            ledger.setId(7858L);
            return 1;
        });
        when(quotaLedgerAllocationMapper.insert(any(QuotaLedgerAllocationEntity.class))).thenReturn(1);

        QuotaDomainServiceImpl service = serviceWithResolvedNow(resolvedNow);
        service.consume("user_1", "humanizer", 223L, "verla_session", "6776", Map.of());

        ArgumentCaptor<QuotaLedgerEntity> ledgerCaptor = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper).insert(ledgerCaptor.capture());
        assertEquals(resolvedNow, ledgerCaptor.getValue().getCreatedAt());
        assertEquals("consume", ledgerCaptor.getValue().getLedgerType());
    }

    @Test
    void consume_assignment_debitsFreeBeforePlanAndAddon() {
        stubActiveSubscription();
        UserAiQuotaEntity quota = assignmentQuota(1L, 2L, 0L);
        UserAddonGrantEntity addonGrant = addonGrant(99L, "active", 3L, LocalDateTime.now().plusDays(7));

        stubAssignmentConsume(quota, List.of(addonGrant), 701L);

        QuotaDomainServiceImpl service = service();
        ConsumeResult result = consumeAssignment(service, "session_free");

        assertEquals(701L, result.ledgerId());
        assertEquals(0L, quota.getFreeBalance());
        assertEquals(2L, quota.getPlanBalance());
        assertEquals(3L, addonGrant.getRemainingAmount());
        verify(userAddonGrantMapper, never()).updateById(any(UserAddonGrantEntity.class));

        QuotaLedgerEntity ledger = captureOnlyLedger();
        assertEquals(0L, ledger.getFreeBalanceAfter());
        assertEquals(2L, ledger.getPlanBalanceAfter());
        assertEquals(3L, ledger.getAddonBalanceAfter());

        List<QuotaLedgerAllocationEntity> allocations = captureAllocations(1);
        assertEquals("free", allocations.get(0).getPoolType());
        assertEquals(1L, allocations.get(0).getAmount());
    }

    @Test
    void consume_assignment_debitsPlanBeforeAddonWhenFreeExhausted() {
        stubActiveSubscription();
        UserAiQuotaEntity quota = assignmentQuota(0L, 2L, 0L);
        UserAddonGrantEntity addonGrant = addonGrant(99L, "active", 3L, LocalDateTime.now().plusDays(7));

        stubAssignmentConsume(quota, List.of(addonGrant), 702L);

        QuotaDomainServiceImpl service = service();
        ConsumeResult result = consumeAssignment(service, "session_plan");

        assertEquals(702L, result.ledgerId());
        assertEquals(0L, quota.getFreeBalance());
        assertEquals(1L, quota.getPlanBalance());
        assertEquals(3L, addonGrant.getRemainingAmount());
        verify(userAddonGrantMapper, never()).updateById(any(UserAddonGrantEntity.class));

        QuotaLedgerEntity ledger = captureOnlyLedger();
        assertEquals(0L, ledger.getFreeBalanceAfter());
        assertEquals(1L, ledger.getPlanBalanceAfter());
        assertEquals(3L, ledger.getAddonBalanceAfter());

        List<QuotaLedgerAllocationEntity> allocations = captureAllocations(1);
        assertEquals("plan", allocations.get(0).getPoolType());
        assertEquals(1L, allocations.get(0).getAmount());
    }

    @Test
    void consume_rejectsPlanAndAddonAfterPastDueGraceExpires() {
        LocalDateTime now = LocalDateTime.now();
        UserAiQuotaEntity quota = assignmentQuota(0L, 2L, 0L);
        UserAddonGrantEntity addonGrant = addonGrant(99L, "active", 3L, now.plusDays(7));
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setClerkUserId("user_1");
        subscription.setStatus("past_due");
        subscription.setGraceEndAt(now.minusMinutes(1));

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(assignmentFeature());
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(subscription);

        QuotaDomainServiceImpl service = service();

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> consumeAssignment(service, "session_past_due_expired"));

        assertTrue(ex.getMessage().contains("Insufficient quota"));
        verify(userAiQuotaMapper, never()).updateById(any(UserAiQuotaEntity.class));
        verify(userAddonGrantMapper, never()).updateById(any(UserAddonGrantEntity.class));
        verify(quotaLedgerMapper, never()).insert(any(QuotaLedgerEntity.class));
    }

    @Test
    void consume_assignment_debitsActiveAddonWhenFreeAndPlanExhausted() {
        stubActiveSubscription();
        UserAiQuotaEntity quota = assignmentQuota(0L, 0L, 0L);
        UserAddonGrantEntity addonGrant = addonGrant(99L, "active", 3L, LocalDateTime.now().plusDays(7));

        stubAssignmentConsume(quota, List.of(addonGrant), 703L);
        when(userAddonGrantMapper.updateById(any(UserAddonGrantEntity.class))).thenReturn(1);

        QuotaDomainServiceImpl service = service();
        ConsumeResult result = consumeAssignment(service, "session_addon");

        assertEquals(703L, result.ledgerId());
        assertEquals(2L, addonGrant.getRemainingAmount());
        assertEquals("active", addonGrant.getStatus());
        verify(userAddonGrantMapper).updateById(addonGrant);

        QuotaLedgerEntity ledger = captureOnlyLedger();
        assertEquals(2L, ledger.getAddonBalanceAfter());

        List<QuotaLedgerAllocationEntity> allocations = captureAllocations(1);
        assertEquals("addon", allocations.get(0).getPoolType());
        assertEquals(99L, allocations.get(0).getGrantId());
        assertEquals(1L, allocations.get(0).getAmount());
    }

    @Test
    void consume_assignmentRejectsPausedAddonWhenMemberExpired() {
        UserAiQuotaEntity quota = assignmentQuota(0L, 0L, 0L);

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(assignmentFeature());
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        QuotaDomainServiceImpl service = service();
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> consumeAssignment(service, "session_paused_addon"));

        assertTrue(ex.getMessage().contains("Insufficient quota"));
        verify(userAddonGrantMapper, never()).updateById(any(UserAddonGrantEntity.class));
        verify(userAiQuotaMapper, never()).updateById(any(UserAiQuotaEntity.class));
        verify(quotaLedgerMapper, never()).insert(any(QuotaLedgerEntity.class));
        verify(quotaLedgerAllocationMapper, never()).insert(any(QuotaLedgerAllocationEntity.class));
    }

    @Test
    void consume_assignmentRejectsExpiredAddon() {
        UserAiQuotaEntity quota = assignmentQuota(0L, 0L, 0L);

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(assignmentFeature());
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        QuotaDomainServiceImpl service = service();
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> consumeAssignment(service, "session_expired_addon"));

        assertTrue(ex.getMessage().contains("Insufficient quota"));
        verify(userAddonGrantMapper, never()).updateById(any(UserAddonGrantEntity.class));
        verify(userAiQuotaMapper, never()).updateById(any(UserAiQuotaEntity.class));
        verify(quotaLedgerMapper, never()).insert(any(QuotaLedgerEntity.class));
        verify(quotaLedgerAllocationMapper, never()).insert(any(QuotaLedgerAllocationEntity.class));
    }

    @Test
    void consume_assignmentUsesEarliestExpiringAddonFirst() {
        stubActiveSubscription();
        UserAiQuotaEntity quota = assignmentQuota(0L, 0L, 0L);
        UserAddonGrantEntity earlierGrant = addonGrant(100L, "active", 3L, LocalDateTime.now().plusDays(1));
        UserAddonGrantEntity laterGrant = addonGrant(101L, "active", 3L, LocalDateTime.now().plusDays(7));

        stubAssignmentConsume(quota, List.of(laterGrant, earlierGrant), 704L);
        when(userAddonGrantMapper.updateById(any(UserAddonGrantEntity.class))).thenReturn(1);

        QuotaDomainServiceImpl service = service();
        ConsumeResult result = consumeAssignment(service, "session_earliest_addon");

        assertEquals(704L, result.ledgerId());
        assertEquals(2L, earlierGrant.getRemainingAmount());
        assertEquals(3L, laterGrant.getRemainingAmount());

        ArgumentCaptor<UserAddonGrantEntity> grantCaptor = ArgumentCaptor.forClass(UserAddonGrantEntity.class);
        verify(userAddonGrantMapper).updateById(grantCaptor.capture());
        assertEquals(100L, grantCaptor.getValue().getId());

        List<QuotaLedgerAllocationEntity> allocations = captureAllocations(1);
        assertEquals(100L, allocations.get(0).getGrantId());
    }

    @Test
    void consume_assignmentSpansMultipleAddonsAcrossSequentialCreations() {
        stubActiveSubscription();
        UserAiQuotaEntity quota = assignmentQuota(0L, 0L, 0L);
        UserAddonGrantEntity firstGrant = addonGrant(100L, "active", 1L, LocalDateTime.now().plusDays(1));
        UserAddonGrantEntity secondGrant = addonGrant(101L, "active", 3L, LocalDateTime.now().plusDays(7));

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(assignmentFeature());
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(secondGrant, firstGrant), List.of(secondGrant));
        when(userAddonGrantMapper.updateById(any(UserAddonGrantEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenAnswer(invocation -> {
            QuotaLedgerEntity ledger = invocation.getArgument(0);
            ledger.setId(705L);
            return 1;
        });
        when(quotaLedgerAllocationMapper.insert(any(QuotaLedgerAllocationEntity.class))).thenReturn(1);

        QuotaDomainServiceImpl service = service();
        ConsumeResult first = consumeAssignment(service, "session_addon_a");
        ConsumeResult second = consumeAssignment(service, "session_addon_b");

        assertEquals(705L, first.ledgerId());
        assertEquals(705L, second.ledgerId());
        assertEquals(0L, firstGrant.getRemainingAmount());
        assertEquals("depleted", firstGrant.getStatus());
        assertEquals(2L, secondGrant.getRemainingAmount());

        ArgumentCaptor<UserAddonGrantEntity> grantCaptor = ArgumentCaptor.forClass(UserAddonGrantEntity.class);
        verify(userAddonGrantMapper, times(2)).updateById(grantCaptor.capture());
        assertEquals(List.of(100L, 101L), grantCaptor.getAllValues().stream()
                .map(UserAddonGrantEntity::getId)
                .toList());

        List<QuotaLedgerAllocationEntity> allocations = captureAllocations(2);
        assertEquals(100L, allocations.get(0).getGrantId());
        assertEquals(101L, allocations.get(1).getGrantId());
    }

    @Test
    void consume_returnsExistingLedger_whenIdempotencyKeyRepeated() {
        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode("task_create");
        featureDef.setFeatureName("Assignment");
        featureDef.setQuotaUnit("count");
        featureDef.setFreeQuotaPeriod("monthly");
        featureDef.setFreeQuotaAmount(1L);
        featureDef.setIsActive(true);

        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(11L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("task_create");
        quota.setFreeBalance(1L);
        quota.setPlanBalance(0L);
        quota.setPaidBalance(0L);
        quota.setVersion(0);

        QuotaLedgerEntity existingLedger = new QuotaLedgerEntity();
        existingLedger.setId(501L);

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null, existingLedger);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenAnswer(invocation -> {
            QuotaLedgerEntity ledger = invocation.getArgument(0);
            ledger.setId(501L);
            return 1;
        });
        when(quotaLedgerAllocationMapper.insert(any(QuotaLedgerAllocationEntity.class))).thenReturn(1);

        QuotaDomainServiceImpl service = new QuotaDomainServiceImpl(
                aiFeatureDefsMapper,
                aiFeaturePackageMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userAddonGrantMapper,
                quotaLedgerAllocationMapper,
                planQuotaService,
                addonGrantService,
                userSubscriptionMapper);

        ConsumeResult first = service.consume(
                "user_1",
                "task_create",
                1L,
                "verla_session",
                "session_1",
                Map.of("conversation_id", 123L),
                "assignment:123:generate");
        ConsumeResult second = service.consume(
                "user_1",
                "task_create",
                1L,
                "verla_session",
                "session_1",
                Map.of("conversation_id", 123L),
                "assignment:123:generate");

        assertEquals(501L, first.ledgerId());
        assertEquals(501L, second.ledgerId());
        verify(userAiQuotaMapper, times(1)).updateById(any(UserAiQuotaEntity.class));
        verify(quotaLedgerMapper, times(1)).insert(any(QuotaLedgerEntity.class));
        verify(quotaLedgerAllocationMapper, times(1)).insert(any(QuotaLedgerAllocationEntity.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "1000,active,false,refunded,2,0",
            "1000,active,true,refunded,2,0",
            "500,active,false,active,0,3",
            "500,paused,false,paused,0,3",
            "500,disputed,false,disputed,0,3",
            "500,active,true,expired,0,3",
            "800,active,false,active,0,0",
            "900,active,true,expired,1,0",
            "300,paused,false,paused,0,5"
    })
    void cashRefundBeforeFailedTaskOnlyRestoresTheOriginalNetAllocation(
            int cashRefund, String before, boolean expired, String after, long remainingDebt, long restored) {
        var now = DateTimeFormats.now();
        var quota = assignmentQuota(2, 4, 1);
        var original = addonGrant(99L, before, 3, expired ? now.minusDays(1) : now.plusDays(1));
        original.setInitialAmount(10L); // Seven consumed, five by this task.
        original.setStripePaymentIntentId("pi_original");
        if ("paused".equals(before)) original.setPausedAt(now.minusHours(2));
        if ("disputed".equals(before)) original.setPreDisputeStatus("active");
        var newPack = addonGrant(100L, "active", 7, now.plusDays(30));
        var grants = new ArrayList<>(List.of(original, newPack));
        var consume = taskDebit(5L);
        var allocation = taskAddonAllocation(99L, 5L);
        if (restored > 0) when(quotaLedgerAllocationMapper.insert(any(QuotaLedgerAllocationEntity.class))).thenReturn(1);
        allocation.setSourcePeriodEnd(original.getExpiresAt());
        var ledgers = new ArrayList<QuotaLedgerEntity>();
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenAnswer(call -> ledgers.stream()
                .filter(row -> "refund:501".equals(row.getIdempotencyKey())).findFirst().orElse(null));
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenAnswer(call -> {
            QuotaLedgerEntity row = call.getArgument(0);
            row.setId(600L + ledgers.size());
            ledgers.add(row);
            return 1;
        });
        when(quotaLedgerMapper.selectById(501L)).thenReturn(consume);
        when(quotaLedgerAllocationMapper.selectList(any(Wrapper.class))).thenReturn(List.of(allocation));
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(quota)).thenReturn(1);
        when(userAddonGrantMapper.selectOne(any(Wrapper.class))).thenReturn(original);
        when(userAddonGrantMapper.selectById(99L)).thenReturn(original);
        when(userAddonGrantMapper.updateById(original)).thenReturn(1);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenAnswer(call -> grants.stream()
                .filter(g -> "active".equals(g.getStatus()) && g.getExpiresAt().isAfter(now)).toList());
        org.mockito.Mockito.lenient().when(userAddonGrantMapper.insert(any(UserAddonGrantEntity.class))).thenAnswer(call -> {
            UserAddonGrantEntity grant = call.getArgument(0);
            grant.setId(101L);
            grants.add(grant);
            return 1;
        });

        var cash = new AddonGrantServiceImpl(null, userAddonGrantMapper, quotaLedgerMapper, userSubscriptionMapper);
        cash.adjustForRefund("pi_original", "refund_1", cashRefund, 1000);
        long debt = original.getQuotaDebtAmount();
        var domain = serviceWithResolvedNow(now);
        domain.refund(501L, "failed");
        domain.refund(501L, "retry");

        assertEquals(remainingDebt, original.getQuotaDebtAmount());
        assertEquals(after, original.getStatus());
        assertEquals(cashRefund / 100L, original.getReversedAmount());
        assertEquals(expired ? 0 : restored, original.getRemainingAmount());
        if ("paused".equals(before)) assertEquals(now.minusHours(2), original.getPausedAt());
        if ("disputed".equals(before)) assertEquals("active", original.getPreDisputeStatus());
        assertEquals(7L, newPack.getRemainingAmount());
        verify(userAddonGrantMapper, never()).updateById(newPack);
        assertEquals(2L, quota.getFreeBalance());
        assertEquals(4L, quota.getPlanBalance());
        assertEquals(1L, quota.getPaidBalance());
        boolean compensated = expired && restored > 0;
        assertEquals(compensated ? 3 : 2, grants.size());
        if (compensated) {
            assertEquals("compensation", grants.get(2).getGrantType());
            assertEquals(restored, grants.get(2).getRemainingAmount());
        }
        assertEquals(compensated ? 3 : 2, ledgers.size());
        var refund = ledgers.get(ledgers.size() - 1);
        assertEquals("refund", refund.getLedgerType());
        assertEquals("refund:501", refund.getIdempotencyKey());
        assertEquals(restored, refund.getAmount());
        assertEquals(7 + (compensated || "active".equals(after) ? restored : 0), refund.getAddonBalanceAfter());
        var context = com.google.gson.JsonParser.parseString(refund.getBizContext()).getAsJsonObject();
        assertEquals(restored, context.get("refunded").getAsLong());
        if (debt > 0) {
            var adjustment = context.getAsJsonArray("addon_refund_adjustments").get(0).getAsJsonObject();
            assertEquals(99L, adjustment.get("grant_id").getAsLong());
            assertEquals(debt - remainingDebt, adjustment.get("debt_offset").getAsLong());
        }
        var allocations = captureAllocations(restored == 0 ? 0 : 1);
        if (restored > 0) {
            assertEquals(refund.getId(), allocations.get(0).getQuotaLedgerId());
            assertEquals(compensated ? 101L : 99L, allocations.get(0).getGrantId());
            assertEquals(restored, allocations.get(0).getAmount());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "refunded,0,0,depleted", "refunded,1,0,depleted", "refunded,5,3,depleted", "depleted,5,3,depleted",
            "refunded,1,0,paused","refunded,1,0,disputed"
    })
    void failedMixedTaskDoesNotApplyOriginalDebtToPlanOrAnotherPack(String status, long debt, long debtLeft, String otherState) {
        var now = DateTimeFormats.now();
        var original = addonGrant(99L, status, 0, now.plusDays(1));
        original.setInitialAmount(10L);
        original.setReversedAmount("refunded".equals(status) ? 10L : 6L);
        original.setQuotaDebtAmount(debt);
        var other = addonGrant(100L, otherState, 0, now.plusDays(4));
        other.setInitialAmount(3L);
        var quota = assignmentQuota(1, 2, 0);
        var consume = taskDebit(6L);
        var plan = new QuotaLedgerAllocationEntity();
        plan.setPoolType("plan");
        plan.setAmount(1L);
        when(quotaLedgerMapper.selectById(501L)).thenReturn(consume);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(consume, null);
        when(quotaLedgerAllocationMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(plan, taskAddonAllocation(99L, 2L), taskAddonAllocation(100L, 3L)));
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(quota)).thenReturn(1);
        when(userAddonGrantMapper.selectById(99L)).thenReturn(original);
        when(userAddonGrantMapper.selectById(100L)).thenReturn(other);
        when(userAddonGrantMapper.updateById(any(UserAddonGrantEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn("depleted".equals(otherState) ? List.of(other) : List.of());
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenAnswer(call -> {
            ((QuotaLedgerEntity) call.getArgument(0)).setId(601L);
            return 1;
        });
        when(quotaLedgerAllocationMapper.insert(any(QuotaLedgerAllocationEntity.class))).thenReturn(1);

        serviceWithResolvedNow(now).refundByTaskId(701L, "failed");

        assertEquals(debtLeft, original.getQuotaDebtAmount());
        assertEquals(0L, original.getRemainingAmount());
        assertEquals(status, original.getStatus());
        assertEquals(3L, other.getRemainingAmount());
        assertEquals("depleted".equals(otherState) ? "active" : otherState,other.getStatus());
        assertEquals(1L, quota.getFreeBalance());
        assertEquals(3L, quota.getPlanBalance());
        assertEquals(0L, quota.getPaidBalance());
        var refund = captureOnlyLedger();
        assertEquals(4L, refund.getAmount());
        assertEquals("depleted".equals(otherState) ? 3L : 0L, refund.getAddonBalanceAfter());
        var rows = captureAllocations(2);
        assertEquals("plan", rows.get(0).getPoolType());
        assertEquals(1L, rows.get(0).getAmount());
        assertEquals(100L, rows.get(1).getGrantId());
        assertEquals(3L, rows.get(1).getAmount());
        verify(userAddonGrantMapper, never()).insert(any(UserAddonGrantEntity.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"owner", "feature", "wrongGrant", "conflict", "ledgerMiss", "allocationMiss"})
    void failedTaskRejectsConflictingCashRefundAllocationOrWrite(String scenario) {
        var now = DateTimeFormats.now();
        var original = addonGrant(99L, "depleted", 0, now.plusDays(1));
        original.setInitialAmount(5L);
        original.setQuotaDebtAmount(1L);
        original.setReversedAmount(2L);
        if ("owner".equals(scenario)) original.setClerkUserId("other");
        if ("feature".equals(scenario)) original.setFeatureCode("other");
        if ("wrongGrant".equals(scenario)) original.setId(100L);
        var quota = assignmentQuota(0, 0, 0);
        when(quotaLedgerMapper.selectById(501L)).thenReturn(taskDebit(2L));
        when(quotaLedgerAllocationMapper.selectList(any(Wrapper.class))).thenReturn(List.of(taskAddonAllocation(99L, 2L)));
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAddonGrantMapper.selectById(99L)).thenReturn(original);
        boolean ledgerWrite = scenario.endsWith("Miss");
        if (ledgerWrite) {
            when(userAddonGrantMapper.updateById(original)).thenReturn(1);
            when(userAiQuotaMapper.updateById(quota)).thenReturn(1);
            if ("allocationMiss".equals(scenario)) {
                when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenAnswer(call -> {
                    ((QuotaLedgerEntity) call.getArgument(0)).setId(601L);
                    return 1;
                });
            }
        }

        assertThrows(IllegalStateException.class, () -> serviceWithResolvedNow(now).refund(501L, "failed"));
        if (!ledgerWrite) verify(quotaLedgerMapper, never()).insert(any(QuotaLedgerEntity.class));
        if (!ledgerWrite && !"conflict".equals(scenario)) verify(userAddonGrantMapper, never()).updateById(original);
        verify(userAddonGrantMapper, never()).insert(any(UserAddonGrantEntity.class));
    }

    private QuotaLedgerEntity taskDebit(long amount) {
        var consume = new QuotaLedgerEntity();
        consume.setId(501L);
        consume.setLedgerType("consume");
        consume.setSourceType("task");
        consume.setSourceId("701");
        consume.setClerkUserId("user_1");
        consume.setFeatureCode("task_create");
        consume.setAmount(-amount);
        return consume;
    }

    private QuotaLedgerAllocationEntity taskAddonAllocation(long grantId, long amount) {
        var allocation = new QuotaLedgerAllocationEntity();
        allocation.setPoolType("addon");
        allocation.setGrantId(grantId);
        allocation.setAmount(amount);
        return allocation;
    }

    @Test
    void refund_restoresOriginalAllocationsPrecisely() {
        QuotaLedgerEntity consumeLedger = new QuotaLedgerEntity();
        consumeLedger.setId(501L);
        consumeLedger.setClerkUserId("user_1");
        consumeLedger.setFeatureCode("task_create");
        consumeLedger.setLedgerType("consume");
        consumeLedger.setAmount(-5L);
        consumeLedger.setSourceType("verla_session");
        consumeLedger.setSourceId("session_1");

        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(11L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("task_create");
        quota.setFreeBalance(0L);
        quota.setPlanBalance(0L);
        quota.setPaidBalance(4L);
        quota.setVersion(1);

        UserAddonGrantEntity addonGrant = new UserAddonGrantEntity();
        addonGrant.setId(99L);
        addonGrant.setGrantType("addon");
        addonGrant.setStatus("active");
        addonGrant.setRemainingAmount(1L);
        addonGrant.setExpiresAt(LocalDateTime.now().plusDays(7));

        QuotaLedgerAllocationEntity freeAllocation = new QuotaLedgerAllocationEntity();
        freeAllocation.setPoolType("free");
        freeAllocation.setAmount(1L);
        QuotaLedgerAllocationEntity planAllocation = new QuotaLedgerAllocationEntity();
        planAllocation.setPoolType("plan");
        planAllocation.setAmount(2L);
        QuotaLedgerAllocationEntity addonAllocation = new QuotaLedgerAllocationEntity();
        addonAllocation.setPoolType("addon");
        addonAllocation.setGrantId(99L);
        addonAllocation.setAmount(2L);
        addonAllocation.setSourcePeriodEnd(addonGrant.getExpiresAt());

        when(quotaLedgerMapper.selectById(501L)).thenReturn(consumeLedger);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(quotaLedgerAllocationMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(freeAllocation, planAllocation, addonAllocation));
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectById(99L)).thenReturn(addonGrant);
        when(userAddonGrantMapper.updateById(any(UserAddonGrantEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        QuotaDomainServiceImpl service = new QuotaDomainServiceImpl(
                aiFeatureDefsMapper,
                aiFeaturePackageMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userAddonGrantMapper,
                quotaLedgerAllocationMapper,
                planQuotaService,
                addonGrantService,
                userSubscriptionMapper);

        service.refund(501L, "task_failed");

        ArgumentCaptor<UserAiQuotaEntity> quotaCaptor = ArgumentCaptor.forClass(UserAiQuotaEntity.class);
        verify(userAiQuotaMapper).updateById(quotaCaptor.capture());
        UserAiQuotaEntity updatedQuota = quotaCaptor.getValue();
        assertEquals(1L, updatedQuota.getFreeBalance());
        assertEquals(2L, updatedQuota.getPlanBalance());
        assertEquals(4L, updatedQuota.getPaidBalance());

        ArgumentCaptor<UserAddonGrantEntity> grantCaptor = ArgumentCaptor.forClass(UserAddonGrantEntity.class);
        verify(userAddonGrantMapper).updateById(grantCaptor.capture());
        assertEquals(3L, grantCaptor.getValue().getRemainingAmount());
        assertEquals("active", grantCaptor.getValue().getStatus());
    }

    @Test
    void refund_createsCompensationGrant_whenOriginalAddonExpired() {
        QuotaLedgerEntity consumeLedger = new QuotaLedgerEntity();
        consumeLedger.setId(502L);
        consumeLedger.setClerkUserId("user_1");
        consumeLedger.setFeatureCode("task_create");
        consumeLedger.setLedgerType("consume");
        consumeLedger.setAmount(-2L);
        consumeLedger.setSourceType("verla_session");
        consumeLedger.setSourceId("session_2");

        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(11L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("task_create");
        quota.setFreeBalance(0L);
        quota.setPlanBalance(0L);
        quota.setPaidBalance(0L);
        quota.setVersion(1);

        UserAddonGrantEntity expiredGrant = new UserAddonGrantEntity();
        expiredGrant.setId(199L);
        expiredGrant.setGrantType("addon");
        expiredGrant.setStatus("depleted");
        expiredGrant.setInitialAmount(3L);
        expiredGrant.setRemainingAmount(0L);
        expiredGrant.setExpiresAt(LocalDateTime.now().minusDays(2));

        UserAddonGrantEntity compensationBalanceGrant = new UserAddonGrantEntity();
        compensationBalanceGrant.setId(299L);
        compensationBalanceGrant.setGrantType("compensation");
        compensationBalanceGrant.setStatus("active");
        compensationBalanceGrant.setInitialAmount(2L);
        compensationBalanceGrant.setRemainingAmount(2L);
        compensationBalanceGrant.setExpiresAt(LocalDateTime.now().plusDays(30));

        QuotaLedgerAllocationEntity addonAllocation = new QuotaLedgerAllocationEntity();
        addonAllocation.setPoolType("addon");
        addonAllocation.setGrantId(199L);
        addonAllocation.setAmount(2L);
        addonAllocation.setSourcePeriodEnd(LocalDateTime.now().minusDays(2));

        when(quotaLedgerMapper.selectById(502L)).thenReturn(consumeLedger);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(quotaLedgerAllocationMapper.selectList(any(Wrapper.class))).thenReturn(List.of(addonAllocation));
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectById(199L)).thenReturn(expiredGrant);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of(compensationBalanceGrant));
        when(userAddonGrantMapper.updateById(any(UserAddonGrantEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.insert(any(UserAddonGrantEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenAnswer(invocation -> {
            QuotaLedgerEntity ledger = invocation.getArgument(0);
            if (ledger.getId() == null) {
                ledger.setId(801L);
            }
            return 1;
        });

        QuotaDomainServiceImpl service = new QuotaDomainServiceImpl(
                aiFeatureDefsMapper,
                aiFeaturePackageMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userAddonGrantMapper,
                quotaLedgerAllocationMapper,
                planQuotaService,
                addonGrantService,
                userSubscriptionMapper);

        service.refund(502L, "task_failed");

        ArgumentCaptor<UserAddonGrantEntity> grantCaptor = ArgumentCaptor.forClass(UserAddonGrantEntity.class);
        verify(userAddonGrantMapper).insert(grantCaptor.capture());
        UserAddonGrantEntity compensationGrant = grantCaptor.getValue();
        assertEquals("compensation", compensationGrant.getGrantType());
        assertEquals("active", compensationGrant.getStatus());
        assertEquals(2L, compensationGrant.getInitialAmount());
        assertEquals(2L, compensationGrant.getRemainingAmount());
        assertNotNull(compensationGrant.getExpiresAt());

        ArgumentCaptor<QuotaLedgerEntity> ledgerCaptor = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper, times(2)).insert(ledgerCaptor.capture());
        QuotaLedgerEntity compensationLedger = ledgerCaptor.getAllValues().stream()
                .filter(ledger -> "compensation_grant".equals(ledger.getLedgerType()))
                .findFirst()
                .orElseThrow();
        assertEquals(2L, compensationLedger.getAddonBalanceAfter());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"task_create", "note_infographic", "exam_prep_infographic",
            "ai_detection", "humanizer"})
    void refund_setsExactIdempotencyKey_onRefundLedger(String feature) {
        QuotaLedgerEntity consumeLedger = new QuotaLedgerEntity();
        consumeLedger.setId(5L);
        consumeLedger.setClerkUserId("user_1");
        consumeLedger.setFeatureCode(feature);
        consumeLedger.setLedgerType("consume");
        consumeLedger.setAmount(-1L);
        consumeLedger.setSourceType("verla_session");
        consumeLedger.setSourceId("session_5");
        consumeLedger.setBizContext("{\"from_free_amount\":1,\"from_plan_amount\":0,\"from_paid_amount\":0}");

        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(11L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode(feature);
        quota.setFreeBalance(0L);
        quota.setPlanBalance(0L);
        quota.setPaidBalance(0L);
        quota.setVersion(1);

        when(quotaLedgerMapper.selectById(5L)).thenReturn(consumeLedger);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null, new QuotaLedgerEntity());
        when(quotaLedgerAllocationMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenReturn(1);

        QuotaDomainServiceImpl service = new QuotaDomainServiceImpl(
                aiFeatureDefsMapper,
                aiFeaturePackageMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userAddonGrantMapper,
                quotaLedgerAllocationMapper,
                planQuotaService,
                addonGrantService,
                userSubscriptionMapper);

        service.refund(5L, "task_failed");
        service.refund(5L, "repeated_failure");
        verify(userAiQuotaMapper).updateById(any(UserAiQuotaEntity.class));

        ArgumentCaptor<QuotaLedgerEntity> ledgerCaptor = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper).insert(ledgerCaptor.capture());
        assertEquals(1L, ledgerCaptor.getValue().getFreeBalanceAfter());
        assertEquals(feature, ledgerCaptor.getValue().getFeatureCode());
        assertEquals("refund:5", ledgerCaptor.getValue().getIdempotencyKey());
    }

    @Test
    void consume_handlesActiveGrantWithoutExpiry() {
        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode("task_create");
        featureDef.setFeatureName("Assignment");
        featureDef.setQuotaUnit("count");
        featureDef.setFreeQuotaPeriod("monthly");
        featureDef.setFreeQuotaAmount(0L);
        featureDef.setIsActive(true);

        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(11L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("task_create");
        quota.setFreeBalance(0L);
        quota.setPlanBalance(0L);
        quota.setPaidBalance(0L);
        quota.setVersion(0);

        UserAddonGrantEntity expiringGrant = new UserAddonGrantEntity();
        expiringGrant.setId(100L);
        expiringGrant.setGrantType("addon");
        expiringGrant.setStatus("active");
        expiringGrant.setInitialAmount(1L);
        expiringGrant.setRemainingAmount(1L);
        expiringGrant.setExpiresAt(LocalDateTime.now().plusDays(1));

        UserAddonGrantEntity legacyGrant = new UserAddonGrantEntity();
        legacyGrant.setId(101L);
        legacyGrant.setGrantType("legacy_migration");
        legacyGrant.setStatus("active");
        legacyGrant.setInitialAmount(1L);
        legacyGrant.setRemainingAmount(1L);
        legacyGrant.setExpiresAt(null);

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of(legacyGrant, expiringGrant));
        when(userAddonGrantMapper.updateById(any(UserAddonGrantEntity.class))).thenReturn(1);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenAnswer(invocation -> {
            QuotaLedgerEntity ledger = invocation.getArgument(0);
            ledger.setId(611L);
            return 1;
        });
        when(quotaLedgerAllocationMapper.insert(any(QuotaLedgerAllocationEntity.class))).thenReturn(1);

        QuotaDomainServiceImpl service = new QuotaDomainServiceImpl(
                aiFeatureDefsMapper,
                aiFeaturePackageMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userAddonGrantMapper,
                quotaLedgerAllocationMapper,
                planQuotaService,
                addonGrantService,
                userSubscriptionMapper);

        ConsumeResult result = service.consume(
                "user_1",
                "task_create",
                1L,
                "verla_session",
                "session_legacy",
                Map.of());

        assertEquals(611L, result.ledgerId());
    }

    @Test
    void consume_throwsAndSkipsLedger_whenOptimisticUpdateLosesRace() throws Exception {
        stubActiveSubscription();
        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode("task_create");
        featureDef.setFeatureName("Assignment");
        featureDef.setQuotaUnit("count");
        featureDef.setFreeQuotaPeriod("monthly");
        featureDef.setFreeQuotaAmount(0L);
        featureDef.setIsActive(true);

        CountDownLatch bothSelected = new CountDownLatch(2);
        AtomicInteger selectCalls = new AtomicInteger();
        AtomicInteger updateCalls = new AtomicInteger();
        AtomicInteger ledgerInsertCalls = new AtomicInteger();

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenAnswer(invocation -> {
            if (selectCalls.incrementAndGet() <= 2) {
                bothSelected.countDown();
                bothSelected.await(2, TimeUnit.SECONDS);
            }
            UserAiQuotaEntity quota = new UserAiQuotaEntity();
            quota.setId(11L);
            quota.setClerkUserId("user_1");
            quota.setFeatureCode("task_create");
            quota.setFreeBalance(0L);
            quota.setPlanBalance(1L);
            quota.setPaidBalance(0L);
            quota.setVersion(0);
            return quota;
        });
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class)))
                .thenAnswer(invocation -> updateCalls.incrementAndGet() == 1 ? 1 : 0);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenAnswer(invocation -> {
            ledgerInsertCalls.incrementAndGet();
            QuotaLedgerEntity ledger = invocation.getArgument(0);
            ledger.setId(700L + ledgerInsertCalls.get());
            return 1;
        });

        QuotaDomainServiceImpl service = new QuotaDomainServiceImpl(
                aiFeatureDefsMapper,
                aiFeaturePackageMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userAddonGrantMapper,
                quotaLedgerAllocationMapper,
                planQuotaService,
                addonGrantService,
                userSubscriptionMapper);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Callable<Long> task = () -> service.consume(
                    "user_1",
                    "task_create",
                    1L,
                    "verla_session",
                    "session_1",
                    Map.of()).ledgerId();

            Future<Long> first = executor.submit(task);
            Future<Long> second = executor.submit(task);

            List<Long> successLedgerIds = new ArrayList<>();
            int failures = 0;
            for (Future<Long> future : List.of(first, second)) {
                try {
                    successLedgerIds.add(future.get(3, TimeUnit.SECONDS));
                } catch (ExecutionException ex) {
                    failures++;
                    assertEquals(IllegalStateException.class, ex.getCause().getClass());
                }
            }

            assertEquals(1, successLedgerIds.size());
            assertEquals(1, failures);
            assertEquals(1, ledgerInsertCalls.get());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void consume_throwsAndSkipsLedger_whenAddonGrantUpdateLosesRace() {
        stubActiveSubscription();
        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode("task_create");
        featureDef.setFeatureName("Assignment");
        featureDef.setQuotaUnit("count");
        featureDef.setFreeQuotaPeriod("monthly");
        featureDef.setFreeQuotaAmount(0L);
        featureDef.setIsActive(true);

        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(11L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("task_create");
        quota.setFreeBalance(0L);
        quota.setPlanBalance(0L);
        quota.setPaidBalance(0L);
        quota.setVersion(0);

        UserAddonGrantEntity addonGrant = new UserAddonGrantEntity();
        addonGrant.setId(99L);
        addonGrant.setGrantType("addon");
        addonGrant.setStatus("active");
        addonGrant.setInitialAmount(1L);
        addonGrant.setRemainingAmount(1L);
        addonGrant.setExpiresAt(LocalDateTime.now().plusDays(7));

        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(featureDef);
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(List.of(addonGrant));
        when(userAddonGrantMapper.updateById(any(UserAddonGrantEntity.class))).thenReturn(0);

        QuotaDomainServiceImpl service = new QuotaDomainServiceImpl(
                aiFeatureDefsMapper,
                aiFeaturePackageMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userAddonGrantMapper,
                quotaLedgerAllocationMapper,
                planQuotaService,
                addonGrantService,
                userSubscriptionMapper);

        assertThrows(IllegalStateException.class, () -> service.consume(
                "user_1",
                "task_create",
                1L,
                "verla_session",
                "session_1",
                Map.of()));

        verify(quotaLedgerMapper, never()).insert(any(QuotaLedgerEntity.class));
    }

    @Test
    void recordUsageLedgerStoresNegativeConsumeAndIsIdempotent() {
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        QuotaDomainServiceImpl service = service();

        Long ledgerId = service.recordUsageLedger(
                "user_sim",
                "simulation",
                1,
                "simulation_session",
                "42",
                Map.of("title", "Pendulum lab"),
                "simulation_session:42");

        ArgumentCaptor<QuotaLedgerEntity> ledgerCaptor =
                ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper).insert(ledgerCaptor.capture());
        QuotaLedgerEntity ledger = ledgerCaptor.getValue();
        assertEquals(-1L, ledger.getAmount());
        assertEquals("simulation", ledger.getFeatureCode());
        assertEquals("consume", ledger.getLedgerType());
        assertEquals("simulation_session", ledger.getSourceType());
        assertEquals("42", ledger.getSourceId());
        assertEquals("simulation_session:42", ledger.getIdempotencyKey());
        assertTrue(ledger.getBizContext().contains("Pendulum lab"));
        assertTrue(
                Math.abs(java.time.Duration.between(
                        ledger.getCreatedAt(), DateTimeFormats.now()).toMinutes()) <= 5,
                "ledger createdAt must use the Shanghai app clock");
        assertNull(ledgerId);

        QuotaLedgerEntity existing = new QuotaLedgerEntity();
        existing.setId(77L);
        when(quotaLedgerMapper.selectOne(any(Wrapper.class))).thenReturn(existing);
        assertEquals(77L, service.recordUsageLedger(
                "user_sim",
                "simulation",
                1,
                "simulation_session",
                "42",
                Map.of(),
                "simulation_session:42"));
        verify(quotaLedgerMapper, times(1)).insert(any(QuotaLedgerEntity.class));
    }

    private QuotaDomainServiceImpl service() {
        return new QuotaDomainServiceImpl(
                aiFeatureDefsMapper,
                aiFeaturePackageMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userAddonGrantMapper,
                quotaLedgerAllocationMapper,
                planQuotaService,
                addonGrantService,
                userSubscriptionMapper);
    }

    private void stubActiveSubscription() {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setClerkUserId("user_1");
        subscription.setStatus("active");
        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(subscription);
    }

    private QuotaDomainServiceImpl serviceWithResolvedNow(LocalDateTime resolvedNow) {
        return new QuotaDomainServiceImpl(
                aiFeatureDefsMapper,
                aiFeaturePackageMapper,
                userAiQuotaMapper,
                quotaLedgerMapper,
                userAddonGrantMapper,
                quotaLedgerAllocationMapper,
                planQuotaService,
                addonGrantService,
                userSubscriptionMapper) {
            @Override
            LocalDateTime resolveQuotaNow(String clerkUserId, LocalDateTime fallbackNow) {
                return resolvedNow;
            }
        };
    }

    private AiFeatureDefsEntity assignmentFeature() {
        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode("task_create");
        featureDef.setFeatureName("Assignment");
        featureDef.setQuotaUnit("count");
        featureDef.setFreeQuotaPeriod("monthly");
        featureDef.setFreeQuotaAmount(0L);
        featureDef.setIsActive(true);
        return featureDef;
    }

    private AiFeatureDefsEntity detectionFeature() {
        AiFeatureDefsEntity featureDef = new AiFeatureDefsEntity();
        featureDef.setFeatureCode("ai_detection");
        featureDef.setFeatureName("AI Detection");
        featureDef.setQuotaUnit("words");
        featureDef.setFreeQuotaPeriod("monthly");
        featureDef.setFreeQuotaAmount(0L);
        featureDef.setIsActive(true);
        return featureDef;
    }

    private UserAiQuotaEntity assignmentQuota(long freeBalance, long planBalance, long paidBalance) {
        UserAiQuotaEntity quota = new UserAiQuotaEntity();
        quota.setId(11L);
        quota.setClerkUserId("user_1");
        quota.setFeatureCode("task_create");
        quota.setFreeBalance(freeBalance);
        quota.setPlanBalance(planBalance);
        quota.setPaidBalance(paidBalance);
        quota.setVersion(0);
        return quota;
    }

    private UserAddonGrantEntity addonGrant(Long id, String status, long remainingAmount, LocalDateTime expiresAt) {
        UserAddonGrantEntity grant = new UserAddonGrantEntity();
        grant.setId(id);
        grant.setClerkUserId("user_1");
        grant.setFeatureCode("task_create");
        grant.setAddonCode("addon_assignment_3");
        grant.setGrantType("addon");
        grant.setStatus(status);
        grant.setInitialAmount(remainingAmount);
        grant.setRemainingAmount(remainingAmount);
        grant.setExpiresAt(expiresAt);
        return grant;
    }

    private void stubAssignmentConsume(
            UserAiQuotaEntity quota,
            List<UserAddonGrantEntity> addonGrants,
            long ledgerId) {
        when(aiFeatureDefsMapper.selectOne(any(Wrapper.class))).thenReturn(assignmentFeature());
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenReturn(addonGrants);
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenAnswer(invocation -> {
            QuotaLedgerEntity ledger = invocation.getArgument(0);
            ledger.setId(ledgerId);
            return 1;
        });
        when(quotaLedgerAllocationMapper.insert(any(QuotaLedgerAllocationEntity.class))).thenReturn(1);
    }

    private ConsumeResult consumeAssignment(QuotaDomainServiceImpl service, String sessionId) {
        return service.consume(
                "user_1",
                "task_create",
                1L,
                "verla_session",
                sessionId,
                Map.of());
    }

    private QuotaLedgerEntity captureOnlyLedger() {
        ArgumentCaptor<QuotaLedgerEntity> ledgerCaptor = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
        verify(quotaLedgerMapper).insert(ledgerCaptor.capture());
        return ledgerCaptor.getValue();
    }

    private List<QuotaLedgerAllocationEntity> captureAllocations(int count) {
        ArgumentCaptor<QuotaLedgerAllocationEntity> allocationCaptor =
                ArgumentCaptor.forClass(QuotaLedgerAllocationEntity.class);
        verify(quotaLedgerAllocationMapper, times(count)).insert(allocationCaptor.capture());
        return allocationCaptor.getAllValues();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"active","paused","disputed","refunded"})
    void independentExpiredPackShouldRespectFinancialHold(String state) {
        var now = DateTimeFormats.now();
        var grant = addonGrant(99L, state, 1L, now.minusMinutes(1));
        grant.setInitialAmount(3L);
        if ("paused".equals(state)) grant.setPausedAt(now.minusMinutes(5));
        if ("disputed".equals(state)) grant.setPreDisputeStatus("active");
        if ("refunded".equals(state)) {
            grant.setRemainingAmount(0L);
            grant.setReversedAmount(3L);
            grant.setQuotaDebtAmount(2L);
        }
        var allocation = taskAddonAllocation(99L, 2L);
        allocation.setSourcePeriodEnd(grant.getExpiresAt());
        var quota = assignmentQuota(0,0,0);
        var added = new ArrayList<UserAddonGrantEntity>();
        when(quotaLedgerMapper.selectById(501L)).thenReturn(taskDebit(2L));
        when(quotaLedgerAllocationMapper.selectList(any(Wrapper.class))).thenReturn(List.of(allocation));
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(quota)).thenReturn(1);
        when(userAddonGrantMapper.selectById(99L)).thenReturn(grant);
        when(userAddonGrantMapper.updateById(grant)).thenReturn(1);
        org.mockito.Mockito.lenient().when(userAddonGrantMapper.insert(any(UserAddonGrantEntity.class))).thenAnswer(c -> {
            UserAddonGrantEntity g=c.getArgument(0);g.setId(100L);added.add(g);return 1;});
        org.mockito.Mockito.lenient().when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenAnswer(c ->
                added.stream().filter(g -> "active".equals(g.getStatus()) && g.getExpiresAt().isAfter(now)).toList());
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenAnswer(c -> {
            QuotaLedgerEntity row=c.getArgument(0);row.setId(600L);return 1;});
        serviceWithResolvedNow(now).refund(501L,"task_failed");
        long usable=added.stream().filter(g -> "active".equals(g.getStatus()) && g.getExpiresAt().isAfter(now))
                .mapToLong(UserAddonGrantEntity::getRemainingAmount).sum();
        assertEquals("active".equals(state) ? 2L : 0L, usable,
                "Source " + state + " became " + grant.getStatus() + " and created spendable credit");
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void reviewAgainLateCashReversalAfterExpiry(boolean resumeBeforeTaskFailure) {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(
                new com.baomidou.mybatisplus.core.MybatisConfiguration(),"unit"),UserAddonGrantEntity.class);
        var now=DateTimeFormats.now();
        var original=addonGrant(99L,"paused",1L,now.minusMinutes(1));
        original.setPausedAt(now.minusMinutes(5));original.setInitialAmount(3L);original.setVersion(1);
        original.setSourceOrderId(7L);original.setStripePaymentIntentId("pi_orig");
        var allocation=taskAddonAllocation(99L,2L);allocation.setId(60L);allocation.setSourcePeriodEnd(original.getExpiresAt());
        var quota=assignmentQuota(0,0,0);var children=new ArrayList<UserAddonGrantEntity>();
        when(quotaLedgerMapper.selectById(501L)).thenReturn(taskDebit(2L));
        when(quotaLedgerAllocationMapper.selectList(any(Wrapper.class))).thenReturn(List.of(allocation));
        when(userAiQuotaMapper.selectOne(any(Wrapper.class))).thenReturn(quota);
        when(userAiQuotaMapper.updateById(quota)).thenReturn(1);
        when(userAddonGrantMapper.selectById(99L)).thenReturn(original);
        when(userAddonGrantMapper.selectOne(any(Wrapper.class))).thenReturn(original);
        when(userAddonGrantMapper.updateById(any(UserAddonGrantEntity.class))).thenReturn(1);
        when(userAddonGrantMapper.update(any(UserAddonGrantEntity.class),any(Wrapper.class))).thenReturn(1);
        when(userAddonGrantMapper.insert(any(UserAddonGrantEntity.class))).thenAnswer(c->{
            UserAddonGrantEntity g=c.getArgument(0);g.setId(100L);children.add(g);return 1;});
        when(userAddonGrantMapper.selectList(any(Wrapper.class))).thenAnswer(c->{
            var q=(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<?>)c.getArgument(0);
            String sql=q.getSqlSegment();
            if(sql.contains("migration_key")) return children.stream().filter(g->Long.valueOf(7).equals(g.getSourceOrderId())
                && g.getMigrationKey()!=null&&g.getMigrationKey().startsWith("task-return:99:")).toList();
            if(q.getParamNameValuePairs().values().contains("paused"))return List.of(original);
            return children.stream().filter(g->"active".equals(g.getStatus())).toList();
        });
        when(quotaLedgerMapper.insert(any(QuotaLedgerEntity.class))).thenAnswer(c->{
            QuotaLedgerEntity row=c.getArgument(0);row.setId(600L);return 1;});
        org.mockito.Mockito.lenient().when(quotaLedgerAllocationMapper.insert(any(QuotaLedgerAllocationEntity.class))).thenReturn(1);
        var cash=new AddonGrantServiceImpl(null,userAddonGrantMapper,quotaLedgerMapper,userSubscriptionMapper);
        Runnable resume=()->cash.resumeEligibleAt("user_1","sub_new","payment:resume",java.time.Instant.now());
        if(resumeBeforeTaskFailure)resume.run();
        serviceWithResolvedNow(now).refund(501L,"task_failed");
        if(!resumeBeforeTaskFailure)resume.run();
        assertEquals("expired",original.getStatus());assertEquals(1,children.size());
        cash.adjustForRefund("pi_orig","refund_full",1200,1200);
        assertEquals("refunded",original.getStatus());
        assertEquals(0L,children.stream().filter(g->"active".equals(g.getStatus()))
            .mapToLong(UserAddonGrantEntity::getRemainingAmount).sum(),"Unspent compensation survived full refund");
    }

}
