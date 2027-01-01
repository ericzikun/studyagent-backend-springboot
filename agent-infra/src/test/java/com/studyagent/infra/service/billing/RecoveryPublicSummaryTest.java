package com.studyagent.infra.service.billing;

import com.studyagent.infra.entity.*;
import com.studyagent.infra.mapper.*;
import com.studyagent.service.domain.billing.*;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecoveryPublicSummaryTest {
    private static final String REF="pr_0123456789abcdef0123456789abcdef";
    private final SubscriptionPaymentRecoveryMapper roots=mock(SubscriptionPaymentRecoveryMapper.class);
    private final UserSubscriptionMapper users=mock(UserSubscriptionMapper.class);
    private final SubscriptionRecoveryStripeGateway stripe=mock(SubscriptionRecoveryStripeGateway.class);
    private final SubscriptionRecoveryActionMapper actions=mock(SubscriptionRecoveryActionMapper.class);
    private final SubscriptionRecoveryReplacementMapper replacements=mock(SubscriptionRecoveryReplacementMapper.class);
    private final PaymentRecoveryAccessService access=mock(PaymentRecoveryAccessService.class);
    private final SubscriptionPaymentRecoveryService service=new SubscriptionPaymentRecoveryService(users,roots,actions,replacements,null,null,stripe,new PaymentRecoveryProperties(),access,mock(PlatformTransactionManager.class));

    @Test void historicalPaidLinkDoesNotSelectANewerUnpaidRecoveryOrCreatePayment() {
        var root=root();root.setStatus("PAID");root.setAmountPaidMinor(2299L);root.setAmountRemainingMinor(0L);
        var current=new PaymentRecoverySummary("24","OPEN_AUTO",true,"pro","pro_monthly",4599L,0L,4599L,"sgd",null,null,null,List.of("pay_open_invoice"),"NONE","NONE",null);
        when(access.resolve("owner",null)).thenReturn(new PaymentRecoveryAccess(true,false,null,null,current));
        var summary=service.summaryByPublicReference("owner",REF);
        assertEquals("23",summary.recoveryId());assertEquals("PAID",summary.state());assertEquals(0L,summary.amountRemainingMinor());assertEquals(List.of(),summary.allowedActions());
        verifyNoInteractions(stripe,actions,replacements);
    }
    @Test void closedLinkRemainsReadOnlyEvenWhenAnotherSubscriptionIsCurrent() {
        var root=root();root.setStatus("EXPIRED");root.setStripeInvoiceStatus("void");root.setAmountPaidMinor(0L);root.setAmountRemainingMinor(2299L);
        when(access.resolve("owner",null)).thenReturn(PaymentRecoveryAccess.none());
        var summary=service.summaryByPublicReference("owner",REF);
        assertEquals("void",summary.invoiceStatus());
        assertEquals(2299L,summary.amountRemainingMinor());
        assertEquals("EXPIRED",summary.state());assertFalse(summary.locked());assertEquals(List.of(),summary.allowedActions());
        verifyNoInteractions(stripe,actions,replacements);
    }
    @Test void currentOwnedLinkUsesTheExistingServerActionPolicy() {
        root();var current=new PaymentRecoverySummary("23","OPEN_MANUAL",true,"basic","basic_monthly",2299L,0L,2299L,"sgd",null,null,null,List.of("update_payment_method","pay_open_invoice"),"NONE","NONE",null);
        when(access.resolve("owner",null)).thenReturn(new PaymentRecoveryAccess(true,false,null,null,current));
        assertSame(current,service.summaryByPublicReference("owner",REF));
        verifyNoInteractions(stripe,actions,replacements);
    }
    private SubscriptionPaymentRecoveryEntity root() {
        var root=new SubscriptionPaymentRecoveryEntity();root.setId(23L);root.setPublicReference(REF);root.setClerkUserId("owner");root.setDisplayTier("basic");root.setPlanCode("basic_monthly");root.setCurrency("sgd");root.setAmountDueMinor(2299L);
        when(roots.selectByPublicReferenceAndUser(REF,"owner")).thenReturn(root);when(roots.selectById(23L)).thenReturn(root);return root;
    }
}
