package com.studyagent.infra.service.billing;

import lombok.Builder;
import lombok.Value;

import java.time.LocalDateTime;

@Value
@Builder(toBuilder = true)
public class UpgradeChargeQuote {
    int amountCents;
    String chargeType;
    int remainingAnnualMonthsExcludingCurrent;
    String pricingFormula;
    int currentNetPaidCents;
    int carriedCreditCents;
    String sourceInvoiceId;
    int snapshotVersion;
    String sourceType;
    String sourceOrderNo;
    String sourcePaymentIntentId;
    String subscriptionLatestInvoiceId;
    LocalDateTime oldPeriodStart;
    LocalDateTime oldPeriodEnd;
    String oldPeriodTimeZone;
    int creditCents;
    String switchStrategy;
}
