package com.studyagent.infra.service.billing;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class PaymentRecoveryPropertiesTest {
    private final Instant cutoff=Instant.parse("2026-11-11T00:00:00Z");
    private final RecoveryCaseKey pro=new RecoveryCaseKey("formal","pro_monthly","month",1,"NO_SCHEDULE","RENEW");
    private PaymentRecoveryProperties bindScope(String scope,String ids) {
        var source=new org.springframework.boot.context.properties.source.MapConfigurationPropertySource(java.util.Map.of(
                "billing.payment-recovery.accept-new","true",
                "billing.payment-recovery.accept-invoices-created-after",cutoff.toString(),
                "billing.payment-recovery.user-scope",scope,
                "billing.payment-recovery.allowed-user-ids",ids,
                "billing.payment-recovery.verified-cohorts",pro.value()));
        return new org.springframework.boot.context.properties.bind.Binder(source)
                .bind("billing.payment-recovery",org.springframework.boot.context.properties.bind.Bindable.of(PaymentRecoveryProperties.class)).get();
    }
    @Test void allScopeAdmitsExistingAndFutureUsersWithoutMaintainingAList() {
        var p=bindScope("ALL","");
        assertTrue(p.getAllowedUserIds().isEmpty());
        assertTrue(p.admits("existing_user",pro,cutoff,cutoff));
        assertTrue(p.admits("future_user_not_in_configuration",pro,cutoff,cutoff));
        p.setAllowedUserIds(Set.of("someone_else"));
        assertTrue(p.admits("future_user_not_in_configuration",pro,cutoff,cutoff));
    }
    @Test void allowlistScopeNeverTreatsAnEmptyListOrStarAsAllUsers() {
        var p=bindScope("ALLOWLIST","");
        assertFalse(p.admits("user",pro,cutoff,cutoff));
        p.setAllowedUserIds(Set.of("*"));
        assertFalse(p.admits("user",pro,cutoff,cutoff));
        p.setAllowedUserIds(Set.of("user"));
        assertTrue(p.admits("user",pro,cutoff,cutoff));
        assertFalse(p.admits("another_user",pro,cutoff,cutoff));
    }
    @Test void allScopeStillRequiresTheExactVerifiedContractAndBothCutoffs() {
        var p=bindScope("ALL","");
        assertTrue(p.admits("user",pro,cutoff,cutoff));
        assertFalse(p.admits("user",new RecoveryCaseKey("formal","basic_monthly","month",1,"NO_SCHEDULE","RENEW"),cutoff,cutoff));
        assertFalse(p.admits("user",new RecoveryCaseKey("formal","pro_monthly","month",1,"NO_SCHEDULE","PERIOD_END"),cutoff,cutoff));
        assertFalse(p.admits("user",pro,cutoff.minusSeconds(1),cutoff));
        assertFalse(p.admits("user",pro,cutoff,cutoff.minusSeconds(1)));
        assertFalse(p.admits("user",pro,null,cutoff));
        assertFalse(p.admits("user",pro,cutoff,null));
        assertFalse(p.admits(null,pro,cutoff,cutoff));
        assertFalse(p.admits(" ",pro,cutoff,cutoff));
        assertFalse(p.admits("",pro,cutoff,cutoff));
        p.setVerifiedCohorts(Set.of());assertFalse(p.admits("user",pro,cutoff,cutoff));
        p.setVerifiedCohorts(Set.of(pro.value()));p.setAcceptInvoicesCreatedAfter(null);
        assertFalse(p.admits("user",pro,cutoff,cutoff));
        p.setAcceptInvoicesCreatedAfter(cutoff);p.setAcceptNew(false);
        assertFalse(p.admits("user",pro,cutoff,cutoff));
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"*","EVERYONE","ALL_USERS"})
    void invalidUserScopeCannotSilentlyEnableAllUsers(String mode) {
        assertThrows(org.springframework.boot.context.properties.bind.BindException.class,()->bindScope(mode,""));
    }
    @Test void returningToAllowlistRestrictsNewUsersAgain() {
        var p=bindScope("ALL","");
        assertTrue(p.admits("user",pro,cutoff,cutoff));
        var source=new org.springframework.boot.context.properties.source.MapConfigurationPropertySource(java.util.Map.of(
                "billing.payment-recovery.user-scope","ALLOWLIST"));
        new org.springframework.boot.context.properties.bind.Binder(source).bind("billing.payment-recovery",
                org.springframework.boot.context.properties.bind.Bindable.ofInstance(p));
        assertFalse(p.admits("user",pro,cutoff,cutoff));
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void applicationYamlBindsTheDeploymentVariableAndPreservesTestClockScope(boolean allUsers) throws Exception {
        var directory=java.nio.file.Path.of("").toAbsolutePath();
        while(directory!=null && !java.nio.file.Files.isRegularFile(directory.resolve("agent-start/src/main/resources/application.yml")))directory=directory.getParent();
        assertNotNull(directory,"Application YAML must be tested from the actual checkout");
        var environment=new org.springframework.mock.env.MockEnvironment()
                .withProperty("BILLING_PAYMENT_RECOVERY_ACCEPT_NEW","true")
                .withProperty("BILLING_PAYMENT_RECOVERY_CREATED_AFTER",cutoff.toString())
                .withProperty("BILLING_PAYMENT_RECOVERY_ALLOWED_USER_IDS","")
                .withProperty("BILLING_PAYMENT_RECOVERY_VERIFIED_COHORTS",pro.value())
                .withProperty("BILLING_PAYMENT_RECOVERY_TEST_CLOCK_ALLOWED_USER_IDS","user_test_operator");
        if(allUsers)environment.setProperty("BILLING_PAYMENT_RECOVERY_USER_SCOPE","ALL");
        for(var source:new org.springframework.boot.env.YamlPropertySourceLoader().load("application",
                new org.springframework.core.io.FileSystemResource(directory.resolve("agent-start/src/main/resources/application.yml")))) {
            environment.getPropertySources().addLast(source);
        }
        var binder=org.springframework.boot.context.properties.bind.Binder.get(environment);
        var p=binder.bind("billing.payment-recovery",org.springframework.boot.context.properties.bind.Bindable.of(PaymentRecoveryProperties.class)).get();
        assertEquals(allUsers?PaymentRecoveryProperties.UserScope.ALL:PaymentRecoveryProperties.UserScope.ALLOWLIST,p.getUserScope());
        assertEquals(allUsers,p.admits("user_not_in_configuration",pro,cutoff,cutoff));
        assertFalse(p.isAutomaticPayEnabled());assertFalse(p.isEmailEnabled());
        var clock=binder.bind("billing.payment-recovery.test-clock",org.springframework.boot.context.properties.bind.Bindable.of(RecoveryTestClockProperties.class)).get();
        assertEquals(Set.of("user_test_operator"),clock.getAllowedUserIds());
        assertFalse(clock.isEnabled());
    }
    @Test void nullScopeCannotRemoveTheExplicitAdmissionMode() {
        var p=bindScope("ALL","");
        assertThrows(IllegalArgumentException.class,()->p.setUserScope(null));
        assertEquals(PaymentRecoveryProperties.UserScope.ALL,p.getUserScope());
    }
    @Test void allIndependentAdmissionGatesMustPass() {
        var p=new PaymentRecoveryProperties();
        assertFalse(p.admits("user",pro,cutoff,cutoff));
        p.setAcceptNew(true);p.setAcceptInvoicesCreatedAfter(cutoff);
        assertFalse(p.admits("user",pro,cutoff,cutoff));
        p.setAllowedUserIds(Set.of("user"));assertFalse(p.admits("user",pro,cutoff,cutoff));
        p.setVerifiedCohorts(Set.of(pro.value()));assertTrue(p.admits("user",pro,cutoff,cutoff));
        assertFalse(p.admits("other",pro,cutoff,cutoff));
        assertFalse(p.admits("user",pro,cutoff.minusSeconds(1),cutoff));
        assertFalse(p.admits("user",pro,cutoff,cutoff.minusSeconds(1)));
        assertFalse(p.admits("user",pro,null,cutoff));
        assertFalse(p.admits("user",pro,cutoff,null));
    }
    @Test void invalidConfigCannotSilentlyTurnIntoBroadCohort() {
        var p=new PaymentRecoveryProperties();
        assertThrows(IllegalArgumentException.class,()->p.setVerifiedCohorts(Set.of("formal_monthly")));
        assertThrows(IllegalArgumentException.class,()->p.setVerifiedCohorts(Set.of("*")));
        assertTrue(p.getVerifiedCohorts().isEmpty());
    }
    @Test void wideningUserListDoesNotAdmitDifferentPlanOrCancellation() {
        var p=new PaymentRecoveryProperties();p.setAcceptNew(true);p.setAcceptInvoicesCreatedAfter(cutoff);
        p.setAllowedUserIds(Set.of("user","new_user"));p.setVerifiedCohorts(Set.of(pro.value()));
        assertFalse(p.admits("new_user",new RecoveryCaseKey("formal","basic_monthly","month",1,"NO_SCHEDULE","RENEW"),cutoff,cutoff));
        assertFalse(p.admits("new_user",new RecoveryCaseKey("formal","pro_monthly","month",1,"NO_SCHEDULE","PERIOD_END"),cutoff,cutoff));
    }
    @Test void emptyEnvironmentPlaceholdersBindWithoutEnablingAnything() {
        var source=new org.springframework.boot.context.properties.source.MapConfigurationPropertySource(java.util.Map.of(
                "billing.payment-recovery.accept-new","false",
                "billing.payment-recovery.accept-invoices-created-after","2099-01-01T00:00:00Z",
                "billing.payment-recovery.allowed-user-ids","",
                "billing.payment-recovery.verified-cohorts","",
                "billing.payment-recovery.email-from","",
                "billing.payment-recovery.portal-method-only-configuration-id","",
                "billing.payment-recovery.review-assignee",""));
        var bound=new org.springframework.boot.context.properties.bind.Binder(source)
                .bind("billing.payment-recovery",org.springframework.boot.context.properties.bind.Bindable.of(PaymentRecoveryProperties.class));
        assertTrue(bound.isBound());
        var p=bound.get();
        assertTrue(p.getAllowedUserIds().isEmpty());
        assertTrue(p.getVerifiedCohorts().isEmpty());
        assertEquals("",p.getEmailFrom());
        assertFalse(p.admits("user",pro,cutoff,cutoff));
    }
    @Test void failClosedCutoffKeepsEverythingOutEvenWhenAcceptNewIsSet() {
        var p=new PaymentRecoveryProperties();
        p.setAcceptNew(true);
        p.setAcceptInvoicesCreatedAfter(Instant.parse("2099-01-01T00:00:00Z"));
        p.setAllowedUserIds(Set.of("user"));
        p.setVerifiedCohorts(Set.of(pro.value()));
        assertFalse(p.admits("user",pro,Instant.parse("2026-11-17T00:00:00Z"),Instant.parse("2026-11-17T00:00:00Z")));
    }
}
