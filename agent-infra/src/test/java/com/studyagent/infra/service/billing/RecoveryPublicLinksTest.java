package com.studyagent.infra.service.billing;

import com.studyagent.infra.entity.SubscriptionPaymentRecoveryEntity;
import com.studyagent.infra.mapper.SubscriptionPaymentRecoveryMapper;
import com.studyagent.service.domain.billing.BillingDomainException;
import org.junit.jupiter.api.Test;
import java.util.HashSet;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RecoveryPublicLinksTest {
    private static final String REFERENCE="pr_0123456789abcdef0123456789abcdef";
    private final SubscriptionPaymentRecoveryMapper mapper=mock(SubscriptionPaymentRecoveryMapper.class);
    private final RecoveryPublicLinks links=new RecoveryPublicLinks(mapper);

    @Test void generatedReferencesAreRandomAndUseThePublicFormat() {
        var values=new HashSet<String>();
        for(int n=0;n<100;n++) {
            var reference=RecoveryPublicLinks.newReference();
            assertTrue(reference.matches("pr_[0-9a-f]{32}"));
            assertTrue(values.add(reference));
        }
    }
    @Test void existingReferenceIsStableAndDoesNotWrite() {
        var root=root();root.setPublicReference(REFERENCE);
        assertEquals("https://test.verla.io/billing/recovery/"+REFERENCE,links.emailUrl(root,"https://test.verla.io/"));
        verifyNoInteractions(mapper);
    }
    @Test void legacyRowGetsAPersistedReferenceBeforeItsNewMailIsFrozen() {
        var root=root();when(mapper.assignPublicReferenceIfAbsent(eq(23L),anyString())).thenReturn(1);
        var url=links.emailUrl(root,"https://test.verla.io");
        assertEquals("https://test.verla.io/billing/recovery/"+root.getPublicReference(),url);
        verify(mapper).assignPublicReferenceIfAbsent(23L,root.getPublicReference());
        assertFalse(url.contains("payment_recovery_id="));
    }
    @Test void concurrentAssignmentUsesTheWinnerRatherThanAnotherMailLink() {
        var root=root();var saved=root();saved.setPublicReference(REFERENCE);
        when(mapper.assignPublicReferenceIfAbsent(eq(23L),anyString())).thenReturn(0);
        when(mapper.selectById(23L)).thenReturn(saved);
        assertEquals("https://test.verla.io/billing/recovery/"+REFERENCE,links.emailUrl(root,"https://test.verla.io"));
        assertEquals(REFERENCE,root.getPublicReference());
    }
    @Test void unresolvedAssignmentDoesNotInventAnUnusableLink() {
        assertThrows(IllegalStateException.class,()->links.emailUrl(root(),"https://test.verla.io"));
    }
    @Test void referenceLookupIsScopedToTheAuthenticatedOwner() {
        var root=root();root.setPublicReference(REFERENCE);
        when(mapper.selectByPublicReferenceAndUser(REFERENCE,"owner")).thenReturn(root);
        assertSame(root,links.owned("owner",REFERENCE));
        verify(mapper).selectByPublicReferenceAndUser(REFERENCE,"owner");
    }
    @Test void missingAndForeignLinksHaveTheSameFailure() {
        var error=assertThrows(BillingDomainException.class,()->links.owned("other",REFERENCE));
        assertEquals("BILLING_RECORD_NOT_FOUND",error.getCode());
    }
    @Test void numericOrMalformedLinksAreRejectedBeforeLookingUpAnything() {
        for(var value:new String[]{"23","pr_23","../../23",REFERENCE.toUpperCase()})
            assertEquals("BILLING_RECORD_NOT_FOUND",assertThrows(BillingDomainException.class,()->links.owned("owner",value)).getCode());
        verifyNoInteractions(mapper);
    }
    private SubscriptionPaymentRecoveryEntity root() {
        var root=new SubscriptionPaymentRecoveryEntity();root.setId(23L);root.setClerkUserId("owner");return root;
    }
}
