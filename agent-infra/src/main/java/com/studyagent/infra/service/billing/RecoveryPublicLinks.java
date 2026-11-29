package com.studyagent.infra.service.billing;

import com.studyagent.infra.entity.SubscriptionPaymentRecoveryEntity;
import com.studyagent.infra.mapper.SubscriptionPaymentRecoveryMapper;
import com.studyagent.service.domain.billing.BillingDomainException;
import java.util.Objects;
import java.util.UUID;

/** Public references identify a record; authenticated ownership is still required. */
final class RecoveryPublicLinks {
    private final SubscriptionPaymentRecoveryMapper mapper;
    RecoveryPublicLinks(SubscriptionPaymentRecoveryMapper mapper) { this.mapper=mapper; }

    static String newReference() { return "pr_"+UUID.randomUUID().toString().replace("-",""); }
    private static boolean valid(String value) { return value!=null && value.matches("pr_[0-9a-f]{32}"); }

    String emailUrl(SubscriptionPaymentRecoveryEntity root,String frontendUrl) {
        if(root.getPublicReference()==null) {
            var candidate=newReference();
            if(mapper.assignPublicReferenceIfAbsent(root.getId(),candidate)==1)root.setPublicReference(candidate);
            else {
                var saved=mapper.selectById(root.getId());
                if(saved==null || !valid(saved.getPublicReference()))throw new IllegalStateException("Recovery public reference unavailable");
                root.setPublicReference(saved.getPublicReference());
            }
        }
        if(!valid(root.getPublicReference()))throw new IllegalStateException("Invalid recovery public reference");
        return frontendUrl.replaceAll("/+$","")+"/billing/recovery/"+root.getPublicReference();
    }

    SubscriptionPaymentRecoveryEntity owned(String user,String reference) {
        if(user==null || user.isBlank() || !valid(reference))throw unavailable();
        var row=mapper.selectByPublicReferenceAndUser(reference,user);
        if(row==null || row.getOwnerRecoveryId()!=null || !Objects.equals(user,row.getClerkUserId())
                || !Objects.equals(reference,row.getPublicReference()))throw unavailable();
        return row;
    }
    private static BillingDomainException unavailable() { return new BillingDomainException("BILLING_RECORD_NOT_FOUND","Recovery link unavailable"); }
}
