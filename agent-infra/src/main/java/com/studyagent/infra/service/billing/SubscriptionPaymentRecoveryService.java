package com.studyagent.infra.service.billing;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.google.gson.*;
import com.stripe.model.*;
import com.stripe.model.checkout.Session;
import com.stripe.net.ApiResource;
import com.stripe.param.checkout.SessionCreateParams;
import com.studyagent.common.datetime.DateTimeFormats;
import com.studyagent.infra.entity.*;
import com.studyagent.infra.mapper.*;
import com.studyagent.service.domain.billing.*;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.*;
import java.util.*;
import java.util.function.BiFunction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Coordinates durable recovery facts. Network reads precede short user/recovery/action/quota transactions. */
@Service
@RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class SubscriptionPaymentRecoveryService {
    @org.springframework.beans.factory.annotation.Autowired private SubscriptionContractMutationCoordinator contractMutations;
    @Autowired private ObjectProvider<BillingDomainServiceImpl> membership;
    @Autowired private RenewalCancellationTasks renewalTasks;
    @Autowired private CheckoutCreationGuard checkoutGuard;
    private final UserSubscriptionMapper users;
    private final SubscriptionPaymentRecoveryMapper recoveries;
    private final SubscriptionRecoveryActionMapper actions;
    private final SubscriptionRecoveryReplacementMapper replacements;
    private final SubscriptionPlanMapper plans;
    private final RechargeOrderMapper orders;
    @Autowired private StripeWebhookEventMapper upgradeEvents;
    private final SubscriptionRecoveryStripeGateway stripe;
    private final PaymentRecoveryProperties config;
    private final PaymentRecoveryAccessService access;
    private final PlatformTransactionManager transactionManager;
    @Autowired private ObjectProvider<BillingQuotaGateway> quotaProvider;
    @Autowired private ZonePricingSelectionService zonePricing;
    @Autowired private StudyPassMapper passes;
    @Autowired private com.studyagent.common.analytics.AnalyticsService analytics;
    @Autowired private ObjectProvider<BillingRobotNotifyGateway> internalNotifications;
    @Autowired private com.studyagent.infra.notification.BillingPaymentRecoveryEmailSender emailSender;
    @Value("${notification.email.frontend-url:https://verla.io}") private String frontendUrl;
    private static final Gson JSON=new Gson();
    private final ThreadLocal<java.util.function.Consumer<StripeObject>> immediateResponse=new ThreadLocal<>();
    private static final Set<String> CLOSED=Set.of("EXPIRED","CANCELED","SWITCHED");
    private static final Set<String> INVOICE_EVENTS=Set.of("invoice.payment_failed","invoice.payment_action_required","invoice.paid","invoice.payment_succeeded","invoice_payment.paid","invoice.finalized","invoice.voided","invoice.marked_uncollectible");
    public record ReplacementReservation(long recoveryId,long replacementId,long actionId,String orderNo,Instant expiresAt){}
    /** Read-only preflight for the isolated TEST operator; ordinary admission remains unchanged. */
    public String requireTestClockAdmission(String userId,String invoiceId){
        var snapshot=stripe.readInvoice(invoiceId);var user=users.selectByUser(userId);
        if(user==null||snapshot.subscription()==null||!Objects.equals(user.getStripeSubscriptionId(),snapshot.subscription().getId())
                ||!Objects.equals(user.getStripeCustomerId(),snapshot.invoice().getCustomer()))throw incomplete(invoiceId);
        Contract contract=contract(snapshot,admissionSource(snapshot,user),trialSignal(snapshot,user));
        if(contract==null||!config.admits(userId,RecoveryCaseKey.parse(contract.caseKey()),epoch(snapshot.invoice().getCreated()),Instant.now()))
            throw new IllegalStateException("RECOVERY_TEST_CLOCK_CASE_NOT_ADMITTED");
        return contract.caseKey();
    }
    private record CancellationTarget(String subscriptionId,String status){}
    private record SourceProvenance(String source,Map<String,Object> evidence){}
    private record SourceInvoice(Invoice invoice,InvoiceLineItem line,SubscriptionPlanEntity plan){}
    private record Contract(SubscriptionPlanEntity plan,String source,String priceId,String interval,int count,String caseKey,
                            RecoveryContractClassifier.Result classification,String json){}

    public boolean tryProcessEvent(Event event){
        JsonObject object=eventObject(event);
        String type=event.getType();
        String passTarget=type.startsWith("checkout.session.")||type.startsWith("customer.subscription.")?string(object,"id")
                :type.startsWith("subscription_schedule.")?Objects.toString(string(object,"subscription"),string(object,"released_subscription")):null;
        if(passTarget!=null && routeSupersededStudyPass(passTarget,null))return true;
        if(INVOICE_EVENTS.contains(type)){
            String invoiceId="invoice_payment.paid".equals(type)?string(object,"invoice"):string(object,"id");
            if(invoiceId==null)throw new IllegalStateException("RECOVERY_ADMISSION_INCOMPLETE_EVIDENCE:"+event.getId());
            var owned=recoveries.selectByInvoice(invoiceId);
            if(owned!=null){applyInvoice(owned,stripe.readInvoice(invoiceId),event);return true;}
            String subscriptionId=string(object,"subscription");
            // Newer webhook envelopes omit the legacy root subscription field. Resolve the native
            // header before choosing a handler, including before a SHIFT invoice is registered.
            if(subscriptionId==null && ("invoice_payment.paid".equals(type)||!object.has("subscription")||object.has("parent"))){var header=stripe.readInvoiceHeader(invoiceId);if(header==null)throw incomplete(invoiceId);subscriptionId=header.getSubscription();}
            if(subscriptionId!=null && routeSupersededStudyPass(subscriptionId,Set.of("invoice.paid","invoice.payment_succeeded","invoice_payment.paid").contains(type)?invoiceId:null))return true;
            if(routeReplacementInvoice(subscriptionId,invoiceId,object,event))return true;
            var user=subscriptionId==null?null:users.selectByStripeSubscriptionId(subscriptionId);
            var current=user==null||user.getPaymentRecoveryId()==null?null:recoveries.selectById(user.getPaymentRecoveryId());
            SubscriptionPaymentRecoveryEntity previousPaid=null;
            SubscriptionRecoveryStripeGateway.Snapshot nextCycle=null;
            if(current!=null&&current.getAccountClosedAt()==null&&current.getOwnerRecoveryId()==null){
                var snapshot=stripe.readInvoice(invoiceId);
                if("PAID".equals(current.getStatus())){
                    if(isTechnicalInvoice(current,invoiceId))return true;
                    if(hasPendingShift(current)||awaitsShiftInvoiceRegistration(current,invoiceId))throw new IllegalStateException("RECOVERY_TECHNICAL_INVOICE_PENDING:"+invoiceId);
                    Instant start=firstPeriodStart(snapshot);
                    if(start==null||current.getEntitlementEndAt()==null||start.isBefore(instant(current.getEntitlementEndAt())))
                        return adoptChild(current,snapshot,event);
                    if(!genuineNextCycle(current,snapshot))return adoptChild(current,snapshot,event);
                    previousPaid=current;nextCycle=snapshot;
                    if(isPaid(snapshot))return leaveToLegacy(previousPaid,nextCycle);
                    // Finalization is not settlement. Keep the reservation until the payment
                    // outcome is known, without attaching the next bill to the old debt.
                    if("subscription_update".equals(snapshot.invoice().getBillingReason())
                            && !Set.of("invoice.payment_failed","invoice.payment_action_required").contains(type))return true;
                }else return adoptChild(current,snapshot,event);
            }
            if(!config.isAcceptNew()||!Set.of("invoice.payment_failed","invoice.payment_action_required").contains(type))return leaveToLegacy(previousPaid,nextCycle);
            if(config.getAcceptInvoicesCreatedAfter()==null || !config.hasAllowedUsers() || config.getVerifiedCohorts().isEmpty()
                    || user!=null && !config.allowsUser(user.getClerkUserId()))return leaveToLegacy(previousPaid,nextCycle);
            if(event.getCreated()==null)throw incomplete(invoiceId);
            if(epoch(event.getCreated()).isBefore(config.getAcceptInvoicesCreatedAfter()))return leaveToLegacy(previousPaid,nextCycle);
            Long invoiceCreated=nextCycle==null?object.has("created") && !object.get("created").isJsonNull()?object.get("created").getAsLong():null:nextCycle.invoice().getCreated();
            if(invoiceCreated==null){var header=stripe.readInvoiceHeader(invoiceId);if(header==null || header.getCreated()==null)throw incomplete(invoiceId);invoiceCreated=header.getCreated();}
            if(epoch(invoiceCreated).isBefore(config.getAcceptInvoicesCreatedAfter()))return leaveToLegacy(previousPaid,nextCycle);
            var snapshot=nextCycle==null?stripe.readInvoice(invoiceId):nextCycle;
            if(snapshot.subscription()==null){if(snapshot.invoice().getSubscription()!=null)throw incomplete(snapshot.invoice().getId());return false;}
            if(isPaid(snapshot))return false;
            if(user==null)user=users.selectByStripeSubscriptionId(snapshot.subscription().getId());
            if(user==null||!config.allowsUser(user.getClerkUserId()))return leaveToLegacy(previousPaid,snapshot);
            boolean scheduled=previousPaid!=null && "subscription_update".equals(snapshot.invoice().getBillingReason());
            var source=scheduled?new SourceProvenance("formal",Map.of("kind","verified_deferred_change",
                    "previous_recovery",previousPaid.getId(),"invoice",invoiceId)):admissionSource(snapshot,user);
            Contract contract=contract(snapshot,source,trialSignal(snapshot,user));
            if(contract==null||!config.admits(user.getClerkUserId(),RecoveryCaseKey.parse(contract.caseKey()),
                    epoch(snapshot.invoice().getCreated()),epoch(event.getCreated())))return leaveToLegacy(previousPaid,snapshot);
            var firstFailure=stripe.readFirstFailure(snapshot,event);
            if(firstFailure==null || firstFailure.occurredAt()==null)throw new IllegalStateException("RECOVERY_FIRST_FAILURE_HISTORY_UNKNOWN:"+snapshot.invoice().getId());
            takeOver(user,snapshot,event,contract,firstFailure);return true;
        }
        if(type.startsWith("checkout.session.")){
            String orderNo=metadata(object,"order_no");
            var replacement=orderNo==null?replacements.selectBySession(string(object,"id")):replacements.selectByOrder(orderNo);
            if(replacement!=null){reconcileReplacement(replacement,event);return true;}
            if("subscription_replacement".equals(metadata(object,"purchase_type")))throw incomplete(string(object,"id"));
            return false;
        }
        if(type.startsWith("customer.subscription.")){
            String orderNo=metadata(object,"order_no");
            if("subscription_replacement".equals(metadata(object,"purchase_type"))){
                var replacement=orderNo==null?null:replacements.selectByOrder(orderNo);
                if(replacement==null)throw incomplete(string(object,"id"));
                if (!"PAID".equals(replacement.getState())) {
                    deferPaidReplacementUpdate(replacement, object, type);
                    return true;
                }
                if (!Objects.equals(replacement.getNewSubscriptionId(), string(object, "id"))) throw incomplete(orderNo);
                return false;
            }
            var root=latestRoot(string(object,"id"));
            if(root==null)return false;
            if("PAID".equals(root.getStatus())){
                var user=users.selectByUser(root.getClerkUserId());
                if(user==null)throw incomplete(root.getStripeInvoiceId());
                if(!currentRecovery(user,root)){
                    // Only the same subscription with a released pointer may resume legacy synchronization.
                    return user.getPaymentRecoveryId()!=null || !Objects.equals(user.getStripeSubscriptionId(),root.getStripeSubscriptionId());
                }
            }
            if("customer.subscription.trial_will_end".equals(type)&&"PAID".equals(root.getStatus()))return true;
            applyInvoice(root,stripe.readInvoice(root.getStripeInvoiceId()),event);return true;
        }
        if(type.startsWith("subscription_schedule.")){
            var root=latestRoot(string(object,"subscription"));
            if(root==null)root=latestRoot(string(object,"released_subscription"));
            if(root==null){var targets=actions.selectByTarget(string(object,"id"));if(!targets.isEmpty())root=recoveries.selectById(targets.get(0).getRecoveryId());}
            if (root == null) return false;
            if ("PAID".equals(root.getStatus())) {
                var user = users.selectByUser(root.getClerkUserId());
                if (user == null || !Objects.equals(root.getClerkUserId(), user.getClerkUserId())) {
                    throw incomplete(root.getStripeInvoiceId());
                }
                if (!currentRecovery(user, root)) {
                    // A target action alone does not establish ownership of a new schedule.
                    // Only the original member and contract with a released pointer can resume normal sync.
                    String attached = string(object, "subscription");
                    String released = string(object, "released_subscription");
                    if (user.getPaymentRecoveryId() != null || (attached == null && released == null)
                            || !Objects.equals(user.getStripeSubscriptionId(), root.getStripeSubscriptionId())) return true;
                    if ((attached != null && !attached.equals(root.getStripeSubscriptionId()))
                            || (released != null && !released.equals(root.getStripeSubscriptionId()))
                            || root.getStripeCustomerId() == null || root.getStripeCustomerId().isBlank()
                            || !root.getStripeCustomerId().equals(user.getStripeCustomerId())
                            || !root.getStripeCustomerId().equals(string(object, "customer"))) {
                        throw incomplete(root.getStripeInvoiceId());
                    }
                    return false;
                }
            }
            reconcile(root.getId());
            return true;
        }
        // A credit note is not a payment or refund. Never use it to applyPaid,
        // adopt a child invoice or replace an existing recovery review.
        if (type.startsWith("credit_note.")) {
            String invoiceId = string(object, "invoice");
            if (invoiceId != null && recoveries.selectByInvoice(invoiceId) != null)
                throw new FinancialReviewRequiredException("Verify credit note for recovery invoice " + invoiceId);
            return false;
        }
        if (type.startsWith("charge.dispute.") && !Set.of("charge.dispute.created","charge.dispute.closed",
                "charge.dispute.funds_withdrawn","charge.dispute.funds_reinstated").contains(type))
            throw new FinancialReviewRequiredException("Unsupported recovery dispute event " + event.getId());
        if(type.startsWith("charge.")||type.startsWith("refund."))return processFinancialEvent(event,object);
        if("customer.updated".equals(type)){
            var targets=recoveries.selectOpenByCustomer(string(object,"id"));
            for(var root:targets)requestReconcile(root.getId());return !targets.isEmpty();
        }
        return false;
    }
    private void deferPaidReplacementUpdate(SubscriptionRecoveryReplacementEntity replacement,
                                            JsonObject object, String type) {
        // The authoritative payment read may predate a change to the new contract.
        // Preserve that event for normal locked subscription sync after the switch.
        // A cancellation/deletion can also race the original paid snapshot.
        if (!("customer.subscription.updated".equals(type) || "customer.subscription.deleted".equals(type))
                || !Set.of("CREATING", "OPEN", "UNKNOWN", "PROCESSING").contains(replacement.getState())) return;
        var root = recoveries.selectById(replacement.getRecoveryId());
        if (root == null) throw incomplete(replacement.getOrderNo());
        var page = replacement.getCheckoutSessionId() == null
                ? stripe.findCheckout(root.getStripeCustomerId(), replacement.getOrderNo())
                : stripe.readCheckout(replacement.getCheckoutSessionId());
        if (page == null) throw incomplete(replacement.getOrderNo());
        verifySessionBinding(replacement, page);
        if ("unpaid".equals(page.getPaymentStatus())) return;
        if (!"paid".equals(page.getPaymentStatus()) || !Objects.equals(page.getSubscription(), string(object, "id"))
                || !Objects.equals(page.getCustomer(), root.getStripeCustomerId())
                || page.getMetadata() == null || !replacement.getOrderNo().equals(page.getMetadata().get("order_no"))) {
            throw incomplete(replacement.getOrderNo());
        }
        throw new IllegalStateException("REPLACEMENT_SUBSCRIPTION_SYNC_PENDING:" + page.getSubscription());
    }

    private boolean routeSupersededStudyPass(String targetId,String paidInvoiceId) {
        var targets=actions.selectStudyPassTargets(targetId);if(targets.isEmpty())return false;
        if(targets.stream().map(SubscriptionRecoveryActionEntity::getRecoveryId).distinct().count()!=1)throw incomplete(targetId);
        var action=targets.get(0);var root=recoveries.selectById(action.getRecoveryId());if(root==null)throw incomplete(targetId);
        // This adapter only reads Stripe and persists target-specific child intents; it never writes Stripe directly.
        executeApplicationAction(action,root);
        if(paidInvoiceId!=null){var payment=stripe.readInvoice(paidInvoiceId);locked(root.getId(),(u,r)->{recordSupersededPassReceipt(r,action,null,payment);recoveries.updateById(r);return null;});}
        return true;
    }
    private boolean genuineNextCycle(SubscriptionPaymentRecoveryEntity previous,SubscriptionRecoveryStripeGateway.Snapshot s) {
        Instant end=instant(previous.getEntitlementEndAt());Instant start=firstPeriodStart(s);Instant created=epoch(s.invoice().getCreated());
        return end!=null && start!=null && created!=null && !start.isBefore(end) && !created.isBefore(end)
                && Objects.equals(previous.getStripeSubscriptionId(),s.invoice().getSubscription())
                && Objects.equals(previous.getStripeCustomerId(),s.invoice().getCustomer())
                && ("subscription_cycle".equals(s.invoice().getBillingReason())
                    || ("subscription_update".equals(s.invoice().getBillingReason())
                    && scheduledBill(users.selectByUser(previous.getClerkUserId()),previous,s,s.invoice(),s.lines(),end.getEpochSecond(),false)));
    }
    private boolean leaveToLegacy(SubscriptionPaymentRecoveryEntity previous,SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        if(previous!=null){
            if(snapshot==null || !genuineNextCycle(previous,snapshot))throw incomplete(previous.getStripeInvoiceId());
            locked(previous.getId(),(u,r)->{
                if(!"PAID".equals(r.getStatus()) || !"GRANTED".equals(r.getGrantState()) || hasPendingShift(r))throw incomplete(snapshot.invoice().getId());
                if(Objects.equals(u.getPaymentRecoveryId(),r.getId()) && Objects.equals(u.getStripeSubscriptionId(),r.getStripeSubscriptionId())){
                    if("subscription_update".equals(snapshot.invoice().getBillingReason())
                            && !scheduledBill(u,r,snapshot,snapshot.invoice(),snapshot.lines(),instant(r.getEntitlementEndAt()).getEpochSecond(),false))
                        throw incomplete(snapshot.invoice().getId());
                    detachPaidCycle(u, r);
                }
                return null;
            });
        }
        return false;
    }
    private void takeOver(UserSubscriptionEntity before,SubscriptionRecoveryStripeGateway.Snapshot snapshot,Event event,Contract contract,SubscriptionRecoveryStripeGateway.FirstFailure proof){
        var failedCharge=failureCharge(snapshot,event);
        new TransactionTemplate(transactionManager).executeWithoutResult(t->{
            var user=users.selectByUserForUpdate(before.getClerkUserId());
            if(user==null||!Objects.equals(user.getStripeSubscriptionId(),snapshot.subscription().getId())||!Objects.equals(user.getVersion(),before.getVersion()))throw incomplete(snapshot.invoice().getId());
            if(contractMutations!=null && contractMutations.inFlight(snapshot.subscription().getId(),true))throw new IllegalStateException("RECOVERY_CONTRACT_MUTATION_PENDING:"+snapshot.subscription().getId());
            if(recoveries.selectByInvoice(snapshot.invoice().getId())!=null)return;
            var existing=user.getPaymentRecoveryId()==null?null:recoveries.selectForUpdate(user.getPaymentRecoveryId());
            if("verified_deferred_change".equals(string(JsonParser.parseString(contract.json()).getAsJsonObject()
                    .getAsJsonObject("source_provenance"),"kind"))
                    && (existing==null || !Objects.equals(existing.getId(),before.getPaymentRecoveryId())
                    || !"PAID".equals(existing.getStatus()) || existing.getEntitlementEndAt()==null
                    || !scheduledBill(user,existing,snapshot,snapshot.invoice(),snapshot.lines(),
                            instant(existing.getEntitlementEndAt()).getEpochSecond(),false)))throw incomplete(snapshot.invoice().getId());
            if(existing!=null&&!"PAID".equals(existing.getStatus())&&existing.getAccountClosedAt()==null){insertChild(existing,snapshot,event);return;}
            Instant failed=proof.occurredAt();
            var firstEvidence=new LinkedHashMap<String,Object>();firstEvidence.put("event_id",proof.eventId());firstEvidence.put("charge_id",proof.chargeId());
            firstEvidence.put("observed_event_id",event.getId());firstEvidence.put("observed_event_created",event.getCreated());firstEvidence.put("observed_charge_id",snapshot.charge()==null?null:snapshot.charge().getId());
            firstEvidence.put("selected_at",failed.getEpochSecond());firstEvidence.put("selected_source",proof.source());
            var saved=JsonParser.parseString(contract.json()).getAsJsonObject();saved.add("first_failure_evidence",JSON.toJsonTree(firstEvidence));
            var root=new SubscriptionPaymentRecoveryEntity();root.setPublicReference(RecoveryPublicLinks.newReference());fillInvoice(root,snapshot);
            root.setClerkUserId(user.getClerkUserId());root.setPlanCode(contract.plan().getPlanCode());root.setDisplayTier(contract.plan().getTier());
            root.setBillingInterval(contract.interval());root.setIntervalCount(contract.count());root.setContractSnapshot(JSON.toJson(saved));
            root.setFirstFailedAt(local(failed));root.setDeadlineAt(local(SubscriptionRecoveryPolicy.deadline(failed)));
            root.setStatus("open".equals(snapshot.invoice().getStatus())&&automatic(snapshot)&&!"invoice.payment_action_required".equals(event.getType())?"OPEN_AUTO":"OPEN_MANUAL");root.setProtectionState("PENDING");root.setGrantState("NONE");root.setAnchorSyncState("NONE");
            root.setReviewState("NONE");root.setRefundState("NONE");root.setDisputeState("NONE");root.setRefundedAmountMinor(0L);root.setVersion(0);
            setFailure(root,snapshot,event);root.setCreatedAt(DateTimeFormats.now());root.setUpdatedAt(DateTimeFormats.now());root.setNextReconcileAt(DateTimeFormats.now());
            recoveries.insert(root);
            user.setPaymentRecoveryId(root.getId());user.setGraceEndAt(null);mergeUserStripeFacts(user,root,snapshot);saveRecoveryUser(user);
            if(existing!=null && "PAID".equals(existing.getStatus())){existing.setNextReconcileAt(null);recoveries.updateById(existing);}
            protect(root,snapshot);
            if("OPEN_AUTO".equals(root.getStatus()))for(int slot=1;slot<=4;slot++){
                Instant scheduled=SubscriptionRecoveryPolicy.retryAt(failed,slot);
                var retry=addAction(root,"RETRY_PAY","recovery:"+root.getStripeInvoiceId()+":retry:"+slot,root.getStripeInvoiceId(),SubscriptionRecoveryStripeGateway.retryParams(),slot,scheduled);
                if(!scheduled.isAfter(proof.businessObservedAt()==null?snapshot.businessNow():proof.businessObservedAt())){retry.setStatus("SKIPPED");retry.setSkipReason("SKIPPED_LATE_ADMISSION");actions.updateById(retry);}
            }
            failureActions(root,snapshot,event,null,failedCharge);
        });
    }
    private Contract contract(SubscriptionRecoveryStripeGateway.Snapshot snapshot,SourceProvenance provenance){
        return contract(snapshot,provenance,trialSignal(snapshot,null));
    }
    private Contract contract(SubscriptionRecoveryStripeGateway.Snapshot snapshot,SourceProvenance provenance,boolean hasTrialSignal){
        if(snapshot.subscription()==null || snapshot.lines()==null||snapshot.lines().isEmpty())throw incomplete(snapshot.invoice().getId());
        var lines=snapshot.lines().stream().filter(l->!Boolean.TRUE.equals(l.getProration())).toList();
        if(lines.size()!=1||!"subscription".equals(lines.get(0).getType())||lines.get(0).getPrice()==null||lines.get(0).getPrice().getRecurring()==null){return null;}
        var line=lines.get(0);var price=line.getPrice();
        if(line.getSubscription()!=null&&!snapshot.subscription().getId().equals(line.getSubscription()))throw incomplete(line.getId());
        var plan=planForPrice(price.getId());if(plan==null||!Set.of("basic","plus","pro").contains(plan.getTier())||IntroTrialPlans.isIntroTrialPlanCode(plan.getPlanCode())){return null;}
        String source=provenance==null?"formal":provenance.source();
        if(provenance==null&&snapshot.schedule()!=null&&snapshot.schedule().getCurrentPhase()!=null&&line.getPeriod()!=null
                &&Objects.equals(snapshot.schedule().getCurrentPhase().getStartDate(),line.getPeriod().getStart())){
            for(var phase:snapshot.schedule().getPhases()==null?List.<SubscriptionSchedule.Phase>of():snapshot.schedule().getPhases()){
                if(Objects.equals(phase.getEndDate(),line.getPeriod().getStart())&&phase.getItems()!=null&&phase.getItems().size()==1){
                    var intro=planForPrice(phase.getItems().get(0).getPrice());
                    if(intro!=null&&(IntroTrialPlans.isBasicIntroTrialPlanCode(intro.getPlanCode())||IntroTrialPlans.isProSubscriptionTrialPlanCode(intro.getPlanCode())))source=intro.getPlanCode();
                }
            }
        }
        if(provenance==null && "formal".equals(source) && hasTrialSignal){
            boolean laterPhase=snapshot.schedule()!=null && snapshot.schedule().getCurrentPhase()!=null && line.getPeriod()!=null
                    && snapshot.schedule().getCurrentPhase().getStartDate()!=null && line.getPeriod().getStart()!=null
                    && line.getPeriod().getStart()>snapshot.schedule().getCurrentPhase().getStartDate();
            if(!laterPhase)throw new IllegalStateException("RECOVERY_TRIAL_SOURCE_UNKNOWN:"+snapshot.invoice().getId());
        }
        boolean scheduled="subscription_update".equals(snapshot.invoice().getBillingReason()) && provenance!=null
                && "verified_deferred_change".equals(provenance.evidence().get("kind"))
                && Objects.equals(snapshot.invoice().getId(),provenance.evidence().get("invoice"));
        if(!"subscription_cycle".equals(snapshot.invoice().getBillingReason()) && "formal".equals(source) && !scheduled)return null;
        var classified=RecoveryContractClassifier.classify(snapshot.subscription(),snapshot.schedule(),true,price.getId(),line.getQuantity());
        if("UNKNOWN".equals(classified.scheduleClass()))throw new IllegalStateException("RECOVERY_ADMISSION_UNKNOWN_SCHEDULE:"+snapshot.subscription().getId());
        if(!Set.of("NO_SCHEDULE","EQUIVALENT_SCHEDULE").contains(classified.scheduleClass())){return null;}
        int count=Math.toIntExact(price.getRecurring().getIntervalCount());String interval=price.getRecurring().getInterval();
        RecoveryCaseKey key;
        try{key=new RecoveryCaseKey(source,plan.getPlanCode(),interval,count,classified.scheduleClass(),classified.cancelMode());}
        catch(IllegalArgumentException e){return null;}
        Map<String,Object> admission=new LinkedHashMap<>();admission.put("sourceKey",source);admission.put("targetPlanCode",plan.getPlanCode());admission.put("interval",interval);admission.put("intervalCount",count);
        admission.put("caseKey",key.value());admission.put("silentCleanupVerified",config.getVerifiedCohorts().contains(key.value()));admission.put("scheduleClass",classified.scheduleClass());admission.put("cancelMode",classified.cancelMode());admission.put("contractHash",classified.contractHash());
        admission.put("scheduleContract",JsonParser.parseString(classified.contractJson()));admission.put("checkedAt",Instant.now().toString());
        Map<String,Object> saved=new LinkedHashMap<>();saved.put("recovery_admission",admission);saved.put("price_id",price.getId());saved.put("subscription_item_id",line.getSubscriptionItem());
        if(provenance!=null)saved.put("source_provenance",provenance.evidence());
        saved.put("line_id",line.getId());saved.put("period_start",line.getPeriod()==null?null:line.getPeriod().getStart());saved.put("period_end",line.getPeriod()==null?null:line.getPeriod().getEnd());saved.put("quantity",line.getQuantity());
        saved.put("invoice_amount_due",snapshot.invoice().getAmountDue());saved.put("invoice_total",snapshot.invoice().getTotal());saved.put("currency",snapshot.invoice().getCurrency());
        if(zonePricing!=null){var binding=zonePricing.registryBinding(price.getId());if(binding.isPresent()){
            if(!Objects.equals(binding.get().skuCode(),plan.getPlanCode()) || !"subscription_plan".equals(binding.get().skuKind()))throw incomplete(snapshot.invoice().getId());
            saved.put("pricing_zone",binding.get().zoneCode());saved.put("price_version",binding.get().priceVersion());saved.put("pricing_binding_source","original_price_registry");
        }}
        var details=snapshot.invoice().getSubscriptionDetails();String country=details!=null && details.getMetadata()!=null?details.getMetadata().get("pricing_country"):null;
        if(country==null && snapshot.invoice().getMetadata()!=null)country=snapshot.invoice().getMetadata().get("pricing_country");saved.put("pricing_country",country);
        saved.put("unit_amount",price.getUnitAmount());saved.put("discounts",line.getDiscountAmounts());saved.put("taxes",line.getTaxAmounts());
        return new Contract(plan,source,price.getId(),interval,count,key.value(),classified,JSON.toJson(saved));
    }
    private static boolean trialSignal(SubscriptionRecoveryStripeGateway.Snapshot snapshot,UserSubscriptionEntity user) {
        var metadata=snapshot.subscription()==null?null:snapshot.subscription().getMetadata();
        return metadata!=null && (IntroTrialPlans.PURCHASE_TYPE_INTRO_TRIAL.equals(metadata.get("purchase_type")) || IntroTrialPlans.isIntroTrialPlanCode(metadata.get("plan_code")))
                || user!=null && (IntroTrialPlans.isIntroTrialPlanCode(user.getPlanCode()) || IntroTrialPlans.PHASE_INTRO.equals(user.getSubscriptionPhase()));
    }
    private SourceProvenance admittedSource(SubscriptionPaymentRecoveryEntity root) {
        if(root.getContractSnapshot()==null)return null;
        var original=JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject();String source=string(original.getAsJsonObject("recovery_admission"),"sourceKey");
        var proof=original.getAsJsonObject("source_provenance");
        if("formal".equals(source) && "verified_deferred_change".equals(string(proof,"kind"))
                && Objects.equals(root.getStripeInvoiceId(),string(proof,"invoice")))
            return new SourceProvenance(source,Map.of("kind","verified_deferred_change","invoice",root.getStripeInvoiceId()));
        return source==null?null:new SourceProvenance(source,Map.of("kind","previously_admitted_source","source",source));
    }
    private SourceProvenance admissionSource(SubscriptionRecoveryStripeGateway.Snapshot snapshot,UserSubscriptionEntity user) {
        if(snapshot.subscription().getSchedule()!=null || !trialSignal(snapshot,user) || snapshot.lines()==null || snapshot.lines().size()!=1)return null;
        var line=snapshot.lines().get(0);var price=line.getPrice();
        if(price==null || price.getRecurring()==null || !Set.of("month","year").contains(price.getRecurring().getInterval()))return null;
        if(line.getPeriod()==null || line.getPeriod().getStart()==null)throw incomplete(snapshot.invoice().getId());
        Long boundary=null;String source=null;SubscriptionSchedule original=null;
        for(var schedule:stripe.listSubscriptionSchedules(snapshot.invoice().getCustomer(),snapshot.subscription().getId())){
            if(!Objects.equals(snapshot.invoice().getCustomer(),schedule.getCustomer()) || schedule.getPhases()==null)continue;
            var phases=schedule.getPhases();
            for(int index=1;index<phases.size();index++){
                var prior=phases.get(index-1);var next=phases.get(index);
                if(prior.getEndDate()==null || !Objects.equals(prior.getEndDate(),next.getStartDate()) || prior.getItems()==null || prior.getItems().size()!=1 || next.getItems()==null || next.getItems().size()!=1)continue;
                var intro=planForPrice(prior.getItems().get(0).getPrice());var formal=planForPrice(next.getItems().get(0).getPrice());
                if(intro==null || !IntroTrialPlans.isIntroTrialPlanCode(intro.getPlanCode()) || IntroTrialPlans.isOneTimeProTrialPlanCode(intro.getPlanCode()) || formal==null || IntroTrialPlans.isIntroTrialPlanCode(formal.getPlanCode()))continue;
                long start=next.getStartDate();Long ended="released".equals(schedule.getStatus())?schedule.getReleasedAt():"completed".equals(schedule.getStatus())?schedule.getCompletedAt():"canceled".equals(schedule.getStatus())?schedule.getCanceledAt():null;
                if(ended==null || ended<start)continue;
                if(boundary!=null && (!Objects.equals(boundary,start) || !Objects.equals(source,intro.getPlanCode())))throw new IllegalStateException("RECOVERY_TRIAL_SOURCE_AMBIGUOUS:"+snapshot.invoice().getId());
                boundary=start;source=intro.getPlanCode();original=schedule;
            }
        }
        if(boundary==null)return invoiceHistorySource(snapshot,user);
        if(line.getPeriod().getStart()<boundary)throw new IllegalStateException("RECOVERY_TRIAL_SOURCE_UNKNOWN:"+snapshot.invoice().getId());
        String actualSource=Objects.equals(line.getPeriod().getStart(),boundary)?source:"formal";
        var evidence=new LinkedHashMap<String,Object>();evidence.put("kind","historical_schedule");evidence.put("schedule",JsonParser.parseString(original.toJson()));evidence.put("first_formal_period_start",boundary);evidence.put("original_trial_source",source);evidence.put("source",actualSource);
        return new SourceProvenance(actualSource,evidence);
    }
    private SourceProvenance invoiceHistorySource(SubscriptionRecoveryStripeGateway.Snapshot current, UserSubscriptionEntity user){
        String unknown="RECOVERY_TRIAL_SOURCE_UNKNOWN:"+current.invoice().getId();
        var history=new ArrayList<>(stripe.listInvoices(current.subscription().getId()));
        if(history.stream().noneMatch(i->Objects.equals(i.getId(),current.invoice().getId())))history.add(current.invoice());
        var facts=new ArrayList<SourceInvoice>();
        for(var listed:history){
            boolean target=Objects.equals(listed.getId(),current.invoice().getId());
            Invoice invoice=target?current.invoice():listed;
            // The TEST operator checks the upcoming cycle before finalizing it.
            // No draft can serve as historical payment evidence.
            if ("draft".equals(invoice.getStatus()) && !(target
                    && "subscription_cycle".equals(invoice.getBillingReason())
                    && Boolean.FALSE.equals(invoice.getLivemode())
                    && Boolean.FALSE.equals(current.subscription().getLivemode())
                    && current.subscription().getTestClock()!=null)) continue;
            List<InvoiceLineItem> lines;
            if(target)lines=current.lines();
            else if(listed.getLines()!=null && Boolean.FALSE.equals(listed.getLines().getHasMore()))lines=listed.getLines().getData();
            else{var complete=stripe.readInvoice(listed.getId());if(complete==null)throw new IllegalStateException(unknown);invoice=complete.invoice();lines=complete.lines();}
            if(!Objects.equals(current.invoice().getCustomer(),invoice.getCustomer()) || !Objects.equals(current.subscription().getId(),invoice.getSubscription()))throw new IllegalStateException(unknown);
            if(lines==null || invoice.getCurrency()==null)throw new IllegalStateException(unknown);
            if(lines.stream().noneMatch(l->"subscription".equals(l.getType())))continue;
            if(lines.size()!=1)throw new IllegalStateException(unknown);
            var line=lines.get(0);
            if(Boolean.TRUE.equals(line.getProration()) || line.getPrice()==null || line.getPrice().getRecurring()==null || line.getPeriod()==null || line.getPeriod().getStart()==null || line.getPeriod().getEnd()==null
                    || line.getPeriod().getStart()>=line.getPeriod().getEnd() || line.getQuantity()==null || line.getQuantity()<=0
                    || line.getSubscription()!=null && !Objects.equals(invoice.getSubscription(),line.getSubscription()))throw new IllegalStateException(unknown);
            var plan=planForPrice(line.getPrice().getId());if(plan==null)throw new IllegalStateException(unknown);facts.add(new SourceInvoice(invoice,line,plan));
        }
        var formals=facts.stream().filter(f->!IntroTrialPlans.isIntroTrialPlanCode(f.plan().getPlanCode()) && Set.of("basic","plus","pro").contains(f.plan().getTier())
                && Set.of("month","year").contains(f.line().getPrice().getRecurring().getInterval())).toList();
        Long boundary=formals.stream().map(f->f.line().getPeriod().getStart()).min(Long::compareTo).orElse(null);
        if(boundary==null || boundary>current.businessNow().getEpochSecond() || current.lines().get(0).getPeriod().getStart()<boundary)throw new IllegalStateException(unknown);
        if(formals.stream().filter(f->Objects.equals(boundary,f.line().getPeriod().getStart())).map(f->f.plan().getPlanCode()).distinct().count()!=1)throw new IllegalStateException("RECOVERY_TRIAL_SOURCE_AMBIGUOUS:"+current.invoice().getId());
        SourceInvoice prior=null,first=null;String source=null;
        for(var formal:formals){
            if(!Objects.equals(boundary,formal.line().getPeriod().getStart()))continue;
            for(var trial:facts){
                var recurring=trial.line().getPrice().getRecurring();
                if(!IntroTrialPlans.isIntroTrialPlanCode(trial.plan().getPlanCode()) || IntroTrialPlans.isOneTimeProTrialPlanCode(trial.plan().getPlanCode())
                        || !"paid".equals(trial.invoice().getStatus()) || trial.invoice().getAmountPaid()==null || trial.invoice().getAmountPaid()<=0 || !Boolean.FALSE.equals(trial.invoice().getPaidOutOfBand())
                        || !"week".equals(recurring.getInterval()) || !Long.valueOf(1).equals(recurring.getIntervalCount())
                        || !Objects.equals(boundary,trial.line().getPeriod().getEnd()) || !Objects.equals(trial.line().getQuantity(),formal.line().getQuantity())
                        || !Objects.equals(trial.plan().getTier(),formal.plan().getTier()) || !Objects.equals(trial.invoice().getCurrency(),formal.invoice().getCurrency()))continue;
                String original=current.subscription().getMetadata()==null?null:current.subscription().getMetadata().get("plan_code");
                if(IntroTrialPlans.isIntroTrialPlanCode(original) && !Objects.equals(original,trial.plan().getPlanCode()))throw new IllegalStateException("RECOVERY_TRIAL_SOURCE_AMBIGUOUS:"+current.invoice().getId());
                if(source!=null && (!Objects.equals(source,trial.plan().getPlanCode()) || !Objects.equals(first.plan().getPlanCode(),formal.plan().getPlanCode())))throw new IllegalStateException("RECOVERY_TRIAL_SOURCE_AMBIGUOUS:"+current.invoice().getId());
                prior=trial;first=formal;source=trial.plan().getPlanCode();
            }
        }
        if(source==null)return manualTrialUpgradeSource(current,user,facts,formals,boundary);
        boolean firstPeriod=Objects.equals(boundary,current.lines().get(0).getPeriod().getStart());
        var target=planForPrice(current.lines().get(0).getPrice().getId());
        if(firstPeriod && (target==null || !Objects.equals(target.getPlanCode(),first.plan().getPlanCode())))throw new IllegalStateException("RECOVERY_TRIAL_SOURCE_AMBIGUOUS:"+current.invoice().getId());
        String actual=firstPeriod?source:"formal";
        var evidence=new LinkedHashMap<String,Object>();evidence.put("kind","historical_invoice_pair");evidence.put("trial_invoice",sourceInvoiceProof(prior));evidence.put("first_formal_invoice",sourceInvoiceProof(first));
        evidence.put("first_formal_period_start",boundary);evidence.put("original_trial_source",source);evidence.put("source",actual);return new SourceProvenance(actual,evidence);
    }
    // Early conversion is paid through a separate Checkout. Its zero invoice proves
    // the period transition only; the completed order and captured charge prove payment.
    private SourceProvenance manualTrialUpgradeSource(SubscriptionRecoveryStripeGateway.Snapshot current,
            UserSubscriptionEntity user, List<SourceInvoice> facts, List<SourceInvoice> formals, long boundary) {
        var invoice = current.invoice();
        var unknown = new IllegalStateException("RECOVERY_TRIAL_SOURCE_UNKNOWN:" + invoice.getId());
        if (user == null || user.getClerkUserId() == null || invoice.getCustomer() == null
                || invoice.getSubscription() == null || !"subscription_cycle".equals(invoice.getBillingReason())
                || !current.subscription().getId().equals(user.getStripeSubscriptionId())
                || !invoice.getCustomer().equals(current.subscription().getCustomer())
                || !invoice.getCustomer().equals(user.getStripeCustomerId())) throw unknown;
        var trials = facts.stream().filter(f -> IntroTrialPlans.isIntroTrialPlanCode(f.plan().getPlanCode())).toList();
        if (trials.size() != 1 || facts.size() != formals.size() + 1) throw unknown;
        var trial = trials.get(0);
        var trialCode = trial.plan().getPlanCode();
        var recurring = trial.line().getPrice().getRecurring();
        var period = trial.line().getPeriod();
        if (IntroTrialPlans.isOneTimeProTrialPlanCode(trialCode)
                || !"subscription_create".equals(trial.invoice().getBillingReason())
                || !paidNormally(trial.invoice()) || !"week".equals(recurring.getInterval())
                || !Long.valueOf(1).equals(recurring.getIntervalCount())
                || period.getStart() >= boundary || boundary >= period.getEnd()
                || !invoice.getCurrency().equals(trial.invoice().getCurrency())) throw unknown;
        var metadata = current.subscription().getMetadata();
        String original = metadata == null ? null : metadata.get("plan_code");
        if (IntroTrialPlans.isIntroTrialPlanCode(original) && !trialCode.equals(original)) throw unknown;

        var chain = formals.stream().sorted(Comparator.comparing(f -> f.line().getPeriod().getStart())).toList();
        var zero = chain.get(0);
        if (trial.invoice().getId() == null || chain.size() < 2 || !isSwitchInvoice(zero)
                || !invoice.getId().equals(chain.get(chain.size()-1).invoice().getId())) throw unknown;
        for (var f : chain) {
            if (!invoice.getCurrency().equals(f.invoice().getCurrency())
                    || !trial.line().getQuantity().equals(f.line().getQuantity())) throw unknown;
        }

        // Do not filter by effective time: Stripe may retain the same period start
        // for several successive changes. Every completed hop must be accounted for.
        var upgrades = orders.selectList(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getClerkUserId, user.getClerkUserId())
                .eq(RechargeOrderEntity::getStripeSubscriptionId, invoice.getSubscription())
                .eq(RechargeOrderEntity::getOrderType, "subscription_upgrade_manual")
                .eq(RechargeOrderEntity::getStatus, "completed")
                .orderByAsc(RechargeOrderEntity::getId));
        if (upgrades.isEmpty()) throw unknown;
        var payments = new HashSet<String>();
        var numbers = new HashSet<String>();
        String previousPlan = trialCode;
        for (var order : upgrades) {
            if (!previousPlan.equals(order.getPlanCode()) || order.getTargetPlanCode() == null
                    || previousPlan.equals(order.getTargetPlanCode()) || order.getUpgradeEffectiveAt() == null
                    || !user.getClerkUserId().equals(order.getClerkUserId())
                    || !invoice.getSubscription().equals(order.getStripeSubscriptionId())
                    || !"completed".equals(order.getStatus()) || !"subscription_upgrade_manual".equals(order.getOrderType())
                    || !invoice.getCurrency().equalsIgnoreCase(order.getCurrency())
                    || order.getPriceCents() == null || order.getPriceCents() <= 0
                    || order.getOrderNo() == null || order.getOrderNo().isBlank() || !numbers.add(order.getOrderNo())
                    || order.getStripePaymentIntentId() == null || order.getStripePaymentIntentId().isBlank()
                    || !payments.add(order.getStripePaymentIntentId())) throw unknown;
            previousPlan = order.getTargetPlanCode();
        }
        var first = upgrades.get(0);
        if (!first.getTargetPlanCode().equals(zero.plan().getPlanCode())
                || first.getUpgradeEffectiveAt().toEpochSecond(ZoneOffset.UTC) != boundary) throw unknown;

        var proof = new ArrayList<Map<String,Object>>();
        proof.add(verifiedManualUpgrade(invoice, first));
        var periodState = invoicePeriod(zero);
        int next = 1;
        String target = first.getTargetPlanCode();
        for (var bill : chain.subList(1,chain.size())) {
            boolean replacedPeriod = false;
            while (next < upgrades.size()) {
                var order = upgrades.get(next);
                long effective = order.getUpgradeEffectiveAt().toEpochSecond(ZoneOffset.UTC);
                // At the exact boundary a new zero invoice can itself be the switch.
                if (effective > periodState.end() || (effective == periodState.end() && !isSwitchInvoice(bill))) break;
                var change = ManualUpgradeTransition.read(upgradeEvents,order,invoice,periodState,trial.line().getQuantity());
                var plan = planForPrice(change.priceId());
                if (plan == null || !order.getTargetPlanCode().equals(plan.getPlanCode())) throw unknown;
                var payment = verifiedManualUpgrade(invoice,order);
                payment.put("switch_event_id",change.eventId());
                payment.put("period_start",change.start());
                payment.put("period_end",change.end());
                proof.add(payment);
                target = order.getTargetPlanCode();
                next++;
                replacedPeriod = !change.latestInvoice().equals(periodState.latestInvoice());
                if (!replacedPeriod && periodState.start() != change.start()) throw unknown;
                periodState = change;
                if (replacedPeriod) break;
            }
            if (!target.equals(bill.plan().getPlanCode())) throw unknown;
            if (replacedPeriod) {
                if (!isSwitchInvoice(bill) || !periodState.latestInvoice().equals(bill.invoice().getId())
                        || !periodState.priceId().equals(bill.line().getPrice().getId())
                        || periodState.start() != bill.line().getPeriod().getStart()
                        || periodState.end() != bill.line().getPeriod().getEnd()) throw unknown;
            } else if (!"subscription_cycle".equals(bill.invoice().getBillingReason())
                    || bill.line().getPeriod().getStart() != periodState.end()
                    || (!invoice.getId().equals(bill.invoice().getId()) && !paidNormally(bill.invoice()))) throw unknown;
            periodState = invoicePeriod(bill);
        }
        if (next != upgrades.size()) throw unknown;
        var evidence = new LinkedHashMap<>(proof.get(0));
        evidence.put("kind","paid_manual_trial_upgrade");
        evidence.put("source","formal");
        evidence.put("trial_invoice",sourceInvoiceProof(trial));
        evidence.put("first_formal_invoice",sourceInvoiceProof(zero));
        evidence.put("first_formal_period_start",boundary);
        evidence.put("upgrade_chain",proof);
        return new SourceProvenance("formal",evidence);
    }

    private static ManualUpgradeTransition invoicePeriod(SourceInvoice bill) {
        var period = bill.line().getPeriod();
        return new ManualUpgradeTransition(null,bill.invoice().getId(),bill.line().getPrice().getId(),period.getStart(),period.getEnd());
    }

    private static boolean isSwitchInvoice(SourceInvoice bill) {
        return bill.invoice().getId() != null && "subscription_update".equals(bill.invoice().getBillingReason())
                && "paid".equals(bill.invoice().getStatus()) && Long.valueOf(0).equals(bill.invoice().getAmountDue())
                && Long.valueOf(0).equals(bill.invoice().getAmountPaid()) && Long.valueOf(0).equals(bill.line().getAmount());
    }

    private Map<String,Object> verifiedManualUpgrade(Invoice invoice, RechargeOrderEntity order) {
        var unknown = new IllegalStateException("RECOVERY_TRIAL_SOURCE_UNKNOWN:" + invoice.getId());
        var pi = stripe.readUpgradePayment(order.getStripePaymentIntentId());
        var metadata = Map.of("purchase_type",order.getOrderType(),"upgrade_order_no",order.getOrderNo(),
                "current_subscription_id",invoice.getSubscription(),"clerk_user_id",order.getClerkUserId(),
                "current_plan_code",order.getPlanCode(),"target_plan_code",order.getTargetPlanCode());
        if (pi == null || !order.getStripePaymentIntentId().equals(pi.getId()) || !"succeeded".equals(pi.getStatus())
                || !invoice.getCustomer().equals(pi.getCustomer()) || !invoice.getCurrency().equals(pi.getCurrency())
                || pi.getAmountReceived() == null || pi.getAmountReceived() <= 0 || pi.getLatestCharge() == null
                || pi.getMetadata() == null || !pi.getMetadata().entrySet().containsAll(metadata.entrySet())) throw unknown;
        long amount = pi.getAmountReceived();
        long discount = order.getPriceCents().longValue() - amount;
        if (discount < 0) throw unknown;
        if (discount > 0) {
            if (order.getStripeSessionId() == null || order.getStripeSessionId().isBlank()) throw unknown;
            var session = stripe.readCheckout(order.getStripeSessionId());
            if (session == null || !order.getStripeSessionId().equals(session.getId())
                    || !"payment".equals(session.getMode()) || !"complete".equals(session.getStatus())
                    || !"paid".equals(session.getPaymentStatus()) || !pi.getId().equals(session.getPaymentIntent())
                    || !invoice.getCustomer().equals(session.getCustomer()) || !invoice.getCurrency().equals(session.getCurrency())
                    || session.getMetadata() == null || !session.getMetadata().entrySet().containsAll(metadata.entrySet())
                    || !Objects.equals(order.getPriceCents().longValue(),session.getAmountSubtotal())
                    || !Objects.equals(amount,session.getAmountTotal()) || session.getTotalDetails() == null
                    || !Objects.equals(discount,session.getTotalDetails().getAmountDiscount())) throw unknown;
        }
        var charge = stripe.readCharge(pi.getLatestCharge());
        if (charge == null || !pi.getLatestCharge().equals(charge.getId()) || !pi.getId().equals(charge.getPaymentIntent())
                || !invoice.getCustomer().equals(charge.getCustomer()) || !invoice.getCurrency().equals(charge.getCurrency())
                || !"succeeded".equals(charge.getStatus()) || !Boolean.TRUE.equals(charge.getPaid())
                || !Objects.equals(amount,charge.getAmountCaptured()) || !Long.valueOf(0).equals(charge.getAmountRefunded())
                || !Boolean.FALSE.equals(charge.getDisputed())) throw unknown;
        var evidence = new LinkedHashMap<String,Object>();
        evidence.put("order_no",order.getOrderNo());
        evidence.put("source_plan",order.getPlanCode());
        evidence.put("target_plan",order.getTargetPlanCode());
        evidence.put("payment_intent_id",pi.getId());
        evidence.put("charge_id",charge.getId());
        evidence.put("amount_captured",amount);
        evidence.put("discount_minor",discount);
        if (discount > 0) evidence.put("checkout_id",order.getStripeSessionId());
        return evidence;
    }

    private static boolean paidNormally(Invoice invoice) {
        return "paid".equals(invoice.getStatus()) && Boolean.FALSE.equals(invoice.getPaidOutOfBand())
                && invoice.getAmountPaid() != null && invoice.getAmountPaid() > 0;
    }

    private static Map<String,Object> sourceInvoiceProof(SourceInvoice fact){
        var proof=new LinkedHashMap<String,Object>();proof.put("invoice_id",fact.invoice().getId());proof.put("customer_id",fact.invoice().getCustomer());proof.put("subscription_id",fact.invoice().getSubscription());
        proof.put("price_id",fact.line().getPrice().getId());proof.put("plan_code",fact.plan().getPlanCode());proof.put("period_start",fact.line().getPeriod().getStart());proof.put("period_end",fact.line().getPeriod().getEnd());
        proof.put("billing_reason",fact.invoice().getBillingReason());proof.put("status",fact.invoice().getStatus());proof.put("amount_paid",fact.invoice().getAmountPaid());proof.put("currency",fact.invoice().getCurrency());
        proof.put("quantity",fact.line().getQuantity());proof.put("subscription_item_id",fact.line().getSubscriptionItem());proof.put("paid_out_of_band",fact.invoice().getPaidOutOfBand());
        if(fact.line().getPrice()!=null&&fact.line().getPrice().getRecurring()!=null){proof.put("recurring_interval",fact.line().getPrice().getRecurring().getInterval());proof.put("recurring_interval_count",fact.line().getPrice().getRecurring().getIntervalCount());}
        return proof;
    }
    private boolean routeReplacementInvoice(String subscriptionId,String invoiceId,JsonObject object,Event event){
        var replacement=subscriptionId==null?null:replacements.selectByNewSubscription(subscriptionId);
        String orderNo=metadata(object,"order_no");
        if(orderNo==null&&object.has("subscription_details")&&object.get("subscription_details").isJsonObject())orderNo=metadata(object.getAsJsonObject("subscription_details"),"order_no");
        if(replacement==null&&orderNo!=null)replacement=replacements.selectByOrder(orderNo);
        if(replacement==null&&subscriptionId!=null){
            boolean pending=false;
            for(var r:recoveries.selectOpenByCustomer(string(object,"customer")))if(replacements.selectActive(r.getStripeSubscriptionId())!=null){pending=true;break;}
            if(pending){var sub=stripe.readSubscription(subscriptionId);if(sub.getMetadata()!=null&&"subscription_replacement".equals(sub.getMetadata().get("purchase_type"))){
                replacement=replacements.selectByOrder(sub.getMetadata().get("order_no"));if(replacement==null)throw incomplete(invoiceId);
            }}
        }
        if(replacement==null){if("subscription_replacement".equals(metadata(object,"purchase_type")))throw incomplete(invoiceId);return false;}
        if("PAID".equals(replacement.getState())){
            var order=orders.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>().eq(RechargeOrderEntity::getOrderNo,replacement.getOrderNo()));
            return order!=null&&Objects.equals(invoiceId,order.getStripeInvoiceId());
        }
        if (Set.of("invoice.paid","invoice.payment_succeeded","invoice_payment.paid").contains(event.getType()))
            reviewLaterReplacementInvoice(replacement, subscriptionId, invoiceId);
        reconcileReplacement(replacement,event);return true;
    }

    static final class FinancialReviewRequiredException extends IllegalStateException {
        FinancialReviewRequiredException(String reason) {
            super(reason);
        }
    }

    static final class ReplacementReviewRequiredException extends RuntimeException {
        ReplacementReviewRequiredException(String first, String later) {
            super("Unsettled replacement invoice " + first + ", separate payment or refund on " + later);
        }
    }

    // Rechecking the original Checkout cannot account for another bill on a held subscription.
    private void reviewLaterReplacementInvoice(SubscriptionRecoveryReplacementEntity replacement,
                                               String subscriptionId, String invoiceId) {
        if (!"PROCESSING".equals(replacement.getState()) || subscriptionId == null
                || !subscriptionId.equals(replacement.getNewSubscriptionId())) return;
        var order = orders.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getOrderNo, replacement.getOrderNo()));
        if (order != null && "subscription_replacement".equals(order.getOrderType())
                && subscriptionId.equals(order.getStripeSubscriptionId())
                && order.getStripeInvoiceId() != null && !order.getStripeInvoiceId().isBlank()
                && !order.getStripeInvoiceId().equals(invoiceId)) {
            // Closing the first review does not book a later, independent payment.
            throw new ReplacementReviewRequiredException(order.getStripeInvoiceId(), invoiceId);
        }
    }

    private boolean windowHasInFlight(SubscriptionRecoveryStripeGateway.Snapshot primary,List<Invoice> invoices){
        if(paymentInFlight(primary))return true;
        for(var invoice:invoices)if(!Objects.equals(invoice.getId(),primary.invoice().getId())&&!Set.of("paid","void").contains(invoice.getStatus())&&invoice.getPaymentIntent()!=null)
            if(paymentInFlight(stripe.readInvoice(invoice.getId())))return true;
        return false;
    }
    private SubscriptionPlanEntity planForPrice(String price){
        if(price==null)return null;
        if(zonePricing!=null){var binding=zonePricing.registryBinding(price);if(binding.isPresent()&&"subscription_plan".equals(binding.get().skuKind()))
            return plans.selectOne(new LambdaQueryWrapper<SubscriptionPlanEntity>().eq(SubscriptionPlanEntity::getPlanCode,binding.get().skuCode()));}
        var matches=plans.selectList(new LambdaQueryWrapper<SubscriptionPlanEntity>().eq(SubscriptionPlanEntity::getStripePriceId,price));
        return matches.size()==1?matches.get(0):null;
    }
    private boolean adoptChild(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryStripeGateway.Snapshot snapshot,Event event){
        if(!belongsToWindow(root,snapshot))return false;
        if(snapshot.subscription()==null||!root.getStripeSubscriptionId().equals(snapshot.subscription().getId()))throw incomplete(snapshot.invoice().getId());
        locked(root.getId(),(u,r)->{insertChild(r,snapshot,event);return null;});
        var child=recoveries.selectByInvoice(snapshot.invoice().getId());if(child==null)throw incomplete(snapshot.invoice().getId());
        applyInvoice(child,snapshot,event);return true;
    }
    private boolean belongsToWindow(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryStripeGateway.Snapshot snapshot){
        if(!Objects.equals(root.getStripeSubscriptionId(),snapshot.invoice().getSubscription()) || !Objects.equals(root.getStripeCustomerId(),snapshot.invoice().getCustomer()))throw incomplete(snapshot.invoice().getId());
        if("PAID".equals(root.getStatus()) && genuineNextCycle(root,snapshot))return false;
        if(!isPaid(snapshot))return true; // The old subscription's unpaid targets still require protection/closure.
        if(root.getFirstFailedAt()==null)throw incomplete(root.getStripeInvoiceId());
        Instant paid=snapshot.invoice().getStatusTransitions()==null?null:epoch(snapshot.invoice().getStatusTransitions().getPaidAt());
        if(paid!=null)return !paid.isBefore(instant(root.getFirstFailedAt()));
        Instant created=epoch(snapshot.invoice().getCreated());
        if(created==null || created.isBefore(instant(root.getFirstFailedAt())))throw new IllegalStateException("RECOVERY_PAYMENT_WINDOW_UNKNOWN:"+snapshot.invoice().getId());
        return true;
    }
    private void insertChild(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryStripeGateway.Snapshot snapshot,Event event){
        if(recoveries.selectByInvoice(snapshot.invoice().getId())!=null)return;
        var child=new SubscriptionPaymentRecoveryEntity();fillInvoice(child,snapshot);
        child.setOwnerRecoveryId(root.getId());child.setClerkUserId(root.getClerkUserId());child.setPlanCode(root.getPlanCode());child.setDisplayTier(root.getDisplayTier());
        child.setBillingInterval(root.getBillingInterval());child.setIntervalCount(root.getIntervalCount());child.setContractSnapshot(root.getContractSnapshot());
        child.setFirstFailedAt(root.getFirstFailedAt());child.setDeadlineAt(root.getDeadlineAt());child.setStatus(root.getStatus());child.setProtectionState("PENDING");
        child.setGrantState("NONE");child.setAnchorSyncState("NONE");child.setReviewState("NONE");child.setRefundState("NONE");child.setDisputeState("NONE");child.setVersion(0);
        recoveries.insert(child);addAction(root,"DISABLE_ADVANCE","recovery:"+child.getStripeInvoiceId()+":disable-advance",child.getStripeInvoiceId(),Map.of("auto_advance",false),null,Instant.now());
    }
    private void protect(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryStripeGateway.Snapshot snapshot){
        addAction(root,"DISABLE_ADVANCE","recovery:"+root.getStripeInvoiceId()+":disable-advance",root.getStripeInvoiceId(),Map.of("auto_advance",false),null,Instant.now());
        addAction(root,"PAUSE_COLLECTION","recovery:"+root.getId()+":pause:"+root.getStripeSubscriptionId(),root.getStripeSubscriptionId(),Map.of("pause_collection",Map.of("behavior","keep_as_draft")),null,Instant.now());
    }
    private void setFailure(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryStripeGateway.Snapshot snapshot,Event event){
        var error=snapshot.paymentIntent()==null?null:snapshot.paymentIntent().getLastPaymentError();
        String decline=error==null?null:error.getDeclineCode();String advice=paymentErrorField(snapshot,"advice_code");String networkCode=paymentErrorField(snapshot,"network_advice_code");
        advice=SubscriptionRecoveryPolicy.normalizeAdvice(advice,null,networkCode);
        root.setLatestDeclineCode(decline);root.setLatestAdviceCode(advice);
        Map<String,Object> evidence=new LinkedHashMap<>();evidence.put("event_id",event.getId());evidence.put("event_created",event.getCreated());
        evidence.put("charge_id",snapshot.charge()==null?null:snapshot.charge().getId());evidence.put("payment_intent_id",snapshot.invoice().getPaymentIntent());
        evidence.put("decline_code",decline);evidence.put("advice_code",advice);evidence.put("network_advice_code",networkCode);
        root.setFailureEvidence(JSON.toJson(evidence));root.setLastStripeEventId(event.getId());root.setLastStripeEventCreatedAt(event.getCreated());
    }
    private static boolean automatic(SubscriptionRecoveryStripeGateway.Snapshot snapshot){
        var error=snapshot.paymentIntent()==null?null:snapshot.paymentIntent().getLastPaymentError();
        return error!=null&&SubscriptionRecoveryPolicy.allowsAutomaticRetry(error.getDeclineCode(),
                SubscriptionRecoveryPolicy.normalizeAdvice(paymentErrorField(snapshot,"advice_code"),null,paymentErrorField(snapshot,"network_advice_code")));
    }
    // SDK 24 keeps raw JSON on the top-level response, not on nested StripeError objects.
    private static String paymentErrorField(SubscriptionRecoveryStripeGateway.Snapshot snapshot,String key){
        var intent=snapshot.paymentIntent();if(intent==null)return null;
        var parent=intent.getRawJsonObject();var nativeError=jsonObject(parent,"last_payment_error");String value=string(nativeError,key);if(value!=null)return value;
        var error=intent.getLastPaymentError();var errorRaw=error==null?null:error.getRawJsonObject();
        var wrapped=jsonObject(errorRaw,"error");if(wrapped==null)wrapped=errorRaw;
        value=string(wrapped,key);if(value!=null)return value;
        return string(jsonObject(jsonObject(wrapped,"payment_intent"),"last_payment_error"),key);
    }
    private static JsonObject jsonObject(JsonObject parent,String key){
        return parent!=null&&parent.has(key)&&parent.get(key).isJsonObject()?parent.getAsJsonObject(key):null;
    }
    // Event identity and current collection state are separate. Never bind an old callback to PI.latest_charge.
    private Charge failureCharge(SubscriptionRecoveryStripeGateway.Snapshot snapshot,Event event){
        if(!Set.of("invoice.payment_failed","invoice.payment_action_required").contains(event.getType()))return null;
        String id=string(eventObject(event),"charge");if(id==null)return null;
        Charge charge=snapshot.charge()!=null && Objects.equals(id,snapshot.charge().getId())?snapshot.charge():stripe.readCharge(id);
        if(charge==null || !Objects.equals(id,charge.getId()) || !Objects.equals(snapshot.invoice().getCustomer(),charge.getCustomer())
                || !Objects.equals(snapshot.invoice().getId(),charge.getInvoice()) || snapshot.invoice().getPaymentIntent()==null
                || !Objects.equals(snapshot.invoice().getPaymentIntent(),charge.getPaymentIntent()))throw incomplete(id);
        return charge;
    }
    private void failureActions(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryStripeGateway.Snapshot snapshot,Event event,SubscriptionRecoveryActionEntity confirmedAttempt,Charge failedCharge){
        String chargeId=failedCharge==null?null:failedCharge.getId();
        var history=actions.selectByRecovery(root.getId());
        if(confirmedAttempt==null && chargeId!=null)for(var candidate:history){
            if(!"RETRY_PAY".equals(candidate.getActionType()) || candidate.getResultJson()==null)continue;
            var proof=SubscriptionRecoveryStripeGateway.thaw(candidate.getResultJson());
            if("DECLINED".equals(proof.get("provider_state")) && Objects.equals(chargeId,proof.get("charge_id"))){confirmedAttempt=candidate;break;}
        }
        String attemptId=confirmedAttempt==null?null:String.valueOf(confirmedAttempt.getId());
        String evidence=null;
        for(var prior:history){
            if(!Set.of("CAPTURE_FAILURE","NOTIFY_INTERNAL_FAILURE").contains(prior.getActionType()))continue;
            var payload=SubscriptionRecoveryStripeGateway.thaw(prior.getPayloadJson());var aliases=prior.getResultJson()==null?Map.<String,Object>of():SubscriptionRecoveryStripeGateway.thaw(prior.getResultJson());
            if(chargeId!=null && (Objects.equals(chargeId,payload.get("charge_id")) || aliasMatches(aliases,"failure_charge_ids",chargeId))
                    || attemptId!=null && aliasMatches(aliases,"failure_action_ids",attemptId) || aliasMatches(aliases,"failure_event_ids",event.getId())){
                evidence=Objects.toString(payload.get("recovery_failure_id"),null);if(evidence!=null)break;
            }
        }
        if(evidence==null)evidence=hash(chargeId!=null?chargeId:attemptId!=null?"action:"+attemptId:event.getId());
        String attribution=confirmedAttempt==null?"UNKNOWN":"automatic";
        Map<String,Object> data=new LinkedHashMap<>();data.put("recovery_failure_id",evidence);data.put("recovery_id",root.getId());data.put("invoice_id",snapshot.invoice().getId());
        data.put("charge_id",chargeId);data.put("action_id",attemptId);data.put("retry_slot",confirmedAttempt==null?null:confirmedAttempt.getRetrySlot());data.put("amount_minor",snapshot.invoice().getAmountDue());data.put("currency",snapshot.invoice().getCurrency());
        boolean currentAttempt=confirmedAttempt!=null || chargeId!=null && snapshot.charge()!=null && Objects.equals(chargeId,snapshot.charge().getId());
        data.put("decline_code",currentAttempt?root.getLatestDeclineCode():failedCharge==null?"unknown":Objects.toString(failedCharge.getFailureCode(),"unknown"));data.put("advice_code",currentAttempt?root.getLatestAdviceCode():null);data.put("event_type",event.getType());data.put("attribution",attribution);
        data.put("requires_action","invoice.payment_action_required".equals(event.getType()));data.put("actual_attempt",!"invoice.payment_action_required".equals(event.getType()) && (chargeId!=null || confirmedAttempt!=null));
        for(var channel:Map.of("CAPTURE_FAILURE","posthog","NOTIFY_INTERNAL_FAILURE","feishu").entrySet()){
            var action=addAction(root,channel.getKey(),"recovery:failure:"+evidence+":"+channel.getValue(),root.getStripeInvoiceId(),data,null,Instant.now());
            var merged=action.getResultJson()==null?new LinkedHashMap<String,Object>():new LinkedHashMap<>(SubscriptionRecoveryStripeGateway.thaw(action.getResultJson()));
            mergeAlias(merged,"failure_charge_ids",chargeId);mergeAlias(merged,"failure_action_ids",attemptId);mergeAlias(merged,"failure_event_ids",event.getId());
            if(confirmedAttempt!=null)merged.put("failure_attribution","automatic");
            var patch=new LinkedHashMap<String,Object>();for(String field:List.of("failure_charge_ids","failure_action_ids","failure_event_ids","failure_attribution"))if(merged.containsKey(field))patch.put(field,merged.get(field));
            action.setResultJson(JSON.toJson(merged));if(action.getId()!=null)actions.mergeFailureEvidence(action.getId(),JSON.toJson(patch));
        }
        if("OPEN_MANUAL".equals(root.getStatus())&&!"insufficient_funds".equals(root.getLatestDeclineCode()))
            addAction(root,"SEND_EMAIL","recovery:"+root.getStripeInvoiceId()+":manual-email",root.getStripeInvoiceId(),Map.of("recovery_id",root.getId()),null,Instant.now());
    }
    private static boolean aliasMatches(Map<String,Object> aliases,String key,String value){
        return value!=null && aliases.get(key) instanceof List<?> values && values.contains(value);
    }
    private static void mergeAlias(Map<String,Object> aliases,String key,String value){
        if(value==null)return;var values=new LinkedHashSet<String>();
        if(aliases.get(key) instanceof List<?> existing)for(var entry:existing)values.add(String.valueOf(entry));
        values.add(value);aliases.put(key,new ArrayList<>(values));
    }
    private SubscriptionRecoveryActionEntity addAction(SubscriptionPaymentRecoveryEntity root,String type,String key,String target,Map<String,Object> params,Integer slot,Instant at){
        var existing=actions.selectByKey(key);if(existing!=null)return existing;
        if("RETRY_PAY".equals(type)&&root.getOwnerRecoveryId()!=null)throw new IllegalStateException("SKIPPED_NON_PRIMARY");
        var a=new SubscriptionRecoveryActionEntity();a.setRecoveryId(root.getId());a.setActionType(type);a.setActionKey(key);a.setTargetId(target);a.setRetrySlot(slot);
        a.setScheduledAt(local(at));a.setNextRunAt(local(at));a.setStatus("READY");a.setPayloadJson(SubscriptionRecoveryStripeGateway.freeze(params));a.setProviderIdempotencyKey(key);
        a.setTransportAttempts(0);a.setVersion(0);actions.insert(a);return a;
    }
    // Only full mirrors read under the user lock reach this method. Keep NULL semantics local to recovery.
    private void saveRecoveryUser(UserSubscriptionEntity user){saveRecoveryUser(user,false);}
    private void saveRecoveryUser(UserSubscriptionEntity user,boolean endedPaidCycle){
        saveRecoveryUser(user,endedPaidCycle,false);
    }
    private void saveRecoveryUser(UserSubscriptionEntity user,boolean endedPaidCycle,boolean clearReservation){
        saveRecoveryUser(user,endedPaidCycle,clearReservation,false);
    }
    private void saveRecoveryUser(UserSubscriptionEntity user,boolean endedPaidCycle,boolean clearReservation,boolean replacement){
        var update=new LambdaUpdateWrapper<UserSubscriptionEntity>().eq(UserSubscriptionEntity::getId,user.getId())
                .set(user.getPaymentRecoveryId()==null,UserSubscriptionEntity::getPaymentRecoveryId,null)
                .set(user.getGraceEndAt()==null,UserSubscriptionEntity::getGraceEndAt,null)
                .set(user.getStripeSubscriptionId()==null,UserSubscriptionEntity::getStripeSubscriptionId,null)
                .set(user.getStripeScheduleId()==null,UserSubscriptionEntity::getStripeScheduleId,null);
        if(clearReservation)update.set(UserSubscriptionEntity::getPendingPlanCode,null).set(UserSubscriptionEntity::getPendingEffectiveAt,null);
        if (replacement) update
                .set(UserSubscriptionEntity::getPendingUpgradeOrderNo, null)
                .set(UserSubscriptionEntity::getPendingUpgradeExpiresAt, null)
                .set(UserSubscriptionEntity::getLastStripeEventId, null)
                .set(UserSubscriptionEntity::getLastStripeEventCreatedAt, null);
        if(endedPaidCycle)update
                .set(UserSubscriptionEntity::getPlanCode,null)
                .set(UserSubscriptionEntity::getCurrentPeriodStart,null).set(UserSubscriptionEntity::getCurrentPeriodEnd,null)
                .set(UserSubscriptionEntity::getQuotaPeriodStart,null).set(UserSubscriptionEntity::getQuotaPeriodEnd,null)
                .set(UserSubscriptionEntity::getCurrentPeriodTimeZone,null).set(UserSubscriptionEntity::getQuotaPeriodTimeZone,null)
                .set(UserSubscriptionEntity::getPendingPlanCode,null).set(UserSubscriptionEntity::getPendingEffectiveAt,null)
                .set(UserSubscriptionEntity::getPendingUpgradeOrderNo,null).set(UserSubscriptionEntity::getPendingUpgradeExpiresAt,null)
                .set(UserSubscriptionEntity::getPricingZone,null).set(UserSubscriptionEntity::getPriceVersion,null)
                .set(UserSubscriptionEntity::getCurrency,null);
        if(users.update(user,update)!=1)throw incomplete(user.getStripeSubscriptionId());
    }
    private <T>T locked(long id,BiFunction<UserSubscriptionEntity,SubscriptionPaymentRecoveryEntity,T> body){
        return locked(id, new TransactionTemplate(transactionManager), body);
    }

    // Same user -> recovery lock order. Only checkout eligibility scans need to
    // avoid locking gaps where other accounts are about to insert their orders.
    private <T>T checkoutLocked(long id, BiFunction<UserSubscriptionEntity,SubscriptionPaymentRecoveryEntity,T> body) {
        var transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return locked(id, transaction, body);
    }

    private <T>T locked(long id, TransactionTemplate transaction,
                         BiFunction<UserSubscriptionEntity,SubscriptionPaymentRecoveryEntity,T> body) {
        var before=recoveries.selectById(id);if(before==null)throw new BillingDomainException("BILLING_RECORD_NOT_FOUND","Recovery not found");
        long rootId=before.getOwnerRecoveryId()==null?id:before.getOwnerRecoveryId();
        return transaction.execute(t->{var user=users.selectByUserForUpdate(before.getClerkUserId());var root=recoveries.selectForUpdate(rootId);
            if(user==null||root==null)throw incomplete(before.getStripeInvoiceId());return body.apply(user,root);});
    }
    private static void fillInvoice(SubscriptionPaymentRecoveryEntity row,SubscriptionRecoveryStripeGateway.Snapshot s){
        if("paid".equals(row.getStripeInvoiceStatus()) && !"paid".equals(s.invoice().getStatus()))return;
        row.setStripeLivemode(s.invoice().getLivemode());row.setStripeCustomerId(s.invoice().getCustomer());row.setStripeSubscriptionId(s.invoice().getSubscription());row.setStripeInvoiceId(s.invoice().getId());
        row.setStripeInvoiceStatus(s.invoice().getStatus());row.setCurrency(s.invoice().getCurrency());row.setAmountDueMinor(s.invoice().getAmountDue());row.setAmountPaidMinor(s.invoice().getAmountPaid());row.setAmountRemainingMinor(s.invoice().getAmountRemaining());
    }
    private static JsonObject eventObject(Event e){var json=JsonParser.parseString(e.toJson()).getAsJsonObject();return json.getAsJsonObject("data").getAsJsonObject("object");}
    private static String string(JsonObject o,String key){if(o==null||!o.has(key)||o.get(key).isJsonNull())return null;var value=o.get(key);return value.isJsonPrimitive()?value.getAsString():value.isJsonObject()?string(value.getAsJsonObject(),"id"):null;}
    private static String metadata(JsonObject o,String key){return o!=null&&o.has("metadata")&&o.get("metadata").isJsonObject()?string(o.getAsJsonObject("metadata"),key):null;}
    private static String raw(StripeObject o,String key){return o==null?null:string(o.getRawJsonObject(),key);}
    private static boolean isPaid(SubscriptionRecoveryStripeGateway.Snapshot s){return "paid".equals(s.invoice().getStatus())&&s.invoice().getAmountRemaining()!=null&&s.invoice().getAmountRemaining()==0;}
    private static Instant firstPeriodStart(SubscriptionRecoveryStripeGateway.Snapshot s){return s.lines().stream().filter(l->!Boolean.TRUE.equals(l.getProration())&&l.getPeriod()!=null).map(l->epoch(l.getPeriod().getStart())).filter(Objects::nonNull).min(Instant::compareTo).orElse(null);}
    private static LocalDateTime local(Instant at){return DateTimeFormats.fromInstant(at);}
    private static Instant instant(LocalDateTime at){return at==null?null:at.atZone(DateTimeFormats.APP_ZONE).toInstant();}
    private static Instant epoch(Long value){return value==null?null:Instant.ofEpochSecond(value);}
    private static IllegalStateException incomplete(String id){return new IllegalStateException("RECOVERY_ADMISSION_INCOMPLETE_EVIDENCE:"+Objects.toString(id,"unknown"));}
    private static String hash(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}

    private void applyInvoice(SubscriptionPaymentRecoveryEntity owned,SubscriptionRecoveryStripeGateway.Snapshot snapshot,Event event){
        if(!Objects.equals(owned.getStripeInvoiceId(),snapshot.invoice().getId()) ||
                !Objects.equals(owned.getStripeSubscriptionId(),snapshot.invoice().getSubscription())||!Objects.equals(owned.getStripeCustomerId(),snapshot.invoice().getCustomer()))throw incomplete(snapshot.invoice().getId());
        var failedCharge=failureCharge(snapshot,event);
        List<Invoice> invoices;boolean scopeUnknown=false;
        try{invoices=stripe.listInvoices(owned.getStripeSubscriptionId());}
        catch(RuntimeException readFailure){if(!isPaid(snapshot))throw readFailure;invoices=List.of(snapshot.invoice());scopeUnknown=true;}
        // An unrelated receipt or in-flight lookup must not undo this confirmed receipt.
        boolean windowInFlight=!isPaid(snapshot) && windowHasInFlight(snapshot,invoices);
        List<SubscriptionRecoveryStripeGateway.Snapshot> paidChildren;
        try{paidChildren=readWindowPayments(owned,snapshot,invoices);}
        catch(RuntimeException readFailure){if(!isPaid(snapshot))throw readFailure;paidChildren=List.of();scopeUnknown=true;}
        final var knownInvoices=invoices;final boolean incompleteScope=scopeUnknown;final var knownPayments=paidChildren;
        locked(owned.getId(),(user,root)->{
            var row=owned.getOwnerRecoveryId()==null?root:recoveries.selectForUpdate(owned.getId());
            fillInvoice(row,snapshot);row.setUpdatedAt(DateTimeFormats.now());
            if(mergeUserStripeFacts(user,root,snapshot))saveRecoveryUser(user);
            if(isPaid(snapshot)){
                applyPaid(user,root,row,snapshot,!incompleteScope);
                if(incompleteScope){root.setAnchorSyncState("REVIEW");reviewClose(root,"OLD_INVOICE_SCOPE_READ_UNKNOWN");}
            }
            for(var childSnapshot:knownPayments){
                var child=Objects.equals(root.getStripeInvoiceId(),childSnapshot.invoice().getId())?root:recoveries.selectByInvoice(childSnapshot.invoice().getId());
                if(child==null){insertChild(root,childSnapshot,event);child=recoveries.selectByInvoice(childSnapshot.invoice().getId());}
                if(child==null)throw incomplete(childSnapshot.invoice().getId());
                if(child!=root && !Objects.equals(child.getOwnerRecoveryId(),root.getId()))throw incomplete(childSnapshot.invoice().getId());
                fillInvoice(child,childSnapshot);applyPaid(user,root,child,childSnapshot);if(child!=root)recoveries.updateById(child);
            }
            if(!incompleteScope && closeEndedPaidCycle(user,root,snapshot)){
                if(row!=root)recoveries.updateById(row);
                recoveries.updateById(root);return null;
            }
            if(!isPaid(snapshot)&&!"PAID".equals(root.getStatus())&&root.getAccountClosedAt()==null){
                if(snapshot.invoice().getAmountPaid()!=null&&snapshot.invoice().getAmountPaid()>0){
                    skipRetries(root,"PARTIAL_PAYMENT");review(root,"PARTIAL_PAYMENT");
                    if("canceled".equals(snapshot.subscription().getStatus()))startClosing(root,"REMOTE_CANCELED");
                    else if(!snapshot.businessNow().isBefore(instant(root.getDeadlineAt())))startClosing(root,"DEADLINE");
                }else if("void".equals(snapshot.invoice().getStatus())||"canceled".equals(snapshot.subscription().getStatus()))
                    startClosing(root,"void".equals(snapshot.invoice().getStatus())?"REMOTE_VOID":"REMOTE_CANCELED");
                else if(!snapshot.businessNow().isBefore(instant(root.getDeadlineAt())))startClosing(root,"DEADLINE");
                else if(Set.of("invoice.payment_failed","invoice.payment_action_required").contains(event.getType())){
                    setFailure(row,snapshot,event);
                    if(row.getOwnerRecoveryId()==null){
                        if("OPEN_AUTO".equals(root.getStatus())&&(!automatic(snapshot)||"invoice.payment_action_required".equals(event.getType()))){root.setStatus("OPEN_MANUAL");skipRetries(root,"MANUAL_ONLY");}
                        failureActions(root,snapshot,event,null,failedCharge);
                    }
                }else if("uncollectible".equals(snapshot.invoice().getStatus())){
                    if(row.getOwnerRecoveryId()==null)root.setStatus("OPEN_MANUAL");skipRetries(root,"UNCOLLECTIBLE");
                }
                if(row.getOwnerRecoveryId()==null&&"OPEN_AUTO".equals(root.getStatus())&&!automatic(snapshot)){root.setStatus("OPEN_MANUAL");skipRetries(root,"MANUAL_ONLY");}
            }
            if(row!=root)recoveries.updateById(row);
            if(root.getAccountClosedAt()==null){
                if("CLOSING".equals(root.getStatus())){
                    if(windowInFlight){reviewClose(root,"WINDOW_PAYMENT_IN_FLIGHT_AT_CLOSE");root.setNextReconcileAt(DateTimeFormats.now().plusMinutes(1));}
                    else closeIntents(root,snapshot,knownInvoices);
                }
                else if(!"PAID".equals(root.getStatus())){
                    boolean protectedInvoice=Boolean.FALSE.equals(snapshot.invoice().getAutoAdvance());
                    boolean paused=snapshot.subscription().getPauseCollection()!=null&&"keep_as_draft".equals(snapshot.subscription().getPauseCollection().getBehavior());
                    root.setProtectionState(protectedInvoice&&paused?"ACTIVE":"PENDING");
                    for(Invoice invoice:knownInvoices)if(Set.of("draft","open","uncollectible").contains(invoice.getStatus())&&Boolean.TRUE.equals(invoice.getAutoAdvance()))
                        addAction(root,"DISABLE_ADVANCE","recovery:"+invoice.getId()+":disable-advance",invoice.getId(),Map.of("auto_advance",false),null,Instant.now());
                    if(!protectedInvoice||!paused)repairProtection(root,snapshot);
                }
                root.setNextReconcileAt(DateTimeFormats.now().plusMinutes(1));
            }
            recoveries.updateById(root);return null;
        });
    }
    /** Final local lifecycle transition, under the existing user/root locks; never cancels Stripe. */
    private boolean closeEndedPaidCycle(UserSubscriptionEntity user,SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryStripeGateway.Snapshot snapshot){
        if(!currentRecovery(user,root) || root.getAccountClosedAt()!=null || !"PAID".equals(root.getStatus())
                || !"GRANTED".equals(root.getGrantState()) || root.getEntitlementEndAt()==null)return false;
        var sub=snapshot.subscription();Instant business=requiredBusinessTime(snapshot),end=instant(root.getEntitlementEndAt());
        if(sub==null || !Objects.equals(root.getStripeSubscriptionId(),sub.getId()) || !Objects.equals(root.getStripeCustomerId(),sub.getCustomer())
                || !Objects.equals(root.getStripeCustomerId(),user.getStripeCustomerId()) || !"canceled".equals(sub.getStatus())
                || sub.getEndedAt()==null || epoch(sub.getEndedAt()).isAfter(business) || business.isBefore(end))return false;
        // A newer paid cycle on this same subscription must not be cleared by its old recovery.
        if(!Objects.equals(root.getPlanCode(),user.getPlanCode()) || user.getCurrentPeriodEnd()==null)return false;
        Instant localEnd;
        if("UTC".equals(user.getCurrentPeriodTimeZone()))localEnd=user.getCurrentPeriodEnd().toInstant(ZoneOffset.UTC);
        else if(DateTimeFormats.APP_ZONE.getId().equals(user.getCurrentPeriodTimeZone())
                || user.getCurrentPeriodTimeZone()==null && Objects.equals(user.getCurrentPeriodEnd(),root.getEntitlementEndAt()))localEnd=instant(user.getCurrentPeriodEnd());
        else return false;
        if(!end.equals(localEnd))return false;
        var quota=quotaProvider==null?null:quotaProvider.getIfAvailable();if(quota==null)throw new IllegalStateException("BillingQuotaGateway unavailable");
        String key="recovery:"+root.getId()+":paid-period-ended";
        quota.clearPlanQuotaAt(user.getClerkUserId(),root.getStripeSubscriptionId(),root.getPlanCode(),key,business);
        quota.pauseAddonsAt(user.getClerkUserId(),root.getStripeSubscriptionId(),key+":addons",business);
        StripeBillingWebhookService.normalizeDeletedSubscriptionState(user);
        user.setStatus("canceled");user.setPaymentRecoveryId(null);
        saveRecoveryUser(user,true);
        // PAID/GRANTED and the original entitlement/admission remain immutable historical facts.
        root.setAccountClosedAt(DateTimeFormats.now());root.setCloseReason("PAID_PERIOD_ENDED");root.setNextReconcileAt(null);
        return true;
    }
    private boolean mergeUserStripeFacts(UserSubscriptionEntity user,SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        if(!currentRecovery(user,root) || snapshot.subscription()==null)return false;
        var remote=snapshot.subscription();
        // A canceled Stripe subscription cannot be reactivated under the same ID.
        if("canceled".equals(user.getStatus()) && !"canceled".equals(remote.getStatus()))return false;
        boolean changed=false;
        if(remote.getStatus()!=null && !Objects.equals(user.getStatus(),remote.getStatus())){user.setStatus(remote.getStatus());changed=true;}
        if (remote.getCancelAtPeriodEnd() != null) {
            // A provider read can predate a committed preference. Preserve that preference,
            // but expose a conflict until the next matching read instead of promising success.
            boolean differs = !Objects.equals(user.getCancelAtPeriodEnd(), remote.getCancelAtPeriodEnd());
            var saved = root.getContractSnapshot() == null ? null
                    : JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject();
            var intent = saved == null ? null : saved.getAsJsonObject("cancellation_intent");
            var preference = differs ? verifiedCancellationAction(actions, root, intent) : null;
            if (preference != null && "SUCCEEDED".equals(preference.getStatus())
                    && Objects.equals(user.getCancelAtPeriodEnd(), intent.get("requested").getAsBoolean())) {
                intent.addProperty("read_conflict", true);
                root.setContractSnapshot(saved.toString());
            } else {
                if (intent != null && intent.remove("read_conflict") != null) root.setContractSnapshot(saved.toString());
                if (differs) {
                    user.setCancelAtPeriodEnd(remote.getCancelAtPeriodEnd());
                    changed = true;
                }
            }
        }
        String schedule=remote.getSchedule();
        boolean released=schedule!=null && actions.selectByRecovery(root.getId()).stream().anyMatch(a->"RELEASE_SCHEDULE".equals(a.getActionType()) && "SUCCEEDED".equals(a.getStatus()) && Objects.equals(a.getTargetId(),schedule));
        // A recovery read can predate the transaction which committed a new reservation.
        // Never replace its independently recorded schedule ID with a webhook observation.
        boolean reserved="PAID".equals(root.getStatus()) && user.getPendingPlanCode()!=null;
        if(!released && !reserved && !Objects.equals(user.getStripeScheduleId(),schedule)){user.setStripeScheduleId(schedule);changed=true;}
        return changed;
    }
    private List<SubscriptionRecoveryStripeGateway.Snapshot> readWindowPayments(SubscriptionPaymentRecoveryEntity owned,SubscriptionRecoveryStripeGateway.Snapshot current,List<Invoice> invoices) {
        var root=owned.getOwnerRecoveryId()==null?owned:recoveries.selectById(owned.getOwnerRecoveryId());
        if(root==null || root.getAccountClosedAt()!=null)return List.of();
        if("PAID".equals(root.getStatus())){
            if(root.getEntitlementInvoiceId()==null || Objects.equals(root.getEntitlementInvoiceId(),current.invoice().getId()))return List.of();
            return List.of(stripe.readInvoice(root.getEntitlementInvoiceId()));
        }
        List<SubscriptionRecoveryStripeGateway.Snapshot> result=new ArrayList<>();
        for(var invoice:invoices){
            if(Objects.equals(invoice.getId(),current.invoice().getId()) || !"paid".equals(invoice.getStatus()) || invoice.getAmountPaid()==null || invoice.getAmountPaid()<=0)continue;
            Instant paid=invoice.getStatusTransitions()==null?null:epoch(invoice.getStatusTransitions().getPaidAt());
            var known=recoveries.selectByInvoice(invoice.getId());
            // Settled receipts from earlier windows on this subscription are not payments for this window.
            if(known!=null&&!Objects.equals(root.getId(),known.getId())&&!Objects.equals(root.getId(),known.getOwnerRecoveryId())
                    &&paid!=null&&root.getFirstFailedAt()!=null&&paid.isBefore(instant(root.getFirstFailedAt())))continue;
            if(known==null && (paid==null || root.getFirstFailedAt()==null || paid.isBefore(instant(root.getFirstFailedAt()))))continue;
            var candidate=stripe.readInvoice(invoice.getId());
            if(!Objects.equals(root.getStripeCustomerId(),candidate.invoice().getCustomer()) || !Objects.equals(root.getStripeSubscriptionId(),candidate.invoice().getSubscription()))throw incomplete(invoice.getId());
            result.add(candidate);
        }
        return result;
    }
    private void applyPaid(UserSubscriptionEntity user,SubscriptionPaymentRecoveryEntity root,SubscriptionPaymentRecoveryEntity row,SubscriptionRecoveryStripeGateway.Snapshot snapshot){
        applyPaid(user,root,row,snapshot,true);
    }
    private void applyPaid(UserSubscriptionEntity user,SubscriptionPaymentRecoveryEntity root,SubscriptionPaymentRecoveryEntity row,SubscriptionRecoveryStripeGateway.Snapshot snapshot,boolean renewalScopeKnown){
        Instant paidEvidence=snapshot.invoice().getStatusTransitions()==null?null:epoch(snapshot.invoice().getStatusTransitions().getPaidAt());
        if(paidEvidence!=null && root.getFirstFailedAt()!=null && paidEvidence.isBefore(instant(root.getFirstFailedAt()))){
            review(root,"PAYMENT_OUTSIDE_RECOVERY_WINDOW");if(row!=root)row.setGrantState("HELD");return;
        }
        skipRetries(root,"PAID");
        Long paidEpoch=snapshot.invoice().getStatusTransitions()==null?null:snapshot.invoice().getStatusTransitions().getPaidAt();
        row.setPaidAt(paidEpoch==null?null:local(epoch(paidEpoch)));
        Map<String,Object> proof=new LinkedHashMap<>();proof.put("invoice_id",row.getStripeInvoiceId());proof.put("payment_intent_id",snapshot.invoice().getPaymentIntent());
        proof.put("charge_id",snapshot.charge()==null?null:snapshot.charge().getId());proof.put("paid_at",paidEpoch);proof.put("paid_at_source","invoice.status_transitions.paid_at");proof.put("amount_paid",snapshot.invoice().getAmountPaid());
        boolean cash=verifiedCash(snapshot);
        if (row.getPaymentEvidence() != null && (switched(root) || row.getPaymentEvidence().contains("\"refund_receipts\""))) {
            var prior = JsonParser.parseString(row.getPaymentEvidence()).getAsJsonObject();
            for (String key : List.of("payment_intent_id", "charge_id", "paid_at", "amount_paid")) {
                String original = string(prior,key);
                if (original != null && proof.get(key) != null && !original.equals(proof.get(key).toString()))
                    throw incomplete(row.getStripeInvoiceId());
                if (original != null && proof.get(key) == null) proof.put(key, prior.get(key));
            }
            if (prior.has("refund_receipts")) proof.put("refund_receipts", prior.get("refund_receipts"));
            if (paidEpoch == null && string(prior, "paid_at") != null)
                row.setPaidAt(local(epoch(prior.get("paid_at").getAsLong())));
        }
        row.setPaymentEvidence(JSON.toJson(proof));
        if (!switched(root)) reconcilePaidRefund(row, snapshot);
        if(!"GRANTED".equals(root.getGrantState()) && snapshot.charge()!=null && Boolean.TRUE.equals(snapshot.charge().getDisputed())
                && (row.getDisputeState()==null || "NONE".equals(row.getDisputeState())))row.setDisputeState("OPEN");
        recordPaidOrder(root,row,snapshot);
        // This selected receipt already funded the completed cycle; replay is not a new late payment.
        if(root.getAccountClosedAt()!=null && "PAID_PERIOD_ENDED".equals(root.getCloseReason())
                && Objects.equals(root.getEntitlementInvoiceId(),row.getStripeInvoiceId()))return;
        var replacement=replacements.selectByRecovery(root.getId()).stream().filter(x->"PAID".equals(x.getState())).findFirst().orElse(null);
        boolean current=Objects.equals(user.getStripeSubscriptionId(),root.getStripeSubscriptionId())&&Objects.equals(user.getPaymentRecoveryId(),root.getId())&&root.getAccountClosedAt()==null;
        if(replacement!=null||!current){
            review(root, replacement != null || "REPLACEMENT_PAID".equals(root.getCloseReason())
                    ? "OLD_PAYMENT_AFTER_REPLACEMENT" : "OLD_PAYMENT_AFTER_SWITCH_OR_CLOSE");
            row.setGrantState("HELD");
            return;
        }
        if (root.getEntitlementInvoiceId()!=null && !root.getEntitlementInvoiceId().equals(row.getStripeInvoiceId())) {
            if (!"PARTIAL".equals(row.getRefundState()) || !activeReview(root)) review(root,"MULTIPLE_OLD_INVOICES_PAID");
            if (row!=root) row.setGrantState("HELD");
            return;
        }
        if(!cash){review(root,"CASH_PAYMENT_UNVERIFIED");root.setGrantState("HELD");return;}
        if(!equivalentPaidLine(root,snapshot)){review(root,"PAID_CONTRACT_UNVERIFIED");root.setGrantState("HELD");return;}
        root.setEntitlementInvoiceId(row.getStripeInvoiceId());
        if ("PAYMENT_REFUNDED".equals(root.getCloseReason())) {
            root.setStatus("CLOSING");
            root.setGrantState("HELD");
            if (unresolvedRefund(row.getRefundState()) && !activeReview(root)) review(root,"RETURNED_REFUND");
            return;
        }
        root.setStatus("PAID");
        var openReplacement=replacements.selectActive(root.getStripeSubscriptionId());
        if(openReplacement!=null&&openReplacement.getCheckoutSessionId()!=null&&"OPEN".equals(openReplacement.getState()))
            addAction(root,"EXPIRE_CHECKOUT","recovery:"+root.getId()+":expire:"+openReplacement.getCheckoutSessionId(),openReplacement.getCheckoutSessionId(),Map.of(),null,Instant.now());
        // Even while a refund is unresolved this invoice was paid. Retain its identity
        // and expire a competing page before holding any new grant.
        if (unresolvedRefund(row.getRefundState())) {
            if (!"GRANTED".equals(root.getGrantState())) root.setGrantState("HELD");
            if (!activeReview(root)) review(root, "PAYMENT_REFUND_" + row.getRefundState());
            return;
        }
        if(paidEpoch==null){root.setGrantState("HELD");review(root,"PAID_TIME_UNVERIFIED");return;}
        if ("OPEN".equals(row.getDisputeState()) || "LOST".equals(row.getDisputeState()) || "FULL".equals(row.getRefundState())) {
            root.setGrantState("HELD");
            if (!activeReview(root)) review(root,"PAID_FINANCIAL_HOLD");
            return;
        }
        // Partial cash returns require review. Preserve an existing period and its
        // consumed balance, but never let an invoice replay create a new grant.
        if ("PARTIAL".equals(row.getRefundState())) {
            if (!"GRANTED".equals(root.getGrantState())) root.setGrantState("HELD");
            if (!activeReview(root)) review(root, "PAYMENT_REFUND_PARTIAL");
            return;
        }
        if("GRANTED".equals(root.getGrantState())){planRenewal(root,snapshot,renewalScopeKnown);return;}
        if(root.getEntitlementStartAt()!=null && root.getEntitlementEndAt()!=null){root.setGrantState("GRANTED");planRenewal(root,snapshot,renewalScopeKnown);return;}
        Instant paid=epoch(paidEpoch);Instant end=SubscriptionRecoveryPolicy.paidPeriodEnd(paid,root.getBillingInterval(),root.getIntervalCount());
        Instant quotaEnd=SubscriptionRecoveryPolicy.quotaPeriodEnd(paid,root.getBillingInterval(),root.getIntervalCount());
        root.setEntitlementStartAt(local(paid));root.setEntitlementEndAt(local(end));root.setQuotaPeriodEndAt(local(quotaEnd));
        user.setTier(root.getDisplayTier());user.setPlanCode(root.getPlanCode());if(snapshot.subscription()!=null)user.setStatus(snapshot.subscription().getStatus());
        user.setCurrentPeriodStart(local(paid));user.setCurrentPeriodEnd(local(end));user.setQuotaPeriodStart(local(paid));user.setQuotaPeriodEnd(local(quotaEnd));user.setGraceEndAt(null);
        user.setCurrentPeriodTimeZone(DateTimeFormats.APP_ZONE.getId());user.setQuotaPeriodTimeZone(DateTimeFormats.APP_ZONE.getId());
        user.setSubscriptionPhase(IntroTrialPlans.PHASE_STANDARD);
        var admission=JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject().getAsJsonObject("recovery_admission");
        if(!"formal".equals(string(admission,"sourceKey"))&&user.getIntroTrialConvertedAt()==null)user.setIntroTrialConvertedAt(local(paid));
        var sourceProof=JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject().getAsJsonObject("source_provenance");
        boolean converted="verified_deferred_change".equals(string(sourceProof,"kind")) && Objects.equals(user.getPendingPlanCode(),root.getPlanCode());
        if(converted){user.setPendingPlanCode(null);user.setPendingEffectiveAt(null);}
        saveRecoveryUser(user,false,converted);
        endStudyPasses(root);
        var quota=quotaProvider==null?null:quotaProvider.getIfAvailable();if(quota==null)throw new IllegalStateException("BillingQuotaGateway unavailable");
        quota.resetFromPaidInvoiceAt(root.getClerkUserId(),root.getStripeSubscriptionId(),root.getPlanCode(),paid,quotaEnd,row.getStripeInvoiceId(),requiredBusinessTime(snapshot));
        quota.resumeEligibleAddonsAt(root.getClerkUserId(),root.getStripeSubscriptionId(),"recovery:"+row.getStripeInvoiceId()+":addons",requiredBusinessTime(snapshot));
        root.setGrantState("GRANTED");root.setAnchorSyncState("PENDING");
        planRenewal(root,snapshot,renewalScopeKnown);
    }
    /** Called under the user/root locks. Persist missing intents, never regrant or replace a frozen intent. */
    private void planRenewal(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryStripeGateway.Snapshot snapshot,boolean renewalScopeKnown){
        if(root.getEntitlementEndAt()==null || root.getEntitlementInvoiceId()==null || "CONFIRMED".equals(root.getAnchorSyncState())
                || actions.selectByRecovery(root.getId()).stream().anyMatch(a->Set.of("RELEASE_SCHEDULE","SHIFT_RENEWAL").contains(a.getActionType())))return;
        if("IN_PROGRESS".equals(root.getReviewState()) || root.getReviewReason()!=null
                && !Set.of("CONTRACT_CHANGED_AFTER_ADMISSION","RENEWAL_CONTRACT_READ_UNKNOWN","OLD_INVOICE_SCOPE_READ_UNKNOWN").contains(root.getReviewReason()))return;
        if(snapshot.subscription()==null || "canceled".equals(snapshot.subscription().getStatus())){
            root.setAnchorSyncState("REVIEW");review(root,"REMOTE_CANCELED_PAID_CYCLE_PRESERVED");return;
        }
        if(!requiredBusinessTime(snapshot).isBefore(instant(root.getEntitlementEndAt()))){
            root.setAnchorSyncState("REVIEW");review(root,"PAID_PERIOD_ELAPSED_BEFORE_RENEWAL_SYNC");return;
        }
        if(!renewalScopeKnown){root.setAnchorSyncState("REVIEW");reviewClose(root,"OLD_INVOICE_SCOPE_READ_UNKNOWN");return;}
        Contract latest;
        try{latest=contract(snapshot,admittedSource(root));}
        catch(RuntimeException metadataUnknown){root.setAnchorSyncState("REVIEW");review(root,"RENEWAL_CONTRACT_READ_UNKNOWN");return;}
        if(!samePaidRenewalContract(root,latest,snapshot.subscription())){root.setAnchorSyncState("REVIEW");review(root,"CONTRACT_CHANGED_AFTER_ADMISSION");return;}
        resolveRenewalContractReview(root);
        if(snapshot.subscription().getSchedule()!=null)
            addAction(root,"RELEASE_SCHEDULE","recovery:"+root.getId()+":release:"+snapshot.subscription().getSchedule(),snapshot.subscription().getSchedule(),Map.of("preserve_cancel_date",true),null,Instant.now());
        Instant end=instant(root.getEntitlementEndAt());
        addAction(root,"SHIFT_RENEWAL","recovery:"+root.getEntitlementInvoiceId()+":anchor:"+end.getEpochSecond(),root.getStripeSubscriptionId(),SubscriptionRecoveryStripeGateway.shiftParams(root.getEntitlementInvoiceId(),end),null,Instant.now());
        root.setAnchorSyncState("PENDING");
    }
    private void resolveRenewalContractReview(SubscriptionPaymentRecoveryEntity root){
        if(root.getReviewReason()==null)return;
        // updateById skips null fields; clear only this resolved technical review explicitly in the same transaction.
        int changed=recoveries.update(null,new LambdaUpdateWrapper<SubscriptionPaymentRecoveryEntity>()
                .eq(SubscriptionPaymentRecoveryEntity::getId,root.getId())
                .eq(SubscriptionPaymentRecoveryEntity::getVersion,root.getVersion())
                .eq(SubscriptionPaymentRecoveryEntity::getReviewReason,root.getReviewReason())
                .set(SubscriptionPaymentRecoveryEntity::getReviewState,"NONE")
                .set(SubscriptionPaymentRecoveryEntity::getReviewReason,null)
                .set(SubscriptionPaymentRecoveryEntity::getReviewEnteredAt,null)
                .set(SubscriptionPaymentRecoveryEntity::getReviewDueAt,null)
                .set(SubscriptionPaymentRecoveryEntity::getReviewNextFollowupAt,null));
        if(changed!=1)throw new IllegalStateException("RECOVERY_REVIEW_RESOLUTION_CONFLICT");
        root.setReviewState("NONE");root.setReviewReason(null);root.setReviewEnteredAt(null);root.setReviewDueAt(null);root.setReviewNextFollowupAt(null);
    }

    private static Instant requiredBusinessTime(SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        if (snapshot.businessNow() == null) throw new IllegalStateException("RECOVERY_BUSINESS_TIME_MISSING");
        return snapshot.businessNow();
    }
    private static boolean verifiedCash(SubscriptionRecoveryStripeGateway.Snapshot s) {
        var invoice=s.invoice();var pi=s.paymentIntent();var charge=s.charge();
        return invoice.getAmountPaid()!=null && invoice.getAmountPaid()>0 && !Boolean.TRUE.equals(invoice.getPaidOutOfBand())
                && (invoice.getStartingBalance()==null || invoice.getStartingBalance()>=0)
                && pi!=null && "succeeded".equals(pi.getStatus()) && Objects.equals(invoice.getPaymentIntent(),pi.getId())
                && Objects.equals(invoice.getCustomer(),pi.getCustomer()) && Objects.equals(invoice.getCurrency(),pi.getCurrency())
                && Objects.equals(invoice.getAmountPaid(),pi.getAmountReceived())
                && charge!=null && Objects.equals(pi.getLatestCharge(),charge.getId()) && "succeeded".equals(charge.getStatus())
                && Boolean.TRUE.equals(charge.getPaid()) && Boolean.TRUE.equals(charge.getCaptured())
                && Objects.equals(invoice.getCustomer(),charge.getCustomer()) && Objects.equals(invoice.getCurrency(),charge.getCurrency())
                && Objects.equals(invoice.getId(),charge.getInvoice()) && Objects.equals(pi.getId(),charge.getPaymentIntent())
                && Objects.equals(invoice.getAmountPaid(),charge.getAmountCaptured());
    }
    private boolean equivalentPaidLine(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryStripeGateway.Snapshot s){
        var saved=JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject();
        var lines=s.lines().stream().filter(l->!Boolean.TRUE.equals(l.getProration())).toList();
        if(lines.size()!=1)return false;var line=lines.get(0);var price=line.getPrice();
        return "subscription".equals(line.getType())&&price!=null&&price.getRecurring()!=null&&line.getPeriod()!=null
                &&saved.has("quantity")&&!saved.get("quantity").isJsonNull()&&line.getQuantity()!=null&&saved.get("quantity").getAsLong()==line.getQuantity()
                &&Objects.equals(root.getBillingInterval(),price.getRecurring().getInterval())&&root.getIntervalCount()!=null&&Objects.equals(root.getIntervalCount().longValue(),price.getRecurring().getIntervalCount())
                &&Objects.equals(string(saved,"price_id"),price.getId())&&Objects.equals(root.getCurrency(),s.invoice().getCurrency())&&Objects.equals(root.getCurrency(),line.getCurrency())
                &&(line.getSubscription()==null||Objects.equals(root.getStripeSubscriptionId(),line.getSubscription()))
                &&(string(saved,"subscription_item_id")==null||Objects.equals(string(saved,"subscription_item_id"),line.getSubscriptionItem()));
    }
    private void recordPaidOrder(SubscriptionPaymentRecoveryEntity root,SubscriptionPaymentRecoveryEntity row,SubscriptionRecoveryStripeGateway.Snapshot snapshot){
        var existing=orders.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getStripeInvoiceId,row.getStripeInvoiceId())
                .last("LIMIT 1"));
        // An absent invoice must not gap-lock the index before concurrent inserts.
        if (existing != null) {
            existing = orders.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getId, existing.getId()).last("FOR UPDATE"));
            if (existing == null || !Objects.equals(existing.getStripeInvoiceId(), row.getStripeInvoiceId()))
                throw incomplete(row.getStripeInvoiceId());
        }
        String payment = snapshot.invoice().getPaymentIntent();
        if (switched(root) || !replacements.selectByRecovery(root.getId()).isEmpty()) {
            if (existing != null) verifyOldOrder(root, row, existing, snapshot);
            if (existing == null || existing.getStripePaymentIntentId() == null) {
                if (!verifiedCash(snapshot)) payment = null;
                if (payment != null) {
                    checkPaymentAvailable(payment, existing);
                    if (existing != null) {
                        existing.setStripePaymentIntentId(payment);
                        orders.updateById(existing);
                    }
                }
            }
        }
        // A paid sibling event can observe the refund before the financial webhook.
        if (existing != null && !switched(root) && "completed".equals(existing.getStatus())
                && "PARTIAL".equals(row.getRefundState()) && verifiedCash(snapshot)) {
            verifyOldOrder(root, row, existing, snapshot);
            existing.setStatus("partially_refunded");
            orders.updateById(existing);
            return;
        }
        if(existing==null){existing=new RechargeOrderEntity();existing.setOrderNo("recovery_"+row.getStripeInvoiceId());existing.setOrderType("subscription");existing.setClerkUserId(root.getClerkUserId());existing.setPlanCode(root.getPlanCode());
            existing.setFeatureCode("subscription");existing.setPackageCode(root.getPlanCode());existing.setQuotaAmount(0L);
            existing.setStripeInvoiceId(row.getStripeInvoiceId());existing.setStripeSubscriptionId(row.getStripeSubscriptionId());existing.setStripePaymentIntentId(payment);
            existing.setCurrency(row.getCurrency());existing.setPriceCents(Math.toIntExact(row.getAmountPaidMinor()));existing.setStatus("FULL".equals(row.getRefundState())?"refunded":"PARTIAL".equals(row.getRefundState())?"partially_refunded":"OPEN".equals(row.getDisputeState())||"LOST".equals(row.getDisputeState())?"disputed":"completed");existing.setPaidAt(row.getPaidAt());
            existing.setBizContext(JSON.toJson(Map.of("payment_recovery_id",root.getId(),"original_invoice_id",row.getStripeInvoiceId())));orders.insert(existing);
        }else if(!Set.of("completed","refunded","partially_refunded","disputed","review_required","refund_pending").contains(existing.getStatus())){existing.setStatus("FULL".equals(row.getRefundState())?"refunded":"PARTIAL".equals(row.getRefundState())?"partially_refunded":"OPEN".equals(row.getDisputeState())||"LOST".equals(row.getDisputeState())?"disputed":"completed");existing.setPaidAt(row.getPaidAt());orders.updateById(existing);}
    }
    private void endStudyPasses(SubscriptionPaymentRecoveryEntity root){
        if(passes==null)return;
        var active=passes.selectList(new LambdaQueryWrapper<StudyPassEntity>().eq(StudyPassEntity::getClerkUserId,root.getClerkUserId()).in(StudyPassEntity::getStatus,List.of("active","pending")).last("FOR UPDATE"));
        for(var pass:active){Map<String,Object> payload=new LinkedHashMap<>();payload.put("original_status",pass.getStatus());payload.put("original_expires_at",pass.getExpiresAt()==null?null:DateTimeFormats.formatApi(pass.getExpiresAt()));
            pass.setStatus("superseded");passes.updateById(pass);payload.put("study_pass_id",pass.getId());payload.put("subscription_id",pass.getStripeSubscriptionId());payload.put("checkout_id",pass.getStripeCheckoutSessionId());
            addAction(root,"END_STUDY_PASS","recovery:"+root.getId()+":end-pass:"+pass.getId(),String.valueOf(pass.getId()),payload,null,Instant.now());}
    }
    private void skipRetries(SubscriptionPaymentRecoveryEntity root,String reason){
        for(var action:actions.selectByRecovery(root.getId()))if("RETRY_PAY".equals(action.getActionType())&&"READY".equals(action.getStatus())){action.setStatus("SKIPPED");action.setSkipReason(reason);actions.updateById(action);}
    }
    private void reviewClose(SubscriptionPaymentRecoveryEntity root, String reason) {
        if (activeReview(root) && "OLD_PAYMENT_AFTER_REPLACEMENT".equals(root.getReviewReason())) return;
        review(root, reason);
    }
    private void review(SubscriptionPaymentRecoveryEntity root,String reason){
        if(root.getReviewEnteredAt()==null){root.setReviewEnteredAt(DateTimeFormats.now());root.setReviewDueAt(reviewDue(root.getReviewEnteredAt()));}
        if(!"IN_PROGRESS".equals(root.getReviewState()))root.setReviewState("OPEN");root.setReviewReason(reason);
        if(root.getReviewNextFollowupAt()==null)root.setReviewNextFollowupAt(root.getReviewDueAt());
        if(root.getReviewAssignee()==null&&!config.getReviewAssignee().isBlank())root.setReviewAssignee(config.getReviewAssignee());
    }
    static LocalDateTime twoWorkingDays(LocalDateTime entered){
        LocalDateTime due=entered;int count=0;while(count<2){due=due.plusDays(1);if(due.getDayOfWeek()!=DayOfWeek.SATURDAY&&due.getDayOfWeek()!=DayOfWeek.SUNDAY)count++;}return due;
    }
    private void startClosing(SubscriptionPaymentRecoveryEntity root,String reason){
        if("PAID".equals(root.getStatus())&&root.getEntitlementInvoiceId()!=null)return;
        if(root.getCloseReason()==null)root.setCloseReason(reason);root.setStatus("CLOSING");skipRetries(root,"CLOSING");
    }
    private void closeIntents(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryStripeGateway.Snapshot snapshot,List<Invoice> invoices){
        var pendingReplacement=replacements.selectActive(root.getStripeSubscriptionId());
        if(pendingReplacement!=null){
            if("OPEN".equals(pendingReplacement.getState())&&pendingReplacement.getCheckoutSessionId()!=null)
                addAction(root,"EXPIRE_CHECKOUT","recovery:"+root.getId()+":expire:"+pendingReplacement.getCheckoutSessionId(),pendingReplacement.getCheckoutSessionId(),Map.of(),null,Instant.now());
            else review(root,"REPLACEMENT_RESULT_UNKNOWN_AT_CLOSE");
            return;
        }
        if(paymentInFlight(snapshot)||hasUncertainPayment(root,null)){reviewClose(root,"PAYMENT_IN_FLIGHT_AT_CLOSE");return;}
        boolean unprotected=false;
        for(var invoice:invoices)if(Set.of("draft","open","uncollectible").contains(invoice.getStatus())&&Boolean.TRUE.equals(invoice.getAutoAdvance())){
            addAction(root,"DISABLE_ADVANCE","recovery:"+invoice.getId()+":disable-advance",invoice.getId(),Map.of("auto_advance",false),null,Instant.now());unprotected=true;
        }
        if(unprotected)return;
        if(!"canceled".equals(snapshot.subscription().getStatus())){
            String schedule=snapshot.subscription().getSchedule();String type=schedule==null?"CANCEL_SUBSCRIPTION":"CANCEL_SCHEDULE";
            addAction(root,type,"recovery:"+root.getId()+":cancel:"+(schedule==null?root.getStripeSubscriptionId():schedule),schedule==null?root.getStripeSubscriptionId():schedule,SubscriptionRecoveryStripeGateway.cancelParams(),null,Instant.now());
        }
        boolean allClosed=true;
        for(var invoice:invoices){
            if(Set.of("paid","void").contains(invoice.getStatus()))continue;
            if(invoice.getAmountPaid()!=null&&invoice.getAmountPaid()>0){review(root,"PARTIAL_PAYMENT_FINANCIAL_REVIEW");continue;}
            if("draft".equals(invoice.getStatus())){
                if(Boolean.TRUE.equals(invoice.getAutoAdvance())){allClosed=false;addAction(root,"DISABLE_ADVANCE","recovery:"+invoice.getId()+":disable-advance",invoice.getId(),Map.of("auto_advance",false),null,Instant.now());}
                if(silentDraftCleanupVerified(root)){
                    var finalize=addAction(root,"FINALIZE_INVOICE","recovery:"+root.getId()+":FINALIZE_INVOICE:"+invoice.getId(),invoice.getId(),SubscriptionRecoveryStripeGateway.finalizeParams(),null,Instant.now());
                    // A target rejected before dispatch remains a protected draft for independent
                    // review (§8.2); it must not hold an otherwise closed unpaid account forever.
                    boolean deferred="SKIPPED".equals(finalize.getStatus())&&"SKIPPED_UNVERIFIED_TARGET".equals(finalize.getSkipReason())
                            &&Boolean.FALSE.equals(invoice.getAutoAdvance())&&Long.valueOf(0).equals(invoice.getAmountPaid());
                    if(deferred)reviewClose(root,"UNVERIFIED_OR_MIXED_INVOICE_CLOSE_TARGET");else allClosed=false;
                }else reviewClose(root,"SILENT_DRAFT_CLEANUP_UNVERIFIED");
            }else if(Set.of("open","uncollectible").contains(invoice.getStatus())){
                allClosed=false;addAction(root,"VOID_INVOICE","recovery:"+root.getId()+":VOID_INVOICE:"+invoice.getId(),invoice.getId(),Map.of(),null,Instant.now());
            }else{allClosed=false;reviewClose(root,"UNKNOWN_INVOICE_CLOSE_STATUS");}
        }
        if(allClosed&&"canceled".equals(snapshot.subscription().getStatus())){
            root.setAccountClosedAt(DateTimeFormats.now());root.setStatus("REPLACEMENT_PAID".equals(root.getCloseReason())?"SWITCHED":"DEADLINE".equals(root.getCloseReason())?"EXPIRED":"CANCELED");root.setNextReconcileAt(null);
            var user=users.selectByUserForUpdate(root.getClerkUserId());
            if(Objects.equals(user.getStripeSubscriptionId(),root.getStripeSubscriptionId())&&Objects.equals(user.getPaymentRecoveryId(),root.getId())){
                var quota=quotaProvider==null?null:quotaProvider.getIfAvailable();if(quota==null)throw new IllegalStateException("BillingQuotaGateway unavailable");
                quota.clearPlanQuotaAt(user.getClerkUserId(),root.getStripeSubscriptionId(),root.getPlanCode(),"recovery:"+root.getId()+":closed",requiredBusinessTime(snapshot));
                user.setTier("free");user.setPlanCode("free");user.setStatus("canceled");user.setStripeSubscriptionId(null);user.setGraceEndAt(null);
                user.setLastSyncedAt(LocalDateTime.now(ZoneOffset.UTC));
                saveRecoveryUser(user);
            }
        }
    }
    private boolean silentDraftCleanupVerified(SubscriptionPaymentRecoveryEntity root) {
        if(root.getContractSnapshot()==null)return false;
        var saved=JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject();var admission=saved.getAsJsonObject("recovery_admission");
        return admission!=null && admission.has("silentCleanupVerified") && admission.get("silentCleanupVerified").getAsBoolean();
    }
    private static boolean freshProtection(SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        return Boolean.FALSE.equals(snapshot.invoice().getAutoAdvance()) && snapshot.subscription().getPauseCollection()!=null
                && "keep_as_draft".equals(snapshot.subscription().getPauseCollection().getBehavior());
    }
    private static boolean reminderProviderEligible(SubscriptionRecoveryStripeGateway.Snapshot snapshot){
        var invoice=snapshot.invoice();var error=snapshot.paymentIntent()==null?null:snapshot.paymentIntent().getLastPaymentError();
        return Set.of("open","uncollectible").contains(invoice.getStatus()) && Long.valueOf(0).equals(invoice.getAmountPaid())
                && invoice.getAmountRemaining()!=null && invoice.getAmountRemaining()>0 && !"canceled".equals(snapshot.subscription().getStatus())
                && (error==null || !"insufficient_funds".equals(error.getDeclineCode()));
    }
    private static boolean paymentInFlight(SubscriptionRecoveryStripeGateway.Snapshot snapshot){
        var intent=snapshot.paymentIntent();var charge=snapshot.charge();
        if(intent!=null&&Set.of("processing","requires_capture").contains(intent.getStatus()))return true;
        if(isPaid(snapshot)||!Set.of("open","uncollectible").contains(snapshot.invoice().getStatus()))return false;
        return SubscriptionRecoveryStripeGateway.receiptPending(snapshot.invoice(),intent,charge);
    }
    private void repairProtection(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryStripeGateway.Snapshot snapshot){
        int version=root.getVersion()==null?0:root.getVersion();
        if(Boolean.TRUE.equals(snapshot.invoice().getAutoAdvance()))addAction(root,"DISABLE_ADVANCE","recovery:"+root.getStripeInvoiceId()+":disable-advance:repair:"+version,root.getStripeInvoiceId(),Map.of("auto_advance",false),null,Instant.now());
        if(snapshot.subscription().getPauseCollection()==null||!"keep_as_draft".equals(snapshot.subscription().getPauseCollection().getBehavior()))
            addAction(root,"PAUSE_COLLECTION","recovery:"+root.getId()+":pause:"+root.getStripeSubscriptionId()+":repair:"+version,root.getStripeSubscriptionId(),Map.of("pause_collection",Map.of("behavior","keep_as_draft")),null,Instant.now());
    }

    private void recordMailFailure(SubscriptionRecoveryActionEntity action, boolean missingUser) {
        var result=action.getResultJson()==null?Map.of():SubscriptionRecoveryStripeGateway.thaw(action.getResultJson());
        int failures=result.get("email_prepare_failures") instanceof Number previous ? previous.intValue()+1 : 1;
        boolean review=missingUser || failures>=3;
        var now=DateTimeFormats.now();
        var next=review ? now : now.plusMinutes(failures==1 ? 5 : 30);
        actions.recordMailPreparationFailure(action.getId(),action.getVersion(),failures,review?"REVIEW":"READY",
                missingUser?"CLERK_USER_NOT_FOUND":"MAIL_ADDRESS_UNAVAILABLE",next,now);
    }

    public void runDueAction(long actionId){
        var candidate=actions.selectById(actionId);if(candidate==null)return;
        var record=recoveries.selectById(candidate.getRecoveryId());if(record==null)return;
        if (retirePaidClose(candidate, record)) return;
        if("VERIFY_COLLECTION".equals(candidate.getActionType())){
            var owner=record.getOwnerRecoveryId()==null?record:recoveries.selectById(record.getOwnerRecoveryId());if(owner!=null)runCollectionCheck(candidate,owner);return;
        }
        if("UNKNOWN".equals(candidate.getStatus())||("DISPATCHING".equals(candidate.getStatus())&&candidate.getLeaseUntil()!=null&&!candidate.getLeaseUntil().isAfter(DateTimeFormats.now()))){reconcileUnknown(candidate,record);return;}
        if(!"READY".equals(candidate.getStatus()))return;
        if("SEND_EMAIL".equals(candidate.getActionType()) && candidate.getNextRunAt()!=null
                && candidate.getNextRunAt().isAfter(DateTimeFormats.now()))return;
        var root=record.getOwnerRecoveryId()==null?record:recoveries.selectById(record.getOwnerRecoveryId());if(root==null)return;
        var snapshot=stripe.readInvoice(root.getStripeInvoiceId());
        var invoices=stripe.listInvoices(root.getStripeSubscriptionId());
        // A read failure before claiming must leave the action READY. No write has been sent.
        Session expiryPage = replacementExpiry(candidate) && !expirySuperseded(expiryTarget(root, candidate))
                ? stripe.readCheckout(candidate.getTargetId()) : null;
        if(Set.of("RETRY_PAY","SHIFT_RENEWAL","RELEASE_SCHEDULE").contains(candidate.getActionType()))synchronizeConfirmedMethod(root,snapshot);
        SubscriptionRecoveryStripeGateway.Snapshot targetSnapshot=Set.of("VOID_INVOICE","FINALIZE_INVOICE","DISABLE_ADVANCE","RESTORE_ADVANCE").contains(candidate.getActionType())
                &&!candidate.getTargetId().equals(root.getStripeInvoiceId())?stripe.readInvoice(candidate.getTargetId()):snapshot;
        Contract currentContract=null;
        boolean incompleteContract=false;
        if(Set.of("SHIFT_RENEWAL","RELEASE_SCHEDULE","RETRY_PAY").contains(candidate.getActionType())){
            try{currentContract=contract(snapshot,admittedSource(root));}
            catch(IllegalStateException e){
                if(!Set.of("SHIFT_RENEWAL","RELEASE_SCHEDULE").contains(candidate.getActionType())
                        ||e.getMessage()==null||!e.getMessage().startsWith("RECOVERY_ADMISSION_UNKNOWN_SCHEDULE:"))throw e;
                incompleteContract=true;
            }
        }
        final Contract checked=currentContract;
        final boolean contractRecheckIncomplete=incompleteContract;
        boolean checkScheduledRenewal = cancellationAction(candidate) && settledRecovery(root)
                && snapshot.subscription() != null && snapshot.subscription().getSchedule() != null;
        var cancellation=cancellationTarget(candidate,snapshot);
        var customerBefore=cancellation!=null && !"canceled".equals(cancellation.status())?stripe.listCustomerInvoices(root.getStripeCustomerId()):List.<Invoice>of();
        var methodCustomer="UPDATE_METHOD".equals(candidate.getActionType())?stripe.readCustomer(root.getStripeCustomerId()):null;
        boolean windowPayment=Set.of("RETRY_PAY","CREATE_CHECKOUT","CANCEL_SUBSCRIPTION","CANCEL_SCHEDULE").contains(candidate.getActionType())&&windowHasInFlight(snapshot,invoices);
        String preparedEmail=null;
        if("SEND_EMAIL".equals(candidate.getActionType())&&config.isEmailEnabled()
                &&com.studyagent.infra.notification.BillingPaymentRecoveryEmailSender.eligible(root)
                &&reminderProviderEligible(snapshot) && !paymentInFlight(snapshot)
                &&!SubscriptionRecoveryStripeGateway.thaw(candidate.getPayloadJson()).containsKey("to")){
            try {
                preparedEmail=emailSender.prepare(root,new RecoveryPublicLinks(recoveries).emailUrl(root,frontendUrl));
            } catch (com.studyagent.service.domain.user.ClerkClient.UserNotFoundException missing) {
                recordMailFailure(candidate,true);
                return;
            } catch (com.studyagent.infra.notification.BillingPaymentRecoveryEmailSender.AddressUnavailableException unavailable) {
                recordMailFailure(candidate,false);
                return;
            }
        }
        final String frozenEmail=preparedEmail;
        var claimed=locked(root.getId(),(user,r)->{
            var action=actions.selectForUpdate(actionId);if(action==null||!"READY".equals(action.getStatus()))return null;
            Instant business=snapshot.businessNow();
            if(contractMutations!=null && Set.of("SHIFT_RENEWAL","RELEASE_SCHEDULE","SET_CANCEL_PREFERENCE","UPDATE_METHOD","CANCEL_SUBSCRIPTION","CANCEL_SCHEDULE").contains(action.getActionType())
                    && (action.getActionKey()==null || !action.getActionKey().contains(":end-pass:")) && contractMutations.inFlight(r.getStripeSubscriptionId(),true)){
                if("CLOSING".equals(r.getStatus())){repairProtection(r,snapshot);r.setProtectionState("PENDING");recoveries.updateById(r);}return null;
            }
            if(action.getNextRunAt()!=null&&instant(action.getNextRunAt()).isAfter("RETRY_PAY".equals(action.getActionType())?business:Instant.now()))return null;
            String skip=null;
            if("RETRY_PAY".equals(action.getActionType())){
                if(record.getOwnerRecoveryId()!=null)skip="SKIPPED_NON_PRIMARY";
                else if(!"OPEN_AUTO".equals(r.getStatus())||!Objects.equals(user.getPaymentRecoveryId(),r.getId())||!Objects.equals(user.getStripeSubscriptionId(),r.getStripeSubscriptionId())
                        ||!"open".equals(snapshot.invoice().getStatus())||snapshot.invoice().getAmountPaid()==null||snapshot.invoice().getAmountPaid()!=0||!automatic(snapshot))skip="SKIPPED_TERMINAL";
                else if(!config.isAutomaticPayEnabled())skip="SKIPPED_DISABLED";
                else{
                    var history=replacements.selectByRecovery(r.getId());
                    boolean covered=history.stream().anyMatch(x->SubscriptionRecoveryPolicy.pauseCovers(instant(action.getScheduledAt()),instant(x.getPausedAt()),instant(x.getClosedAt())));
                    if(covered)skip="SKIPPED_REPLACEMENT";
                    else if(!SubscriptionRecoveryPolicy.withinDispatchWindow(instant(action.getScheduledAt()),business,instant(r.getDeadlineAt()),config.getDispatchToleranceSeconds()))skip="SKIPPED_LATE";
                    else if(!freshProtection(snapshot)){r.setProtectionState("PENDING");repairProtection(r,snapshot);recoveries.updateById(r);return null;}
                    else if(!"ACTIVE".equals(r.getProtectionState())||windowPayment||replacements.selectActive(r.getStripeSubscriptionId())!=null||hasUncertainPayment(r,action.getId())||methodSyncPending(r))return null;
                    else if(!sameContract(r,checked)){review(r,"CONTRACT_CHANGED_BEFORE_RETRY");r.setStatus("OPEN_MANUAL");recoveries.updateById(r);skip="SKIPPED_CONTRACT_CHANGED";}
                }
            }else if("RESTORE_ADVANCE".equals(action.getActionType())){
                if(!collectionRepairPermitted(user,r,action,targetSnapshot))skip="SKIPPED_NEW_RECOVERY_OR_UNVERIFIED_SCOPE";
                else if(Boolean.TRUE.equals(targetSnapshot.invoice().getAutoAdvance())){action.setStatus("SUCCEEDED");actions.updateById(action);return null;}
            }else if("PAUSE_COLLECTION".equals(action.getActionType())){
                if(r.getAccountClosedAt()!=null || "PAID".equals(r.getStatus()) && (!currentRecovery(user,r) || obsoletePause(r,action,snapshot)))skip="SKIPPED_SUPERSEDED";
            }else if("UPDATE_METHOD".equals(action.getActionType())){
                var params=SubscriptionRecoveryStripeGateway.thaw(action.getPayloadJson());String method=Objects.toString(params.get("default_payment_method"),"");
                String resource=Objects.toString(params.get("resource"),"");
                if(!Objects.equals(user.getPaymentRecoveryId(),r.getId()) || !Objects.equals(user.getStripeSubscriptionId(),r.getStripeSubscriptionId()) || r.getAccountClosedAt()!=null
                        || !Set.of("OPEN_AUTO","OPEN_MANUAL","PAID").contains(r.getStatus()))skip="SKIPPED_TERMINAL";
                else if(methodCustomer==null || !Objects.equals(r.getStripeCustomerId(),methodCustomer.getId()) || methodCustomer.getInvoiceSettings()==null
                        || !Objects.equals(method,methodCustomer.getInvoiceSettings().getDefaultPaymentMethod()))skip="SKIPPED_SUPERSEDED";
                else if(actions.selectByRecovery(r.getId()).stream().anyMatch(a->!Objects.equals(a.getId(),action.getId()) && "UPDATE_METHOD".equals(a.getActionType()) && Set.of("DISPATCHING","UNKNOWN","REVIEW").contains(a.getStatus())))return null;
                else if("schedule".equals(resource)){
                    var schedule=snapshot.schedule();
                    if(schedule==null || !Objects.equals(action.getTargetId(),schedule.getId()))skip="SKIPPED_SUPERSEDED";
                    else if(schedulePhaseMethodConflict(snapshot,method)){review(r,"PAYMENT_METHOD_SCHEDULE_SYNC_REQUIRES_REVIEW");recoveries.updateById(r);skip="SKIPPED_CONTRACT_CHANGED";}
                }else if(snapshot.subscription().getSchedule()!=null){
                    var schedule=snapshot.schedule();
                    String scheduleMethod=schedule==null||schedule.getDefaultSettings()==null?null:schedule.getDefaultSettings().getDefaultPaymentMethod();
                    if(schedulePhaseMethodConflict(snapshot,method)){review(r,"PAYMENT_METHOD_SCHEDULE_SYNC_REQUIRES_REVIEW");recoveries.updateById(r);skip="SKIPPED_CONTRACT_CHANGED";}
                    else if(!Objects.equals(method,scheduleMethod))return null;
                }
                else if("invoice".equals(params.get("resource")) && !"open".equals(targetSnapshot.invoice().getStatus()))skip="SKIPPED_TERMINAL";
            }else if("SET_CANCEL_PREFERENCE".equals(action.getActionType())){
                var saved=r.getContractSnapshot()==null?new JsonObject():JsonParser.parseString(r.getContractSnapshot()).getAsJsonObject();
                var intent=saved.getAsJsonObject("cancellation_intent");
                if(intent==null || !Objects.equals(action.getActionKey(),string(intent,"action_key")) || !Objects.equals(user.getPaymentRecoveryId(),r.getId())
                        || !Objects.equals(user.getStripeSubscriptionId(),r.getStripeSubscriptionId()))skip="SKIPPED_SUPERSEDED";
                else if(actions.selectByRecovery(r.getId()).stream().anyMatch(a->!Objects.equals(a.getId(),action.getId()) && "SET_CANCEL_PREFERENCE".equals(a.getActionType()) && Set.of("DISPATCHING","UNKNOWN","REVIEW").contains(a.getStatus())))return null;
                else if(!Objects.equals(r.getStripeSubscriptionId(),action.getTargetId())
                        || snapshot.subscription()==null || !Objects.equals(r.getStripeSubscriptionId(),snapshot.subscription().getId())
                        || (snapshot.subscription().getSchedule()!=null && !checkScheduledRenewal) || "canceled".equals(snapshot.subscription().getStatus())
                        || (Boolean.FALSE.equals(SubscriptionRecoveryStripeGateway.thaw(action.getPayloadJson()).get("cancel_at_period_end"))
                            && !BillingPricingService.canResumeWithoutSchedule(snapshot.subscription()))){review(r,"CANCELLATION_PREFERENCE_REQUIRES_MANUAL_SYNC");recoveries.updateById(r);skip="SKIPPED_REMOTE_CONTRACT";}
                else if (openDebt(r) && cancellationAction(action) && !freshProtection(snapshot)) {
                    repairProtection(r,snapshot);
                    r.setProtectionState("PENDING");
                    recoveries.updateById(r);
                }
            }else if(replacementExpiry(action)){
                // The original invoice can queue expiry just before the replacement wins.
                var replacement = expiryTarget(r, action);
                if (expirySuperseded(replacement)) skip = "SKIPPED_SUPERSEDED";
                else {
                    String observed = expiryObservation(r, action, replacement, expiryPage);
                    if (!"OPEN".equals(observed)) {
                        action.setStatus("UNKNOWN".equals(observed) ? "REVIEW" : observed);
                        if ("SKIPPED".equals(observed)) action.setSkipReason("SKIPPED_SUPERSEDED");
                        if ("REVIEW".equals(action.getStatus())) {
                            action.setLastError("CHECKOUT_STATE_UNVERIFIED");
                            if (!activeReview(r)) {
                                review(r, "CHECKOUT_STATE_UNVERIFIED");
                                recoveries.updateById(r);
                            }
                        }
                        actions.updateById(action);
                        return null;
                    }
                }
            }else if("CREATE_CHECKOUT".equals(action.getActionType())){
                boolean eligible=Set.of("OPEN_AUTO","OPEN_MANUAL").contains(r.getStatus())&&Objects.equals(user.getPaymentRecoveryId(),r.getId())&&Objects.equals(user.getStripeSubscriptionId(),r.getStripeSubscriptionId())
                        &&"ACTIVE".equals(r.getProtectionState())&&snapshot.businessNow().isBefore(instant(r.getDeadlineAt()))&&!isPaid(snapshot)&&snapshot.invoice().getAmountPaid()!=null&&snapshot.invoice().getAmountPaid()==0;
                if(!eligible){
                    skip="SKIPPED_TERMINAL";
                    String orderNo=metadata(JsonParser.parseString(action.getPayloadJson()).getAsJsonObject(),"order_no");var replacement=replacements.selectByOrder(orderNo);
                    if(replacement!=null&&replacement.getCheckoutSessionId()==null&&action.getFirstDispatchedAt()==null){replacement.setState("CANCELED");replacement.setActiveSubscriptionKey(null);replacement.setClosedAt(DateTimeFormats.now());replacements.updateById(replacement);}
                }else if(!freshProtection(snapshot)){r.setProtectionState("PENDING");repairProtection(r,snapshot);recoveries.updateById(r);return null;}
                else if(windowPayment||hasUncertainPayment(r,null))return null;
                else if (!canDispatchReplacement(user,r,snapshot,action)) {
                    action.setStatus("REVIEW");
                    action.setLastError("REPLACEMENT_CONTRACT_UNVERIFIED");
                    actions.updateById(action);
                    if (!activeReview(r)) {
                        review(r,"REPLACEMENT_CONTRACT_UNVERIFIED");
                        recoveries.updateById(r);
                    }
                    return null;
                }
            }else if(Set.of("SHIFT_RENEWAL","RELEASE_SCHEDULE").contains(action.getActionType())){
                if(actions.selectByRecovery(r.getId()).stream().anyMatch(a->"SET_CANCEL_PREFERENCE".equals(a.getActionType()) && Set.of("READY","DISPATCHING","UNKNOWN","REVIEW").contains(a.getStatus())))return null;
                if(!currentRecovery(user,r))skip="SKIPPED_SUPERSEDED";
                else if(r.getEntitlementEndAt()!=null && !snapshot.businessNow().isBefore(instant(r.getEntitlementEndAt()))){r.setAnchorSyncState("REVIEW");review(r,"PAID_PERIOD_ELAPSED_BEFORE_RENEWAL_SYNC");recoveries.updateById(r);skip="SKIPPED_ELAPSED_PAID_PERIOD";}
                else if(methodSyncPending(r))return null;
                else if(contractRecheckIncomplete){
                    r.setAnchorSyncState("REVIEW");review(r,"RENEWAL_CONTRACT_RECHECK_INCOMPLETE");recoveries.updateById(r);
                    action.setStatus("REVIEW");action.setLastError("RECOVERY_ADMISSION_UNKNOWN_SCHEDULE");actions.updateById(action);return null;
                }
                else if(!"PAID".equals(r.getStatus())||!"GRANTED".equals(r.getGrantState())||"canceled".equals(snapshot.subscription().getStatus())||!samePaidRenewalContract(r,checked,snapshot.subscription())){
                    r.setAnchorSyncState("REVIEW");review(r,"RENEWAL_CONTRACT_OR_CANCEL_REVIEW");recoveries.updateById(r);skip="SKIPPED_CONTRACT_CHANGED";
                }else if("SHIFT_RENEWAL".equals(action.getActionType())){
                    if(snapshot.subscription().getSchedule()!=null)return null;
                    if(!freshProtection(snapshot)){repairProtection(r,snapshot);r.setProtectionState("PENDING");recoveries.updateById(r);return null;}
                    boolean unprotected=invoices.stream().anyMatch(i->Set.of("draft","open","uncollectible").contains(i.getStatus())&&Boolean.TRUE.equals(i.getAutoAdvance()));
                    if(unprotected){for(var invoice:invoices)if(Boolean.TRUE.equals(invoice.getAutoAdvance())&&Set.of("draft","open","uncollectible").contains(invoice.getStatus()))
                        addAction(r,"DISABLE_ADVANCE","recovery:"+invoice.getId()+":disable-advance",invoice.getId(),Map.of("auto_advance",false),null,Instant.now());return null;}
                }
            }else if("DISABLE_ADVANCE".equals(action.getActionType())){
                // A protection intent frozen while the invoice was still collectible must not be
                // dispatched after finalize/void completed it: Stripe rejects updates on a void
                // invoice, which would open a human review for a no-op.
                if(Set.of("paid","void").contains(targetSnapshot.invoice().getStatus()))skip="SKIPPED_TERMINAL";
            }else if(invoiceClose(action)){
                var target = closeTarget(r, action, targetSnapshot);
                if (target == CloseTarget.MISMATCH) skip = "SKIPPED_WRONG_SUBSCRIPTION";
                else if ("PAID".equals(r.getStatus()) && genuineNextCycle(r,targetSnapshot)) skip = "SKIPPED_NEW_BILLING_CYCLE";
                else if (target == CloseTarget.PAID) skip = "SKIPPED_TERMINAL";
                else if (targetSnapshot.invoice().getAmountPaid()==null || targetSnapshot.invoice().getAmountPaid()>0
                        || paymentInFlight(targetSnapshot) || "paid".equals(targetSnapshot.invoice().getStatus())) {
                    if (!activeReview(r)) {
                        review(r,"PAYMENT_DURING_INVOICE_CLOSE");
                        recoveries.updateById(r);
                    }
                    return null;
                }
                else if("void".equals(targetSnapshot.invoice().getStatus()))skip="SKIPPED_TERMINAL";
                else if(!equivalentPaidLine(r,targetSnapshot) && !RecoveryInvoiceCloseScope.paidTrialRollover(r,targetSnapshot)
                        && !(isTechnicalInvoice(r,targetSnapshot.invoice().getId()) && Long.valueOf(0).equals(targetSnapshot.invoice().getAmountDue()) && "subscription_update".equals(targetSnapshot.invoice().getBillingReason()))){
                    reviewClose(r,"UNVERIFIED_OR_MIXED_INVOICE_CLOSE_TARGET");if("PAID".equals(r.getStatus()))r.setAnchorSyncState("REVIEW");recoveries.updateById(r);skip="SKIPPED_UNVERIFIED_TARGET";
                }else if("FINALIZE_INVOICE".equals(action.getActionType()) && (!silentDraftCleanupVerified(r) || !Boolean.FALSE.equals(SubscriptionRecoveryStripeGateway.thaw(action.getPayloadJson()).get("auto_advance")))){
                    reviewClose(r,"SILENT_DRAFT_CLEANUP_UNVERIFIED");recoveries.updateById(r);skip="SKIPPED_UNVERIFIED_SILENCE";
                }
            }else if(Set.of("CANCEL_SUBSCRIPTION","CANCEL_SCHEDULE").contains(action.getActionType())){
                boolean passCleanup=action.getActionKey()!=null&&action.getActionKey().contains(":end-pass:");
                if(!passCleanup&&(!"CLOSING".equals(r.getStatus())||r.getCloseReason()==null))skip="SKIPPED_TERMINAL";
                else if(!passCleanup&&(windowPayment||hasUncertainPayment(r,null)))return null;
                else if(cancellation!=null && "canceled".equals(cancellation.status())){action.setStatus("SUCCEEDED");actions.updateById(action);return null;}
            }
            if("DISABLE_ADVANCE".equals(action.getActionType()) && "PAID".equals(r.getStatus()) && genuineNextCycle(r,targetSnapshot))skip="SKIPPED_NEW_BILLING_CYCLE";
            if("SEND_EMAIL".equals(action.getActionType())){
                if(!Objects.equals(candidate.getVersion(),action.getVersion()))return null;
                if(!config.isEmailEnabled())skip="SKIPPED_DISABLED";
                else if(!com.studyagent.infra.notification.BillingPaymentRecoveryEmailSender.eligible(r) || !reminderProviderEligible(snapshot) || !currentRecovery(user,r))skip="SKIPPED_TERMINAL";
                else if(paymentInFlight(snapshot) || hasUncertainPayment(r,null) || replacements.selectActive(r.getStripeSubscriptionId())!=null)return null;
                else if(!"ACTIVE".equals(r.getProtectionState()))return null;
                else if(frozenEmail!=null){action.setPayloadJson(frozenEmail);actions.updateById(action);}
            }
            if(skip!=null){action.setStatus("SKIPPED");action.setSkipReason(skip);actions.updateById(action);return null;}
            String token=UUID.randomUUID().toString();int version=action.getVersion()==null?0:action.getVersion();LocalDateTime real=DateTimeFormats.now();
            // Due comparison uses business time for retry slots, provider leases always use real elapsed time.
            LocalDateTime due="RETRY_PAY".equals(action.getActionType())?local(business):real;
            if(actions.claim(actionId,version,token,real.plusSeconds(config.getLeaseSeconds()),due)!=1)return null;
            action.setVersion(version+1);action.setLeaseToken(token);action.setStatus("DISPATCHING");action.setLeaseUntil(real.plusSeconds(config.getLeaseSeconds()));
            Map<String,Object> pre=action.getResultJson()==null?new LinkedHashMap<>():new LinkedHashMap<>(SubscriptionRecoveryStripeGateway.thaw(action.getResultJson()));pre.put("before_charge_id",snapshot.charge()==null?null:snapshot.charge().getId());pre.put("before_latest_invoice",snapshot.subscription().getLatestInvoice());pre.put("before_invoice_ids",invoices.stream().map(Invoice::getId).toList());
            if(cancellation!=null){
                pre.put("cancel_target_subscription_id",cancellation.subscriptionId());
                pre.put("before_other_collection",customerBefore.stream().filter(i->i.getId()!=null && Objects.equals(r.getStripeCustomerId(),i.getCustomer()) && user.getStripeSubscriptionId()!=null
                        && Objects.equals(user.getStripeSubscriptionId(),i.getSubscription()) && !Objects.equals(cancellation.subscriptionId(),i.getSubscription()) && Boolean.TRUE.equals(i.getAutoAdvance()) && Set.of("draft","open").contains(i.getStatus()))
                        .map(i->Map.of("invoice_id",i.getId(),"subscription_id",i.getSubscription(),"auto_advance",true)).toList());
            }
            if(actions.markDispatched(actionId,version+1,token,real,JSON.toJson(pre))!=1)throw new IllegalStateException("Recovery action lost lease before dispatch");
            action.setFirstDispatchedAt(real);action.setResultJson(JSON.toJson(pre));
            if(cancellation!=null)queueCollectionCheck(r,action);
            return action;
        });
        if(claimed==null)return;
        SubscriptionRecoveryStripeGateway.WriteResult result;
        boolean ended = false;
        try{
            if (cancellationAction(claimed) && cancelFollowingRenewal(root, snapshot.subscription(), claimed.getActionKey())) {
                ended = true;
                result = new SubscriptionRecoveryStripeGateway.WriteResult("SUCCEEDED", null, null, null);
            } else if (checkScheduledRenewal) {
                // Only the verified B28 handoff may touch a scheduled subscription.
                throw pendingCancellation();
            } else if(Set.of("SEND_EMAIL","CAPTURE_FAILURE","NOTIFY_INTERNAL_FAILURE","NOTIFY_REVIEW","END_STUDY_PASS").contains(claimed.getActionType()))result=executeApplicationAction(claimed,root);
            else if (replacementExpiry(claimed)) result = expireReplacement(root, claimed, expiryPage);
            else result=stripe.execute(claimed);
            if (!ended && "SET_CANCEL_PREFERENCE".equals(claimed.getActionType())
                    && ("DECLINED".equals(result.state()) || "SUCCEEDED".equals(result.state())
                        && (!(result.object() instanceof Subscription updated) || !preferenceMatches(claimed, updated)))) {
                result = new SubscriptionRecoveryStripeGateway.WriteResult("UNKNOWN", result.requestId(),
                        "CANCELLATION_UNCONFIRMED", null);
            }
            if (!ended && cancellationAction(claimed) && "SUCCEEDED".equals(result.state()) && settledRecovery(root)) {
                if (!(result.object() instanceof Subscription updated) || !Boolean.TRUE.equals(updated.getCancelAtPeriodEnd()))
                    throw pendingCancellation();
                ended = cancelFollowingRenewal(root, updated, claimed.getActionKey());
            }
        }catch(RuntimeException e){result=new SubscriptionRecoveryStripeGateway.WriteResult("UNKNOWN",null,e.getClass().getSimpleName(),null);}
        completeAction(claimed,root,result,snapshot);
        if (ended) return;
        if(immediateResponse.get()!=null&&result.object()!=null)immediateResponse.get().accept(result.object());
        if(!Set.of("CREATE_PORTAL","CAPTURE_FAILURE","NOTIFY_INTERNAL_FAILURE","NOTIFY_REVIEW").contains(claimed.getActionType()))reconcile(root.getId());
    }
    private boolean retirePaidClose(SubscriptionRecoveryActionEntity candidate, SubscriptionPaymentRecoveryEntity record) {
        if (!invoiceClose(candidate) || !("READY".equals(candidate.getStatus()) || "UNKNOWN".equals(candidate.getStatus())
                || "DISPATCHING".equals(candidate.getStatus()))) return false;
        if (closeTarget(record, candidate, null) != CloseTarget.PAID) return false;
        return locked(record.getId(), (user, root) -> {
            var action = actions.selectForUpdate(candidate.getId());
            if (action == null || !invoiceClose(action)) return true;
            boolean expired = "DISPATCHING".equals(action.getStatus()) && action.getLeaseUntil() != null
                    && !action.getLeaseUntil().isAfter(DateTimeFormats.now());
            if (!expired && !"UNKNOWN".equals(action.getStatus()) && !"READY".equals(action.getStatus())) return true;
            if (closeTarget(root, action, null) != CloseTarget.PAID) return false;
            action.setStatus("SKIPPED");
            action.setSkipReason("SKIPPED_TERMINAL");
            action.setLeaseToken(null);
            action.setLeaseUntil(null);
            actions.updateById(action);
            return true;
        });
    }

    private static boolean invoiceClose(SubscriptionRecoveryActionEntity action) {
        return "VOID_INVOICE".equals(action.getActionType()) || "FINALIZE_INVOICE".equals(action.getActionType());
    }

    private enum CloseTarget { MISMATCH, PAID, UNSETTLED }

    // The remote read precedes the member and recovery locks. A callback may have
    // committed meanwhile. A paid parent is not evidence that a child is paid.
    private CloseTarget closeTarget(SubscriptionPaymentRecoveryEntity root, SubscriptionRecoveryActionEntity action,
                                    SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        String id = action.getTargetId();
        if (id == null || id.isBlank() || !Objects.equals(action.getRecoveryId(), root.getId())) return CloseTarget.MISMATCH;
        if (snapshot != null && (!id.equals(snapshot.invoice().getId())
                || !Objects.equals(root.getStripeCustomerId(), snapshot.invoice().getCustomer())
                || !Objects.equals(root.getStripeSubscriptionId(), snapshot.invoice().getSubscription()))) return CloseTarget.MISMATCH;
        boolean primary = id.equals(root.getStripeInvoiceId());
        var row = primary ? root : recoveries.selectByInvoice(id);
        // A verified rollover draft need not have its own recovery row.
        if (!primary && row != null && (!root.getId().equals(row.getOwnerRecoveryId())
                || !id.equals(row.getStripeInvoiceId())
                || !Objects.equals(root.getClerkUserId(), row.getClerkUserId())
                || !Objects.equals(root.getStripeCustomerId(), row.getStripeCustomerId())
                || !Objects.equals(root.getStripeSubscriptionId(), row.getStripeSubscriptionId()))) return CloseTarget.MISMATCH;
        if (row != null && "paid".equals(row.getStripeInvoiceStatus()) && Long.valueOf(0).equals(row.getAmountRemainingMinor()))
            return CloseTarget.PAID;
        return snapshot != null && isPaid(snapshot) ? CloseTarget.PAID : CloseTarget.UNSETTLED;
    }

    private static boolean preserveActionReview(SubscriptionPaymentRecoveryEntity root, SubscriptionRecoveryActionEntity action) {
        return activeReview(root) && ("CREATE_CHECKOUT".equals(action.getActionType()) || replacementExpiry(action) || invoiceClose(action)
                || ("OLD_PAYMENT_AFTER_REPLACEMENT".equals(root.getReviewReason())
                    && ("CANCEL_SUBSCRIPTION".equals(action.getActionType()) || "CANCEL_SCHEDULE".equals(action.getActionType()))));
    }

    private static boolean replacementExpiry(SubscriptionRecoveryActionEntity action) {
        return "EXPIRE_CHECKOUT".equals(action.getActionType())
                && (action.getActionKey() == null || !action.getActionKey().contains(":end-pass:"));
    }

    private SubscriptionRecoveryReplacementEntity expiryTarget(SubscriptionPaymentRecoveryEntity root,
            SubscriptionRecoveryActionEntity action) {
        String sessionId = action.getTargetId();
        if (sessionId == null || sessionId.isBlank() || !root.getId().equals(action.getRecoveryId())) return null;
        var replacement = replacements.selectBySession(sessionId);
        return replacement != null && sessionId.equals(replacement.getCheckoutSessionId())
                && root.getId().equals(replacement.getRecoveryId())
                && root.getClerkUserId().equals(replacement.getClerkUserId())
                && root.getStripeSubscriptionId().equals(replacement.getOldSubscriptionId()) ? replacement : null;
    }

    private static boolean expirySuperseded(SubscriptionRecoveryReplacementEntity replacement) {
        return replacement != null && ("PAID".equals(replacement.getState()) || "EXPIRED".equals(replacement.getState()));
    }

    private static boolean activeReview(SubscriptionPaymentRecoveryEntity root) {
        return "OPEN".equals(root.getReviewState()) || "IN_PROGRESS".equals(root.getReviewState());
    }

    // Only a matching open, unpaid page is actionable. A completed page is never proof of fulfillment.
    private static String expiryObservation(SubscriptionPaymentRecoveryEntity root, SubscriptionRecoveryActionEntity action,
            SubscriptionRecoveryReplacementEntity replacement, Session page) {
        if (replacement == null || page == null || !action.getTargetId().equals(page.getId())
                || !"subscription".equals(page.getMode()) || !root.getStripeCustomerId().equals(page.getCustomer())
                || page.getClientReferenceId() != null && !root.getClerkUserId().equals(page.getClientReferenceId())
                || replacement.getNewSubscriptionId() != null && !replacement.getNewSubscriptionId().equals(page.getSubscription())
                || replacement.getOrderNo() == null || page.getMetadata() == null) return "UNKNOWN";
        var expected = Map.of("order_no", replacement.getOrderNo(), "purchase_type", "subscription_replacement",
                "recovery_id", String.valueOf(root.getId()), "clerk_user_id", root.getClerkUserId(),
                "old_subscription_id", root.getStripeSubscriptionId());
        if (!page.getMetadata().entrySet().containsAll(expected.entrySet())) return "UNKNOWN";
        if ("complete".equals(page.getStatus()) && "paid".equals(page.getPaymentStatus())) return "SKIPPED";
        if ("unpaid".equals(page.getPaymentStatus())) {
            if ("expired".equals(page.getStatus())) return "SUCCEEDED";
            if ("open".equals(page.getStatus()) && ("OPEN".equals(replacement.getState())
                    || "UNKNOWN".equals(replacement.getState()))) return "OPEN";
        }
        return "UNKNOWN";
    }

    private SubscriptionRecoveryStripeGateway.WriteResult expireReplacement(
            SubscriptionPaymentRecoveryEntity root, SubscriptionRecoveryActionEntity action, Session page) {
        var result = stripe.expireReplacement(action, page);
        if (!"FAILED".equals(result.state())) return result;
        // Payment may have completed between the read and the write. Retain the rejected request ID.
        String state;
        try {
            page = stripe.readCheckout(action.getTargetId());
            state = expiryObservation(root, action, expiryTarget(root, action), page);
        } catch (RuntimeException unavailable) {
            state = "UNKNOWN";
            page = null;
        }
        if ("OPEN".equals(state)) return result;
        return new SubscriptionRecoveryStripeGateway.WriteResult(state, result.requestId(), result.error(),
                "UNKNOWN".equals(state) ? null : page);
    }

    private CancellationTarget cancellationTarget(SubscriptionRecoveryActionEntity action,SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        if("CANCEL_SUBSCRIPTION".equals(action.getActionType())){
            var sub=Objects.equals(action.getTargetId(),snapshot.subscription().getId())?snapshot.subscription():stripe.readSubscription(action.getTargetId());
            if(sub==null || !Objects.equals(sub.getCustomer(),snapshot.invoice().getCustomer()))throw incomplete(action.getTargetId());
            return new CancellationTarget(sub.getId(),sub.getStatus());
        }
        if("CANCEL_SCHEDULE".equals(action.getActionType())){
            var schedule=snapshot.schedule()!=null && Objects.equals(action.getTargetId(),snapshot.schedule().getId())?snapshot.schedule():stripe.readSchedule(action.getTargetId());
            if(schedule==null)throw incomplete(action.getTargetId());return new CancellationTarget(schedule.getSubscription(),schedule.getStatus());
        }
        return null;
    }
    private void queueCollectionCheck(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryActionEntity cancellation) {
        if(cancellation==null || cancellation.getResultJson()==null)return;
        var proof=SubscriptionRecoveryStripeGateway.thaw(cancellation.getResultJson());
        if(!(proof.get("before_other_collection") instanceof List<?> captures) || captures.isEmpty())return;
        addAction(root,"VERIFY_COLLECTION","recovery:"+cancellation.getId()+":verify-other-collection",root.getStripeCustomerId(),Map.of("cancel_action_id",cancellation.getId()),null,Instant.now());
    }
    private void runCollectionCheck(SubscriptionRecoveryActionEntity candidate,SubscriptionPaymentRecoveryEntity root) {
        var claimed=locked(root.getId(),(u,r)->{
            var action=actions.selectForUpdate(candidate.getId());if(action==null || !Set.of("READY","UNKNOWN","DISPATCHING").contains(action.getStatus()))return null;
            var now=DateTimeFormats.now();int version=action.getVersion()==null?0:action.getVersion();String token=UUID.randomUUID().toString();
            if(actions.claimCollectionCheck(action.getId(),version,token,now.plusSeconds(config.getLeaseSeconds()),now)!=1)return null;
            action.setStatus("DISPATCHING");action.setVersion(version+1);action.setLeaseToken(token);action.setLeaseUntil(now.plusSeconds(config.getLeaseSeconds()));
            if(action.getFirstDispatchedAt()==null)action.setFirstDispatchedAt(now);
            if(actions.markDispatched(action.getId(),action.getVersion(),token,now,"{}")!=1)throw new IllegalStateException("Collection check lost lease");return action;
        });
        if(claimed==null)return;
        String outcome="UNKNOWN",error=null,followupOutcome="WAITING_FOR_CANCEL_RESULT";boolean scopeRead=false;
        try{
            var params=SubscriptionRecoveryStripeGateway.thaw(claimed.getPayloadJson());
            if(!(params.get("cancel_action_id") instanceof Number id))throw incomplete(claimed.getActionKey());
            var source=actions.selectById(id.longValue());
            if(source==null || !Objects.equals(root.getId(),source.getRecoveryId()) || !Set.of("CANCEL_SUBSCRIPTION","CANCEL_SCHEDULE").contains(source.getActionType()))throw incomplete(claimed.getActionKey());
            if("SUCCEEDED".equals(source.getStatus())){
                if(source.getResultJson()==null || !(SubscriptionRecoveryStripeGateway.thaw(source.getResultJson()).get("before_other_collection") instanceof List<?> captures) || captures.isEmpty())throw incomplete(claimed.getActionKey());
                registerCollectionRepairs(root,source);scopeRead=true;followupOutcome="READ_AND_REGISTERED";outcome="SUCCEEDED";
            }
            else if("FAILED".equals(source.getStatus())){followupOutcome="CANCEL_FAILED_NO_OWN_WRITE";outcome="SUCCEEDED";}
            else if("REVIEW".equals(source.getStatus())){
                locked(root.getId(),(u,r)->{review(r,"OTHER_SUBSCRIPTION_COLLECTION_CANCEL_RESULT_UNVERIFIED");recoveries.updateById(r);return null;});followupOutcome="MANUAL_CANCEL_RESULT_REVIEW";outcome="SUCCEEDED";
            }
        }catch(RuntimeException unavailable){error=unavailable.getClass().getSimpleName();}
        final String status=outcome,readError=error,followup=followupOutcome;final boolean readComplete=scopeRead;
        locked(root.getId(),(u,r)->{
            var action=actions.selectForUpdate(claimed.getId());
            if(action==null || !"DISPATCHING".equals(action.getStatus()) || !Objects.equals(action.getVersion(),claimed.getVersion()) || !Objects.equals(action.getLeaseToken(),claimed.getLeaseToken()))return null;
            var result=new LinkedHashMap<String,Object>();result.put("collection_scope_read_complete",readComplete);result.put("followup_outcome",followup);result.put("error",readError);
            if(actions.complete(action.getId(),action.getVersion(),action.getLeaseToken(),status,JSON.toJson(result),DateTimeFormats.now())==1
                    && "UNKNOWN".equals(status) && !SubscriptionRecoveryPolicy.canReplayUnknown(instant(action.getFirstDispatchedAt()),Instant.now())){
                review(r,"OTHER_SUBSCRIPTION_COLLECTION_READ_UNAVAILABLE");recoveries.updateById(r);
            }
            return null;
        });
    }
    private void registerCollectionRepairs(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryActionEntity cancellation) {
        if(cancellation.getResultJson()==null)return;
        var before=SubscriptionRecoveryStripeGateway.thaw(cancellation.getResultJson());
        if(!(before.get("before_other_collection") instanceof List<?> captures) || captures.isEmpty())return;
        var after=stripe.listCustomerInvoices(root.getStripeCustomerId());
        locked(root.getId(),(user,r)->{
            var source=actions.selectForUpdate(cancellation.getId());if(source==null || !"SUCCEEDED".equals(source.getStatus()))return null;
            var proof=SubscriptionRecoveryStripeGateway.thaw(source.getResultJson());
            for(var capture:captures){
                if(!(capture instanceof Map<?,?> prior))continue;String id=Objects.toString(prior.get("invoice_id"),null),sub=Objects.toString(prior.get("subscription_id"),null);
                if(!Objects.equals(user.getStripeSubscriptionId(),sub) || Objects.equals(sub,proof.get("cancel_target_subscription_id")))continue;
                var invoice=after.stream().filter(i->Objects.equals(id,i.getId()) && Objects.equals(sub,i.getSubscription()) && Objects.equals(r.getStripeCustomerId(),i.getCustomer())).findFirst().orElse(null);
                if(invoice==null || !Boolean.FALSE.equals(invoice.getAutoAdvance()) || !Set.of("draft","open").contains(invoice.getStatus()))continue;
                if(!"SUCCEEDED".equals(proof.get("provider_state"))){
                    review(r,"OTHER_SUBSCRIPTION_COLLECTION_REQUIRES_REVIEW");recoveries.updateById(r);continue;
                }
                String key="recovery:"+source.getId()+":restore-advance:"+id;
                var repair=addAction(r,"RESTORE_ADVANCE",key,id,Map.of("auto_advance",true,"metadata",Map.of("payment_recovery_restore_action",key)),null,Instant.now());
                if("READY".equals(repair.getStatus()) && repair.getResultJson()==null){repair.setResultJson(JSON.toJson(Map.of("cause_action_id",source.getId(),"expected_subscription_id",sub)));actions.updateById(repair);}
            }
            return null;
        });
    }
    private boolean collectionRepairPermitted(UserSubscriptionEntity user,SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryActionEntity action,SubscriptionRecoveryStripeGateway.Snapshot target) {
        if(action.getResultJson()==null)return false;var binding=SubscriptionRecoveryStripeGateway.thaw(action.getResultJson());String expected=Objects.toString(binding.get("expected_subscription_id"),null);
        if(!(binding.get("cause_action_id") instanceof Number sourceId) || expected==null || !Objects.equals(user.getStripeSubscriptionId(),expected)
                || !Objects.equals(target.invoice().getSubscription(),expected) || !Objects.equals(target.invoice().getCustomer(),root.getStripeCustomerId())
                || target.subscription()==null || !Objects.equals(target.subscription().getId(),expected) || target.subscription().getPauseCollection()!=null
                || !Set.of("active","trialing","past_due").contains(Objects.toString(target.subscription().getStatus(),"")) || !Set.of("draft","open").contains(target.invoice().getStatus()))return false;
        var current=access.resolveForUpdate(user.getClerkUserId(),expected);if(current==null || current.locked())return false;
        var source=actions.selectForUpdate(sourceId.longValue());
        if(source==null || !Objects.equals(root.getId(),source.getRecoveryId()) || !"SUCCEEDED".equals(source.getStatus()) || !Set.of("CANCEL_SUBSCRIPTION","CANCEL_SCHEDULE").contains(source.getActionType()))return false;
        var proof=SubscriptionRecoveryStripeGateway.thaw(source.getResultJson());if(!"SUCCEEDED".equals(proof.get("provider_state")) || Objects.equals(expected,proof.get("cancel_target_subscription_id")))return false;
        return proof.get("before_other_collection") instanceof List<?> list && list.stream().anyMatch(v->v instanceof Map<?,?> item && Boolean.TRUE.equals(item.get("auto_advance")) && Objects.equals(action.getTargetId(),item.get("invoice_id")) && Objects.equals(expected,item.get("subscription_id")));
    }
    private boolean hasUncertainPayment(SubscriptionPaymentRecoveryEntity root,Long exclude){
        return actions.selectByRecovery(root.getId()).stream().anyMatch(a->!Objects.equals(exclude,a.getId())&&"RETRY_PAY".equals(a.getActionType())&&Set.of("DISPATCHING","UNKNOWN","REVIEW").contains(a.getStatus()));
    }
    // Only paid renewal synchronization may accept a locally confirmed cancellation. Retry charging
    // still requires the original contract, and a custom cancellation date must never be moved.
    private boolean samePaidRenewalContract(SubscriptionPaymentRecoveryEntity root, Contract current, Subscription sub) {
        if (sameContract(root, current)) return true;
        if (current == null || !"PAID".equals(root.getStatus()) || !"GRANTED".equals(root.getGrantState())
                || !Objects.equals(root.getStripeSubscriptionId(), sub.getId())
                || sub.getCancelAt() == null || !sub.getCancelAt().equals(sub.getCurrentPeriodEnd())) return false;
        var saved = JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject();
        var admission = saved.getAsJsonObject("recovery_admission");
        if (!"RENEW".equals(string(admission, "cancelMode")) || !"NO_SCHEDULE".equals(string(admission, "scheduleClass"))
                || !current.classification().matchesBeforePeriodEndCancellation(string(admission, "contractHash"))) return false;
        var intent = saved.getAsJsonObject("cancellation_intent");
        var action = verifiedCancellationAction(actions, root, intent);
        return action != null && "SUCCEEDED".equals(action.getStatus()) && intent.get("requested").getAsBoolean();
    }

    private boolean sameContract(SubscriptionPaymentRecoveryEntity root,Contract current){
        if(current==null)return false;
        var admission=JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject().getAsJsonObject("recovery_admission");
        if(Objects.equals(string(admission,"contractHash"),current.classification().contractHash()))return true;
        boolean released=actions.selectByRecovery(root.getId()).stream().anyMatch(a->"RELEASE_SCHEDULE".equals(a.getActionType())&&"SUCCEEDED".equals(a.getStatus()));
        var now=JsonParser.parseString(current.json()).getAsJsonObject().getAsJsonObject("recovery_admission");
        if(released&&"NO_SCHEDULE".equals(string(now,"scheduleClass"))&&Objects.equals(string(admission,"cancelMode"),string(now,"cancelMode"))
                &&Objects.equals(root.getPlanCode(),current.plan().getPlanCode())&&Objects.equals(string(JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject(),"price_id"),current.priceId()))return true;
        return "EQUIVALENT_SCHEDULE".equals(string(admission,"scheduleClass"))
                && "EQUIVALENT_SCHEDULE".equals(string(now,"scheduleClass"))
                && Objects.equals(string(admission,"cancelMode"),string(now,"cancelMode"))
                && RecoveryContractClassifier.sameEffectiveContract(admission.getAsJsonObject("scheduleContract"),now.getAsJsonObject("scheduleContract"));
    }

    private SubscriptionRecoveryStripeGateway.Snapshot readFailedClose(SubscriptionRecoveryActionEntity action,
                                                                         SubscriptionRecoveryStripeGateway.WriteResult result) {
        if (!invoiceClose(action) || !("FAILED".equals(result.state()) || "UNKNOWN".equals(result.state()))) return null;
        try {
            return stripe.readInvoice(action.getTargetId());
        } catch (RuntimeException unavailable) {
            // Keep the original response and request ID. Never blindly repeat a write.
            return null;
        }
    }
    // Only a first, explicit validation rejection plus a complete, empty customer lookup
    // can release a reservation. Transport failures and historic generic errors stay held.
    private String rejectedEmptyCheckout(SubscriptionRecoveryActionEntity claimed, SubscriptionPaymentRecoveryEntity root,
                                         SubscriptionRecoveryStripeGateway.WriteResult result) {
        if (!"CREATE_CHECKOUT".equals(claimed.getActionType()) || !"FAILED".equals(result.state())
                || result.error()==null || !result.error().startsWith("checkout_rejected:")
                || result.requestId()==null || result.object()!=null || claimed.getPayloadJson()==null) return null;
        try {
            var payload = JsonParser.parseString(claimed.getPayloadJson()).getAsJsonObject();
            String number = metadata(payload, "order_no");
            if (number == null || number.isBlank() || root.getStripeCustomerId()==null
                    || !root.getStripeCustomerId().equals(string(payload,"customer"))
                    || !"subscription".equals(string(payload,"mode"))
                    || !"subscription_replacement".equals(metadata(payload,"purchase_type"))
                    || !String.valueOf(root.getId()).equals(metadata(payload,"recovery_id"))
                    || !root.getClerkUserId().equals(metadata(payload,"clerk_user_id"))
                    || !root.getStripeSubscriptionId().equals(metadata(payload,"old_subscription_id"))) return null;
            return stripe.findCheckout(root.getStripeCustomerId(), number)==null ? number : null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private boolean closeRejectedReplacement(SubscriptionPaymentRecoveryEntity root, SubscriptionRecoveryActionEntity action,
                                             String number) {
        if (!"CREATE_CHECKOUT".equals(action.getActionType()) || !root.getId().equals(action.getRecoveryId())
                || !Integer.valueOf(1).equals(action.getTransportAttempts()) || action.getFirstDispatchedAt()==null
                || !root.getStripeCustomerId().equals(action.getTargetId())
                || !("recovery-replacement:"+number+":create").equals(action.getActionKey())
                || action.getPaymentIntentId()!=null || action.getChargeId()!=null)
            return false;
        var replacement = replacements.selectByOrder(number);
        if (replacement == null || !root.getId().equals(replacement.getRecoveryId())
                || !root.getClerkUserId().equals(replacement.getClerkUserId())
                || !root.getStripeSubscriptionId().equals(replacement.getOldSubscriptionId())
                || !root.getStripeSubscriptionId().equals(replacement.getActiveSubscriptionKey())
                || !("CREATING".equals(replacement.getState()) || "UNKNOWN".equals(replacement.getState()))
                || replacement.getCheckoutSessionId()!=null || replacement.getNewSubscriptionId()!=null
                || replacement.getClosedAt()!=null || !number.equals(replacement.getOrderNo())) return false;
        var order = orders.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getOrderNo, number).last("FOR UPDATE"));
        if (order==null || !"pending".equals(order.getStatus()) || !"subscription_replacement".equals(order.getOrderType())
                || !number.equals(order.getOrderNo()) || !root.getClerkUserId().equals(order.getClerkUserId())
                || !Objects.equals(replacement.getTargetPlanCode(),order.getTargetPlanCode())
                || order.getStripeSessionId()!=null || order.getStripeSubscriptionId()!=null || order.getPaidAt()!=null
                || order.getStripeInvoiceId()!=null || order.getStripePaymentIntentId()!=null) return false;
        order.setStatus("failed");
        order.setFailureReason("replacement_checkout_rejected");
        replacement.setState("CANCELED");
        replacement.setActiveSubscriptionKey(null);
        replacement.setClosedAt(DateTimeFormats.now());
        if (orders.updateById(order)!=1 || replacements.updateById(replacement)!=1) throw incomplete(number);
        // Existing recovery/review, original invoice and retry policy are owned by the normal reconciler.
        return true;
    }

    private void completeAction(SubscriptionRecoveryActionEntity claimed,SubscriptionPaymentRecoveryEntity before,SubscriptionRecoveryStripeGateway.WriteResult result){
        completeAction(claimed,before,result,null);
    }
    private void completeAction(SubscriptionRecoveryActionEntity claimed,SubscriptionPaymentRecoveryEntity before,SubscriptionRecoveryStripeGateway.WriteResult result,SubscriptionRecoveryStripeGateway.Snapshot beforeSnapshot){
        var closeReadback = readFailedClose(claimed, result);
        String rejected = rejectedEmptyCheckout(claimed, before, result);
        locked(before.getId(),(user,root)->{
            var action=actions.selectForUpdate(claimed.getId());
            if(action==null||!"DISPATCHING".equals(action.getStatus())||!Objects.equals(action.getLeaseToken(),claimed.getLeaseToken())||!Objects.equals(action.getVersion(),claimed.getVersion()))return null;
            var details=action.getResultJson()==null?new LinkedHashMap<String,Object>():new LinkedHashMap<>(SubscriptionRecoveryStripeGateway.thaw(action.getResultJson()));
            boolean mail="SEND_EMAIL".equals(action.getActionType());
            boolean firstReceipt = action.getProviderRequestId()==null;
            if(!mail)action.setProviderRequestId(result.requestId());
            if(mail)details.put("provider_message_id",result.requestId());
            // The token/version CAS below owns all result fields; no stale worker may persist them.
            details.put("provider_request_id",mail?null:result.requestId());details.put("provider_state",result.state());details.put("error",result.error());
            if(result.object() instanceof com.stripe.model.billingportal.Session portal)details.put("portal_session_id",portal.getId());
            if(result.object() instanceof Session session){details.put("checkout_session_id",session.getId());details.put("subscription_id",session.getSubscription());}
            if(result.object() instanceof Charge charge){details.put("charge_id",charge.getId());if(charge.getPaymentIntent()!=null)details.put("payment_intent_id",charge.getPaymentIntent());}
            if(result.object() instanceof PaymentIntent intent){details.put("payment_intent_id",intent.getId());details.put("charge_id",intent.getLatestCharge());}
            if(result.object() instanceof Invoice invoice){details.put("payment_intent_id",invoice.getPaymentIntent());details.put("charge_id",invoice.getCharge());}
            if(result.object() instanceof Subscription sub){details.put("subscription_id",sub.getId());details.put("latest_invoice",sub.getLatestInvoice());details.put("trial_end",sub.getTrialEnd());}
            String status="DECLINED".equals(result.state())?"SUCCEEDED":result.state();
            if ("FAILED".equals(status) || "UNKNOWN".equals(status)) {
                if (replacementExpiry(action) && expirySuperseded(expiryTarget(root, action))) status = "SKIPPED";
                if (invoiceClose(action) && closeTarget(root, action, closeReadback) == CloseTarget.PAID) status = "SKIPPED";
            }
            if ("SUCCEEDED".equals(status) && cancellationAction(action) && result.object() instanceof Subscription sub)
                recordPaymentCutoff(details, root, sub);
            if(actions.complete(action.getId(),action.getVersion(),action.getLeaseToken(),status,JSON.toJson(details),DateTimeFormats.now())!=1)return null;
            if("RETRY_PAY".equals(action.getActionType()) && "DECLINED".equals(result.state()) && beforeSnapshot!=null){
                var intent=result.object() instanceof PaymentIntent pi?pi:new PaymentIntent();
                if(intent.getId()==null)intent.setId(beforeSnapshot.invoice().getPaymentIntent());
                if(intent.getLastPaymentError()==null){var error=new StripeError();error.setDeclineCode(result.error());intent.setLastPaymentError(error);}
                Charge failed=result.object() instanceof Charge charge?charge:null;
                if(failed==null && intent.getLatestCharge()!=null){failed=new Charge();failed.setId(intent.getLatestCharge());}
                var receipt=new SubscriptionRecoveryStripeGateway.Snapshot(beforeSnapshot.invoice(),beforeSnapshot.subscription(),beforeSnapshot.schedule(),beforeSnapshot.lines(),intent,failed,beforeSnapshot.businessNow());
                var event=syntheticEvent("recovery-api-decline:"+action.getId(),"invoice.payment_failed",root.getStripeInvoiceId());
                if(!"PAID".equals(root.getStatus()) && root.getAccountClosedAt()==null){
                    setFailure(root,receipt,event);if(!automatic(receipt)){root.setStatus("OPEN_MANUAL");skipRetries(root,"MANUAL_ONLY");}
                }
                action.setResultJson(JSON.toJson(details));failureActions(root,receipt,event,action,failed);recoveries.updateById(root);
            }
            if("SUCCEEDED".equals(status) && result.object() instanceof Subscription sub && "SET_CANCEL_PREFERENCE".equals(action.getActionType()) && currentRecovery(user,root)){
                user.setCancelAtPeriodEnd(sub.getCancelAtPeriodEnd());saveRecoveryUser(user);
            }

            if(result.object() instanceof Session session&&"CREATE_CHECKOUT".equals(action.getActionType())){
                String order=string(JsonParser.parseString(action.getPayloadJson()).getAsJsonObject().getAsJsonObject("metadata"),"order_no");var replacement=replacements.selectByOrder(order);
                if(replacement==null)throw incomplete(session.getId());
                verifySessionBinding(replacement,session);
                if (acceptsCheckoutUpdate(replacement)) {
                    replacement.setCheckoutSessionId(session.getId());
                    replacement.setNewSubscriptionId(session.getSubscription());
                    replacement.setExpiresAt(local(epoch(session.getExpiresAt())));
                    replacement.setState("open".equals(session.getStatus()) && "unpaid".equals(session.getPaymentStatus())
                            ? "OPEN" : "PROCESSING");
                    replacements.updateById(replacement);
                }
                var recharge=orders.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>().eq(RechargeOrderEntity::getOrderNo,order));if(recharge!=null)bindReplacementPage(recharge,session);
            }
            if (rejected!=null && firstReceipt && Objects.equals(action.getPayloadJson(),claimed.getPayloadJson())
                    && closeRejectedReplacement(root,action,rejected)) return null;
            if("FAILED".equals(status) && !preserveActionReview(root, action)){
                review(root,"REMOTE_ACTION_FAILED:"+action.getActionType());
                if("SHIFT_RENEWAL".equals(action.getActionType()))root.setAnchorSyncState("REVIEW");
                recoveries.updateById(root);
            }
            if("UNKNOWN".equals(status)){root.setNextReconcileAt(DateTimeFormats.now().plusMinutes(1));recoveries.updateById(root);}
            return null;
        });
    }
    private void reconcileUnknownReminder(SubscriptionRecoveryActionEntity candidate,SubscriptionPaymentRecoveryEntity root) {
        var snapshot=stripe.readInvoice(root.getStripeInvoiceId());
        applyInvoice(root,snapshot,syntheticEvent("mail-reconcile:"+candidate.getId(),"invoice.reconciled",root.getStripeInvoiceId()));
        var claimed=locked(root.getId(),(user,r)->{
            var action=actions.selectForUpdate(candidate.getId());if(action==null)return null;
            LocalDateTime now=DateTimeFormats.now();
            if("DISPATCHING".equals(action.getStatus())){
                if(action.getLeaseUntil()!=null && action.getLeaseUntil().isAfter(now))return null;
                action.setStatus("UNKNOWN");action.setLeaseToken(null);action.setLeaseUntil(null);actions.updateById(action);
            }
            if(!"UNKNOWN".equals(action.getStatus()))return null;
            if(!config.isEmailEnabled() || !com.studyagent.infra.notification.BillingPaymentRecoveryEmailSender.eligible(r) || !reminderProviderEligible(snapshot)
                    || !Objects.equals(user.getPaymentRecoveryId(),r.getId()) || !Objects.equals(user.getStripeSubscriptionId(),r.getStripeSubscriptionId())){
                action.setStatus("SKIPPED");action.setSkipReason("SKIPPED_NO_FURTHER_REMINDER");actions.updateById(action);return null;
            }
            // Reserve a minute for transport. The original first dispatch is never reset.
            Instant first=instant(action.getFirstDispatchedAt());
            if(first==null || !instant(now).plusSeconds(60).isBefore(first.plusSeconds(86400))){
                action.setStatus("REVIEW");action.setLastError("EMAIL_DELIVERY_UNKNOWN_AFTER_IDEMPOTENCY_WINDOW");actions.updateById(action);
                Map<String,Object> notice=new LinkedHashMap<>();notice.put("reason","email_delivery_unknown");notice.put("assignee",config.getReviewAssignee());notice.put("due_at",DateTimeFormats.formatApi(now));
                addAction(r,"NOTIFY_REVIEW",action.getActionKey()+":delivery-review",r.getStripeInvoiceId(),notice,null,Instant.now());return null;
            }
            if(paymentInFlight(snapshot) || hasUncertainPayment(r,null) || replacements.selectActive(r.getStripeSubscriptionId())!=null)return null;
            if(action.getUpdatedAt()!=null && action.getUpdatedAt().isAfter(now.minusSeconds(60)))return null;
            String token=UUID.randomUUID().toString();int version=action.getVersion()==null?0:action.getVersion();
            if(actions.claimUnknownMail(action.getId(),version,token,now.plusSeconds(config.getLeaseSeconds()),now)!=1)return null;
            action.setVersion(version+1);action.setStatus("DISPATCHING");action.setLeaseToken(token);action.setLeaseUntil(now.plusSeconds(config.getLeaseSeconds()));
            var proof=action.getResultJson()==null?new LinkedHashMap<String,Object>():new LinkedHashMap<>(SubscriptionRecoveryStripeGateway.thaw(action.getResultJson()));proof.put("email_transport_replay_at",instant(now).toString());
            if(actions.markDispatched(action.getId(),action.getVersion(),token,now,JSON.toJson(proof))!=1)throw new IllegalStateException("Reminder replay lost its lease");
            action.setResultJson(JSON.toJson(proof));return action;
        });
        if(claimed!=null){
            var sent=emailSender.send(claimed.getPayloadJson(),claimed.getProviderIdempotencyKey());
            completeAction(claimed,root,new SubscriptionRecoveryStripeGateway.WriteResult(sent.state(),sent.messageId(),sent.error(),null));
        }
    }
    private void reconcileUnknown(SubscriptionRecoveryActionEntity candidate,SubscriptionPaymentRecoveryEntity record){
        var root=record.getOwnerRecoveryId()==null?record:recoveries.selectById(record.getOwnerRecoveryId());if(root==null)return;
        if (replacementExpiry(candidate) && expirySuperseded(expiryTarget(root, candidate))) {
            // A confirmed local receipt survives provider outages. Never displace a live worker.
            boolean settled = locked(root.getId(), (user, current) -> {
                var action = actions.selectForUpdate(candidate.getId());
                if (action == null || !replacementExpiry(action)) return true;
                boolean expiredLease = "DISPATCHING".equals(action.getStatus()) && action.getLeaseUntil() != null
                        && !action.getLeaseUntil().isAfter(DateTimeFormats.now());
                if (!expiredLease && !"UNKNOWN".equals(action.getStatus())) return true;
                if (!expirySuperseded(expiryTarget(current, action))) return false;
                action.setStatus("SKIPPED");
                action.setSkipReason("SKIPPED_SUPERSEDED");
                action.setLeaseToken(null);
                action.setLeaseUntil(null);
                actions.updateById(action);
                return true;
            });
            if (settled) return;
        }
        if("SEND_EMAIL".equals(candidate.getActionType())){reconcileUnknownReminder(candidate,root);return;}
        if("END_STUDY_PASS".equals(candidate.getActionType())){
            boolean eligible=locked(root.getId(),(u,r)->{var a=actions.selectForUpdate(candidate.getId());return a!=null && ("UNKNOWN".equals(a.getStatus()) || "DISPATCHING".equals(a.getStatus()) && a.getLeaseUntil()!=null && !a.getLeaseUntil().isAfter(DateTimeFormats.now()));});
            if(!eligible)return;
            executeApplicationAction(candidate,root);
            locked(root.getId(),(u,r)->{var a=actions.selectForUpdate(candidate.getId());if(a!=null && Set.of("UNKNOWN","DISPATCHING").contains(a.getStatus())){a.setStatus("SUCCEEDED");a.setLeaseToken(null);a.setLeaseUntil(null);actions.updateById(a);}return null;});return;
        }
        if(Set.of("CAPTURE_FAILURE","NOTIFY_INTERNAL_FAILURE","NOTIFY_REVIEW").contains(candidate.getActionType())){
            locked(root.getId(),(u,r)->{
                var action=actions.selectForUpdate(candidate.getId());if(action==null)return null;
                if("DISPATCHING".equals(action.getStatus()) && action.getLeaseUntil()!=null && action.getLeaseUntil().isAfter(DateTimeFormats.now()))return null;
                if(Set.of("DISPATCHING","UNKNOWN").contains(action.getStatus())){
                    action.setStatus(action.getFirstDispatchedAt()==null || !SubscriptionRecoveryPolicy.canReplayUnknown(instant(action.getFirstDispatchedAt()),Instant.now())?"REVIEW":"UNKNOWN");
                    action.setLeaseToken(null);action.setLeaseUntil(null);actions.updateById(action);
                }
                return null;
            });return;
        }
        var snapshot=stripe.readInvoice(root.getStripeInvoiceId());
        var target=Set.of("DISABLE_ADVANCE","FINALIZE_INVOICE","VOID_INVOICE","UPDATE_METHOD","RESTORE_ADVANCE").contains(candidate.getActionType())
                && !Objects.equals(candidate.getTargetId(),root.getStripeSubscriptionId()) && !Objects.equals(candidate.getTargetId(),root.getStripeInvoiceId())
                ?stripe.readInvoice(candidate.getTargetId()):snapshot;
        var createdCheckout="CREATE_CHECKOUT".equals(candidate.getActionType())?readUnknownCheckout(candidate,root):null;
        var expiredCheckout="EXPIRE_CHECKOUT".equals(candidate.getActionType())?stripe.readCheckout(candidate.getTargetId()):null;
        var released="RELEASE_SCHEDULE".equals(candidate.getActionType())?stripe.readSchedule(candidate.getTargetId()):null;
        var canceledSub="CANCEL_SUBSCRIPTION".equals(candidate.getActionType())
                ?Objects.equals(candidate.getTargetId(),root.getStripeSubscriptionId())?snapshot.subscription():stripe.readSubscription(candidate.getTargetId()):null;
        var canceledSchedule="CANCEL_SCHEDULE".equals(candidate.getActionType())?stripe.readSchedule(candidate.getTargetId()):null;
        boolean endedRenewal = cancellationAction(candidate)
                && (confirmedPaidEnd(root, snapshot.subscription())
                    || cancelFollowingRenewal(root, snapshot.subscription(), candidate.getActionKey()));
        locked(root.getId(),(u,r)->{
            var action=actions.selectForUpdate(candidate.getId());if(action==null)return null;
            if("DISPATCHING".equals(action.getStatus())){if(action.getLeaseUntil()!=null&&action.getLeaseUntil().isAfter(DateTimeFormats.now()))return null;action.setStatus("UNKNOWN");action.setLeaseToken(null);action.setLeaseUntil(null);actions.updateById(action);}
            if(!"UNKNOWN".equals(action.getStatus()))return null;
            if (replacementExpiry(action)) {
                var replacement = expiryTarget(r, action);
                String observed = expirySuperseded(replacement) ? "SKIPPED" : expiryObservation(r, action, replacement, expiredCheckout);
                if ("SKIPPED".equals(observed)) {
                    action.setStatus("SKIPPED");
                    action.setSkipReason("SKIPPED_SUPERSEDED");
                    actions.updateById(action);
                    return null;
                }
                if ("SUCCEEDED".equals(observed)) {
                    action.setStatus("SUCCEEDED");
                    actions.updateById(action);
                    return null;
                }
            }
            if (invoiceClose(action)) {
                var observed = closeTarget(r, action, target);
                if (observed == CloseTarget.PAID || (observed != CloseTarget.MISMATCH
                        && "FINALIZE_INVOICE".equals(action.getActionType()) && "void".equals(target.invoice().getStatus()))) {
                    action.setStatus("SKIPPED");
                    action.setSkipReason("SKIPPED_TERMINAL");
                    actions.updateById(action);
                    return null;
                }
                if (observed == CloseTarget.MISMATCH) {
                    action.setStatus("REVIEW");
                    actions.updateById(action);
                    if (!activeReview(r)) {
                        review(r, "UNVERIFIED_OR_MIXED_INVOICE_CLOSE_TARGET");
                        recoveries.updateById(r);
                    }
                    return null;
                }
            }
            boolean confirmed=switch(action.getActionType()){
                case "RESTORE_ADVANCE" -> Objects.equals(action.getTargetId(),target.invoice().getId()) && Boolean.TRUE.equals(target.invoice().getAutoAdvance()) && target.invoice().getMetadata()!=null && Objects.equals(action.getActionKey(),target.invoice().getMetadata().get("payment_recovery_restore_action"));
                case "DISABLE_ADVANCE" -> Objects.equals(action.getTargetId(),target.invoice().getId())&&Objects.equals(r.getStripeSubscriptionId(),target.invoice().getSubscription())&&Boolean.FALSE.equals(target.invoice().getAutoAdvance());
                case "FINALIZE_INVOICE" -> Objects.equals(action.getTargetId(),target.invoice().getId()) && "open".equals(target.invoice().getStatus()) && !Boolean.TRUE.equals(target.invoice().getAutoAdvance());
                case "VOID_INVOICE" -> Objects.equals(action.getTargetId(),target.invoice().getId()) && "void".equals(target.invoice().getStatus());
                case "UPDATE_METHOD" -> {
                    var params=SubscriptionRecoveryStripeGateway.thaw(action.getPayloadJson());String resource=Objects.toString(params.get("resource"),"");String method=Objects.toString(params.get("default_payment_method"),"");
                    yield !method.isEmpty() && ("subscription".equals(resource) && Objects.equals(action.getTargetId(),snapshot.subscription().getId()) && method.equals(snapshot.subscription().getDefaultPaymentMethod())
                            || "invoice".equals(resource) && Objects.equals(action.getTargetId(),target.invoice().getId()) && method.equals(target.invoice().getDefaultPaymentMethod()));
                }
                case "CREATE_CHECKOUT" -> createdCheckout!=null;
                case "EXPIRE_CHECKOUT" -> !replacementExpiry(action) && expiredCheckout!=null && Objects.equals(action.getTargetId(),expiredCheckout.getId()) && "expired".equals(expiredCheckout.getStatus());
                case "RETRY_PAY" -> Objects.equals(action.getTargetId(),snapshot.invoice().getId()) && isPaid(snapshot) && verifiedCash(snapshot);
                case "RELEASE_SCHEDULE" -> released!=null && "released".equals(released.getStatus()) && Objects.equals(released.getReleasedSubscription(),r.getStripeSubscriptionId()) && snapshot.subscription().getSchedule()==null;
                case "PAUSE_COLLECTION" -> snapshot.subscription().getPauseCollection()!=null&&"keep_as_draft".equals(snapshot.subscription().getPauseCollection().getBehavior());
                case "SET_CANCEL_PREFERENCE" -> endedRenewal || preferenceMatches(action, snapshot.subscription());
                case "CANCEL_SUBSCRIPTION" -> canceledSub!=null && Objects.equals(action.getTargetId(),canceledSub.getId()) && "canceled".equals(canceledSub.getStatus());
                case "CANCEL_SCHEDULE" -> canceledSchedule!=null && Objects.equals(action.getTargetId(),canceledSchedule.getId()) && "canceled".equals(canceledSchedule.getStatus());
                case "SHIFT_RENEWAL" -> r.getEntitlementEndAt()!=null && snapshot.subscription().getPauseCollection()==null
                        && Objects.equals(snapshot.subscription().getTrialEnd(),DateTimeFormats.toEpochSecond(r.getEntitlementEndAt()))
                        && Objects.equals(snapshot.subscription().getCurrentPeriodEnd(),DateTimeFormats.toEpochSecond(r.getEntitlementEndAt()));
                default -> false;
            };
            if(confirmed){
                if(createdCheckout!=null){
                    var details=action.getResultJson()==null?new LinkedHashMap<String,Object>():new LinkedHashMap<>(SubscriptionRecoveryStripeGateway.thaw(action.getResultJson()));details.put("checkout_session_id",createdCheckout.getId());details.put("confirmed_by_read",true);action.setResultJson(JSON.toJson(details));
                    var replacement=replacements.selectByOrder(createdCheckout.getMetadata().get("order_no"));
                    verifySessionBinding(replacement,createdCheckout);
                    if (acceptsCheckoutUpdate(replacement)) {
                        replacement.setCheckoutSessionId(createdCheckout.getId());
                        replacement.setNewSubscriptionId(createdCheckout.getSubscription());
                        replacements.updateById(replacement);
                    }
                    var order=orders.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>().eq(RechargeOrderEntity::getOrderNo,replacement.getOrderNo()));
                    if(order==null)throw incomplete(replacement.getOrderNo());bindReplacementPage(order,createdCheckout);
                }
                if (cancellationAction(action)) {
                    var evidence = action.getResultJson() == null ? new LinkedHashMap<String,Object>()
                            : new LinkedHashMap<>(SubscriptionRecoveryStripeGateway.thaw(action.getResultJson()));
                    recordPaymentCutoff(evidence, r, snapshot.subscription());
                    action.setResultJson(JSON.toJson(evidence));
                }
                action.setStatus("SUCCEEDED");actions.updateById(action);
                if("SET_CANCEL_PREFERENCE".equals(action.getActionType()) && currentRecovery(u,r)){u.setCancelAtPeriodEnd(snapshot.subscription().getCancelAtPeriodEnd());saveRecoveryUser(u);}
            }
            else if(action.getFirstDispatchedAt()==null||!SubscriptionRecoveryPolicy.canReplayUnknown(instant(action.getFirstDispatchedAt()),Instant.now())){
                action.setStatus("REVIEW");actions.updateById(action);
                if (!preserveActionReview(r, action)) {
                    review(r,"PROVIDER_RESULT_UNKNOWN:"+action.getActionType());
                    recoveries.updateById(r);
                }
            }
            // Never create a new key or blindly resubmit an UNKNOWN payment/checkout/email.
            return null;
        });
        // The new cycle was closed and detached. Reapplying the old paid receipt here would
        // misclassify it as payment after a switch and put the historical grant on hold.
        if (endedRenewal) return;
        if(Set.of("CANCEL_SUBSCRIPTION","CANCEL_SCHEDULE").contains(candidate.getActionType()))locked(root.getId(),(u,r)->{queueCollectionCheck(r,actions.selectForUpdate(candidate.getId()));return null;});
        if (invoiceClose(candidate) && !Objects.equals(root.getStripeInvoiceId(),snapshot.invoice().getId())) return;
        applyInvoice(root,snapshot,syntheticEvent("reconcile:"+root.getId(),"invoice.reconciled",root.getStripeInvoiceId()));
        if(createdCheckout!=null)reconcileReplacement(replacements.selectByOrder(createdCheckout.getMetadata().get("order_no")),null);
    }
    private Session readUnknownCheckout(SubscriptionRecoveryActionEntity action,SubscriptionPaymentRecoveryEntity root) {
        var params=SubscriptionRecoveryStripeGateway.thaw(action.getPayloadJson());
        if(!(params.get("metadata") instanceof Map<?,?> metadata))throw incomplete(action.getActionKey());
        String orderNo=Objects.toString(metadata.get("order_no"),null);var replacement=orderNo==null?null:replacements.selectByOrder(orderNo);
        if(replacement==null || !Objects.equals(root.getId(),replacement.getRecoveryId()) || !Objects.equals(root.getClerkUserId(),replacement.getClerkUserId()) || !Objects.equals(root.getStripeSubscriptionId(),replacement.getOldSubscriptionId()))throw incomplete(action.getActionKey());
        var found=replacement.getCheckoutSessionId()==null?stripe.findCheckout(root.getStripeCustomerId(),orderNo):stripe.readCheckout(replacement.getCheckoutSessionId());
        if(found==null)return null;var session=stripe.readCheckout(found.getId());
        if(session==null || !Objects.equals(found.getId(),session.getId()) || !Objects.equals(root.getStripeCustomerId(),session.getCustomer()) || !"subscription".equals(session.getMode()) || session.getMetadata()==null)throw incomplete(found.getId());
        var expected=Map.of("order_no",orderNo,"purchase_type","subscription_replacement","recovery_id",String.valueOf(root.getId()),"clerk_user_id",root.getClerkUserId(),"old_subscription_id",root.getStripeSubscriptionId());
        for(var entry:expected.entrySet())if(!Objects.equals(entry.getValue(),session.getMetadata().get(entry.getKey())))throw incomplete(session.getId());
        for(var entry:metadata.entrySet())if(!Objects.equals(Objects.toString(entry.getValue(),null),session.getMetadata().get(Objects.toString(entry.getKey()))))throw incomplete(session.getId());
        if(!(params.get("line_items") instanceof List<?> quoted) || quoted.size()!=1 || !(quoted.get(0) instanceof Map<?,?> line)
                || session.getLineItems()==null || Boolean.TRUE.equals(session.getLineItems().getHasMore()) || session.getLineItems().getData()==null || session.getLineItems().getData().size()!=1)throw incomplete(session.getId());
        var actual=session.getLineItems().getData().get(0);
        if(actual.getPrice()==null || !Objects.equals(line.get("price"),actual.getPrice().getId()) || !Objects.equals(line.get("quantity"),actual.getQuantity()))throw incomplete(session.getId());
        return session;
    }
    public void reconcile(long id){
        var row=recoveries.selectById(id);if(row==null)return;
        var root=row.getOwnerRecoveryId()==null?row:recoveries.selectById(row.getOwnerRecoveryId());if(root==null)return;
        var beforeRead="PAID".equals(root.getStatus())?users.selectByUser(root.getClerkUserId()):null;
        var reservation=Reservation.from(beforeRead);
        if("PAID".equals(root.getStatus()) && !currentRecovery(beforeRead,root)){
            locked(root.getId(),(u,r)->{if(!currentRecovery(u,r)){r.setNextReconcileAt(null);recoveries.updateById(r);}return null;});return;
        }
        var snapshot=stripe.readInvoice(root.getStripeInvoiceId());
        applyInvoice(root,snapshot,syntheticEvent("reconcile:"+id,"invoice.reconciled",root.getStripeInvoiceId()));
        root=recoveries.selectById(root.getId());
        if(root==null)return;
        if("PAID".equals(root.getStatus()))reconcileRenewal(root,snapshot,reservation);
        synchronizeConfirmedMethod(root,snapshot);
        var active=replacements.selectActive(root.getStripeSubscriptionId());if(active!=null)reconcileReplacement(active,null);
    }
    private void synchronizeConfirmedMethod(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        if(snapshot.subscription()==null)return;
        boolean paid="PAID".equals(root.getStatus());
        if(paid && "CONFIRMED".equals(root.getAnchorSyncState()))return;
        if(root.getAccountClosedAt()!=null || !Set.of("OPEN_AUTO","OPEN_MANUAL","PAID").contains(root.getStatus())
                || !paid && (!"ACTIVE".equals(root.getProtectionState()) || snapshot.subscription().getPauseCollection()==null || isPaid(snapshot)))return;
        var customer=stripe.readCustomer(root.getStripeCustomerId());
        if(customer==null || !Objects.equals(root.getStripeCustomerId(),customer.getId()) || customer.getInvoiceSettings()==null)return;
        String method=customer.getInvoiceSettings().getDefaultPaymentMethod();if(method==null)return;
        if("PAYMENT_METHOD_SCHEDULE_SYNC_REQUIRES_REVIEW".equals(root.getReviewReason())
                && schedulePaymentMethodCompatible(snapshot,method))resolveScheduleMethodReview(root);
        if(Objects.equals(method,snapshot.subscription().getDefaultPaymentMethod()) && Objects.equals(method,snapshot.invoice().getDefaultPaymentMethod())
                && schedulePaymentMethodCompatible(snapshot,method))return;
        var paymentMethod=stripe.readPaymentMethod(method);
        if(paymentMethod==null || !Objects.equals(root.getStripeCustomerId(),paymentMethod.getCustomer()))return;
        locked(root.getId(),(u,r)->{
            if(!Objects.equals(u.getPaymentRecoveryId(),r.getId()) || !Objects.equals(u.getStripeSubscriptionId(),r.getStripeSubscriptionId())
                    || !Set.of("OPEN_AUTO","OPEN_MANUAL","PAID").contains(r.getStatus()))return null;
            if(snapshot.subscription().getSchedule()!=null && schedulePhaseMethodConflict(snapshot,method)){
                holdScheduleMethodReview(r,snapshot,method);return null;
            }
            if(snapshot.subscription().getSchedule()!=null){
                resolveScheduleMethodReview(r);
                var schedule=snapshot.schedule();
                if(schedule==null){holdScheduleMethodReview(r,snapshot,method);return null;}
                String scheduleMethod=schedule.getDefaultSettings()==null?null:schedule.getDefaultSettings().getDefaultPaymentMethod();
                if(!Objects.equals(method,scheduleMethod)){
                    queueMethodSetting(r,"schedule",schedule.getId(),method);
                }
            }
            if(!Objects.equals(method,snapshot.subscription().getDefaultPaymentMethod()))
                queueMethodSetting(r,"subscription",r.getStripeSubscriptionId(),method);
            if(!Objects.equals(method,snapshot.invoice().getDefaultPaymentMethod()) && "open".equals(snapshot.invoice().getStatus()))
                queueMethodSetting(r,"invoice",r.getStripeInvoiceId(),method);
            return null;
        });
    }
    /** Phase-level overrides cannot be rewritten by the default-settings write; keep them for review. */
    private static boolean schedulePhaseMethodConflict(SubscriptionRecoveryStripeGateway.Snapshot snapshot,String method) {
        var schedule=snapshot.schedule();
        if(snapshot.subscription().getSchedule()==null)return false;
        if(schedule==null || !Objects.equals(snapshot.subscription().getSchedule(),schedule.getId()))return true;
        long now=snapshot.businessNow().getEpochSecond();
        for(var phase:schedule.getPhases()){
            if(phase.getEndDate()==null)return true;
            if(phase.getEndDate()<=now)continue;
            String override=phase.getDefaultPaymentMethod();
            if(override!=null && !Objects.equals(method,override))return true;
        }
        return false;
    }
    private void resolveScheduleMethodReview(SubscriptionPaymentRecoveryEntity root) {
        for(var action:actions.selectByRecovery(root.getId())){
            if("UPDATE_METHOD".equals(action.getActionType()) && "REVIEW".equals(action.getStatus())
                    && "PAYMENT_METHOD_SCHEDULE_SYNC_REQUIRES_REVIEW".equals(action.getLastError())){
                action.setStatus("SUPERSEDED");action.setLastError(null);actions.updateById(action);
            }
        }
        if("PAYMENT_METHOD_SCHEDULE_SYNC_REQUIRES_REVIEW".equals(root.getReviewReason())){
            root.setReviewState("NONE");root.setReviewReason(null);root.setReviewEnteredAt(null);root.setReviewDueAt(null);root.setReviewNextFollowupAt(null);recoveries.updateById(root);
        }
    }
    private void holdScheduleMethodReview(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryStripeGateway.Snapshot snapshot,String method) {
        var hold=addAction(root,"UPDATE_METHOD","recovery:"+root.getId()+":method:schedule-review:"+method,root.getStripeSubscriptionId(),Map.of("resource","subscription","default_payment_method",method),null,Instant.now());
        if("READY".equals(hold.getStatus())){
            hold.setStatus("REVIEW");hold.setLastError("PAYMENT_METHOD_SCHEDULE_SYNC_REQUIRES_REVIEW");
            hold.setResultJson(JSON.toJson(Map.of("pending_schedule_id",snapshot.subscription().getSchedule(),"requires_read_confirmation",true)));actions.updateById(hold);
        }
        review(root,"PAYMENT_METHOD_SCHEDULE_SYNC_REQUIRES_REVIEW");recoveries.updateById(root);
    }
    private static boolean schedulePaymentMethodCompatible(SubscriptionRecoveryStripeGateway.Snapshot snapshot,String method) {
        if(snapshot.subscription().getSchedule()==null)return true;
        var schedule=snapshot.schedule();
        if(schedule==null || !Objects.equals(snapshot.subscription().getSchedule(),schedule.getId())
                || !Objects.equals(snapshot.subscription().getId(),schedule.getSubscription()) || !"active".equals(schedule.getStatus())
                || schedule.getDefaultSettings()==null || schedule.getPhases()==null || schedule.getPhases().isEmpty() || schedule.getCurrentPhase()==null)return false;
        var defaults=JsonParser.parseString(schedule.getDefaultSettings().toJson()).getAsJsonObject();String inherited=string(defaults,"default_payment_method");
        if(inherited!=null && !Objects.equals(method,inherited))return false;
        for(var phase:schedule.getPhases()){
            if(phase.getEndDate()==null)return false;
            if(phase.getEndDate()<=snapshot.businessNow().getEpochSecond())continue;
            String override=string(JsonParser.parseString(phase.toJson()).getAsJsonObject(),"default_payment_method");
            if(override!=null && !Objects.equals(method,override))return false;
        }
        return true;
    }
    private void queueMethodSetting(SubscriptionPaymentRecoveryEntity root,String resource,String target,String method) {
        for(var previous:actions.selectByRecovery(root.getId())){
            if(!"UPDATE_METHOD".equals(previous.getActionType()) || !Objects.equals(target,previous.getTargetId())
                    || !Set.of("READY","FAILED").contains(previous.getStatus()))continue;
            if(!Objects.equals(method,SubscriptionRecoveryStripeGateway.thaw(previous.getPayloadJson()).get("default_payment_method"))){
                previous.setStatus("SKIPPED");previous.setSkipReason("SKIPPED_SUPERSEDED");actions.updateById(previous);
            }
        }
        var pending=actions.selectByRecovery(root.getId()).stream().filter(a->"UPDATE_METHOD".equals(a.getActionType()) && Objects.equals(target,a.getTargetId())
                && Set.of("READY","DISPATCHING","UNKNOWN","REVIEW","FAILED").contains(a.getStatus()))
                .anyMatch(a->Objects.equals(method,SubscriptionRecoveryStripeGateway.thaw(a.getPayloadJson()).get("default_payment_method")));
        if(pending)return;
        String key="recovery:"+root.getId()+":method:"+resource+":"+method;var prior=actions.selectByKey(key);
        if(prior!=null && Set.of("SUCCEEDED","SKIPPED").contains(prior.getStatus()))key+=":repair:"+root.getVersion();
        addAction(root,"UPDATE_METHOD",key,target,Map.of("resource",resource,"default_payment_method",method),null,Instant.now());
    }
    private boolean methodSyncPending(SubscriptionPaymentRecoveryEntity root) {
        return actions.selectByRecovery(root.getId()).stream().anyMatch(a->"UPDATE_METHOD".equals(a.getActionType()) && Set.of("READY","DISPATCHING","UNKNOWN","REVIEW","FAILED").contains(a.getStatus()));
    }
    // A paid recovery can still own the account until the next invoice is settled.
    // Read its successor outside any transaction, without touching a failed invoice.
    SubscriptionRecoveryStripeGateway.Snapshot followingRenewal(String userId, long id) {
        var root = owned(userId, id);
        if (!settledRecovery(root)) return null;
        return followingRenewal(root, stripe.readSubscription(root.getStripeSubscriptionId()), false);
    }

    private SubscriptionRecoveryStripeGateway.Snapshot followingRenewal(SubscriptionPaymentRecoveryEntity root,
            Subscription sub, boolean confirming) {
        String latest = sub == null ? null : sub.getLatestInvoice();
        if (confirming && (sub == null || !root.getStripeSubscriptionId().equals(sub.getId())
                || !root.getStripeCustomerId().equals(sub.getCustomer()))) throw pendingCancellation();
        if (latest == null || latest.equals(root.getStripeInvoiceId()) || isTechnicalInvoice(root, latest)) {
            if (confirming && (sub.getCurrentPeriodEnd() == null
                    || sub.getCurrentPeriodEnd() > instant(root.getEntitlementEndAt()).getEpochSecond()))
                throw pendingCancellation();
            return null;
        }
        var next = stripe.readInvoice(latest);
        var bill = next.invoice();
        if (!latest.equals(bill.getId()) || next.subscription() == null
                || !latest.equals(next.subscription().getLatestInvoice())) throw pendingCancellation();
        boolean markedVoid = "void".equals(bill.getStatus()) && bill.getMetadata() != null
                && root.getStripeSubscriptionId().equals(bill.getMetadata().get(UnattemptedRenewal.MARKER));
        if (Boolean.TRUE.equals(bill.getAttempted()) || "paid".equals(bill.getStatus())) return null;
        if (!("draft".equals(bill.getStatus()) || "open".equals(bill.getStatus()) || markedVoid)
                || !Boolean.FALSE.equals(bill.getAttempted()) || !genuineNextCycle(root, next)) {
            if (confirming) throw pendingCancellation();
            return null;
        }
        return next;
    }

    private static BillingDomainException pendingCancellation() {
        return new BillingDomainException("PAYMENT_PROCESSING", "Renewal cancellation needs confirmation");
    }

    private boolean confirmedPaidEnd(SubscriptionPaymentRecoveryEntity root, Subscription sub) {
        return root.getAccountClosedAt() != null && "PAID_PERIOD_ENDED".equals(root.getCloseReason())
                && sub != null && "canceled".equals(sub.getStatus())
                && root.getStripeSubscriptionId().equals(sub.getId()) && root.getStripeCustomerId().equals(sub.getCustomer());
    }

    // Include only display evidence in the existing action receipt. Never change the
    // recovery window, the membership period, or the admission contract.
    private static void recordPaymentCutoff(Map<String,Object> details, SubscriptionPaymentRecoveryEntity root,
                                            Subscription sub) {
        boolean confirmed = sub != null && Boolean.TRUE.equals(sub.getCancelAtPeriodEnd())
                && root.getStripeSubscriptionId() != null && root.getStripeSubscriptionId().equals(sub.getId())
                && root.getStripeCustomerId() != null && root.getStripeCustomerId().equals(sub.getCustomer())
                && root.getStripeInvoiceId() != null && root.getStripeInvoiceId().equals(sub.getLatestInvoice()) && sub.getSchedule() == null
                && sub.getCancelAt() != null && sub.getCancelAt().equals(sub.getCurrentPeriodEnd());
        details.put("payment_cancel_at", confirmed ? sub.getCancelAt().toString() : "unconfirmed");
    }

    private static boolean preferenceMatches(SubscriptionRecoveryActionEntity action, Subscription subscription) {
        return subscription != null && action.getTargetId() != null && action.getTargetId().equals(subscription.getId())
                && subscription.getCancelAtPeriodEnd() != null && subscription.getCancelAtPeriodEnd().equals(
                        SubscriptionRecoveryStripeGateway.thaw(action.getPayloadJson()).get("cancel_at_period_end"));
    }

    private boolean cancellationAction(SubscriptionRecoveryActionEntity action) {
        return "SET_CANCEL_PREFERENCE".equals(action.getActionType())
                && Boolean.TRUE.equals(SubscriptionRecoveryStripeGateway.thaw(action.getPayloadJson()).get("cancel_at_period_end"));
    }

    // Called outside Recovery locks. The ordinary B28 transaction rechecks the owner, intent and live invoice.
    private boolean cancelFollowingRenewal(SubscriptionPaymentRecoveryEntity root, Subscription sub, String actionKey) {
        if (!settledRecovery(root)) return false;
        var next = followingRenewal(root, sub, true);
        if (next == null) return false;
        var handler = membership == null ? null : membership.getIfAvailable();
        if (handler == null || handler.cancelAfterPaidRecovery(
                root.getClerkUserId(), root.getId(), next, true, actionKey) == null) throw pendingCancellation();
        return true;
    }

    void requireCurrentCancellation(long id, String actionKey) {
        var root = recoveries.selectForUpdate(id);
        var saved = root == null || root.getContractSnapshot() == null ? null
                : JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject().getAsJsonObject("cancellation_intent");
        if (saved == null || !actionKey.equals(string(saved, "action_key"))
                || !saved.has("requested") || !saved.get("requested").getAsBoolean()) throw pendingCancellation();
    }

    private boolean settledRecovery(SubscriptionPaymentRecoveryEntity root) {
        return root != null && root.getAccountClosedAt() == null && root.getOwnerRecoveryId() == null
                && "PAID".equals(root.getStatus()) && "GRANTED".equals(root.getGrantState())
                && "CONFIRMED".equals(root.getAnchorSyncState()) && "RELEASED".equals(root.getProtectionState())
                && root.getEntitlementEndAt() != null && !hasPendingShift(root);
    }

    // Same ownership transfer as leaveToLegacy, inside the ordinary cancellation transaction.
    // A failed or unconfirmed cancellation must roll back the transfer.
    void releasePaidCycle(UserSubscriptionEntity user, SubscriptionRecoveryStripeGateway.Snapshot next) {
        var root = recoveries.selectForUpdate(user.getPaymentRecoveryId());
        if (!settledRecovery(root) || !currentRecovery(user, root)
                || !user.getClerkUserId().equals(root.getClerkUserId()) || !genuineNextCycle(root, next)
                || ("subscription_update".equals(next.invoice().getBillingReason())
                    && !scheduledBill(user, root, next, next.invoice(), next.lines(),
                            instant(root.getEntitlementEndAt()).getEpochSecond(), false))) {
            throw new BillingDomainException("PAYMENT_PROCESSING", "Renewal changed during cancellation");
        }
        // Committed only with the confirmed stop. Late receipts of the original payment
        // must follow the same path as a naturally ended paid Recovery period.
        root.setAccountClosedAt(DateTimeFormats.now());
        root.setCloseReason("PAID_PERIOD_ENDED");
        detachPaidCycle(user, root);
    }

    private void detachPaidCycle(UserSubscriptionEntity user, SubscriptionPaymentRecoveryEntity root) {
        user.setPaymentRecoveryId(null);
        saveRecoveryUser(user);
        root.setNextReconcileAt(null);
        recoveries.updateById(root);
    }

    private static boolean openDebt(SubscriptionPaymentRecoveryEntity root) {
        return "OPEN_AUTO".equals(root.getStatus()) || "OPEN_MANUAL".equals(root.getStatus())
                || "REVIEW".equals(root.getStatus());
    }

    void resumeRenewal(String userId, long id, String expected) {
        if (expected == null || expected.isBlank()) throw pendingCancellation();
        setCancellationPreference(userId, id, false, expected);
    }

    public void setCancellationPreference(String userId,long id,boolean cancel) {
        if (!cancel) throw pendingCancellation();
        setCancellationPreference(userId, id, true, null);
    }

    private void setCancellationPreference(String userId, long id, boolean cancel, String expected) {
        var root = owned(userId, id);
        if (expected != null && !expected.equals(root.getStripeSubscriptionId())) throw pendingCancellation();
        // Commit the stop before any provider read. The retry worker uses the same
        // user -> recovery locks through markDispatched. Never retire an in-flight payment.
        if (cancel && openDebt(root)) {
            Long action = locked(id, (user, recovery) -> {
                if (!currentRecovery(user, recovery) || recovery.getAccountClosedAt() != null)
                    throw pendingCancellation();
                if (!openDebt(recovery)) return null;
                skipRetries(recovery, "USER_STOPPED_RENEWAL");
                if ("OPEN_AUTO".equals(recovery.getStatus())) {
                    recovery.setStatus("OPEN_MANUAL");
                    recoveries.updateById(recovery);
                }
                return registerPreference(user, recovery, true, null);
            });
            if (action != null) {
                try {
                    dispatchPreference(action);
                    var latest = owned(userId, id);
                    if (openDebt(latest) && !"ACTIVE".equals(latest.getProtectionState())) throw pendingCancellation();
                } catch (PaymentRecoveryReadException pending) {
                    throw pendingCancellation();
                }
                return;
            }
            root = owned(userId, id);
        }
        var snapshot=stripe.readInvoice(root.getStripeInvoiceId());
        if (expected != null && (snapshot.subscription() == null || !expected.equals(snapshot.subscription().getId())))
            throw pendingCancellation();
        if (cancel && cancelFollowingRenewal(root, snapshot.subscription(), null)) return;
        if(snapshot.subscription()==null || snapshot.subscription().getSchedule()!=null || "canceled".equals(snapshot.subscription().getStatus())
                || (!cancel && !BillingPricingService.canResumeWithoutSchedule(snapshot.subscription()))){
            locked(id,(u,r)->{review(r,"CANCELLATION_PREFERENCE_REQUIRES_MANUAL_SYNC");recoveries.updateById(r);return null;});
            throw new BillingDomainException("PAYMENT_PROCESSING","Cancellation preference requires verification");
        }
        Long actionId=locked(id,(u,r)->{
            if (expected != null && !expected.equals(u.getStripeSubscriptionId())) throw pendingCancellation();
            if(!Objects.equals(u.getPaymentRecoveryId(),r.getId()) || !Objects.equals(u.getStripeSubscriptionId(),r.getStripeSubscriptionId()) || r.getAccountClosedAt()!=null)
                throw new BillingDomainException("PAYMENT_PROCESSING","Subscription changed; refresh before continuing");
            if (!cancel && renewalTasks != null && snapshot.subscription().getLatestInvoice() != null
                    && Objects.equals(u.getStripeSubscriptionId(), snapshot.subscription().getId())) {
                renewalTasks.supersede(userId, u.getStripeSubscriptionId(), snapshot.subscription().getLatestInvoice());
            }
            return registerPreference(u, r, cancel, snapshot.subscription());
        });
        if (actionId != null) {
            dispatchPreference(actionId);
            return;
        }
        // No dispatch means there is no new write receipt. A schedule could have
        // committed on Stripe while its local transaction rolled back. Re-read
        // outside both locks and never install the pre-lock snapshot locally.
        try {
            var fresh = stripe.readInvoice(root.getStripeInvoiceId());
            Subscription observed = fresh == null ? null : fresh.subscription();
            if (observed == null || !root.getStripeSubscriptionId().equals(observed.getId())
                    || !Objects.equals(snapshot.subscription().getCustomer(), observed.getCustomer())
                    || observed.getSchedule() != null || "canceled".equals(observed.getStatus())
                    || !Objects.equals(snapshot.subscription().getLatestInvoice(), observed.getLatestInvoice())
                    || !Objects.equals(snapshot.subscription().getCurrentPeriodEnd(), observed.getCurrentPeriodEnd())
                    || !Boolean.valueOf(cancel).equals(observed.getCancelAtPeriodEnd())
                    || !Objects.equals(snapshot.subscription().getCancelAt(), observed.getCancelAt())
                    || !cancel && !BillingPricingService.canResumeWithoutSchedule(observed))
                throw pendingCancellation();
        } catch (PaymentRecoveryReadException unavailable) {
            throw pendingCancellation();
        }
    }

    private Long registerPreference(UserSubscriptionEntity u, SubscriptionPaymentRecoveryEntity r,
                                    boolean cancel, Subscription remote) {
        var saved=r.getContractSnapshot()==null?new JsonObject():JsonParser.parseString(r.getContractSnapshot()).getAsJsonObject();
        var prior=saved.getAsJsonObject("cancellation_intent");
        if(prior!=null && prior.has("requested") && prior.get("requested").getAsBoolean()==cancel){
            var existing=verifiedCancellationAction(actions, r, prior);
            if(existing!=null && (Set.of("READY","DISPATCHING","UNKNOWN","REVIEW").contains(existing.getStatus())
                    || remote == null && "SUCCEEDED".equals(existing.getStatus()) && Boolean.TRUE.equals(u.getCancelAtPeriodEnd())))return existing.getId();
        }
        boolean olderPending=actions.selectByRecovery(r.getId()).stream().anyMatch(a->"SET_CANCEL_PREFERENCE".equals(a.getActionType()) && Set.of("READY","DISPATCHING","UNKNOWN","REVIEW").contains(a.getStatus()));
        // The provider read preceded the member lock. An opposite intent may
        // already have finished, so absence of pending actions alone is insufficient.
        boolean sameIntent = prior == null || (prior.has("requested") && prior.get("requested").getAsBoolean() == cancel);
        if (remote != null && !olderPending && sameIntent
                && Objects.equals(r.getStripeSubscriptionId(), remote.getId())
                && Boolean.valueOf(cancel).equals(remote.getCancelAtPeriodEnd())
                && cancel == Boolean.TRUE.equals(u.getCancelAtPeriodEnd())) {
            return null;
        }
        String key="recovery:"+r.getId()+":cancel-preference:"+UUID.randomUUID();
        var intent=new JsonObject();intent.addProperty("action_key",key);intent.addProperty("requested",cancel);intent.addProperty("requested_at",Instant.now().toString());
        saved.add("cancellation_intent",intent);r.setContractSnapshot(saved.toString());
        var action=addAction(r,"SET_CANCEL_PREFERENCE",key,r.getStripeSubscriptionId(),Map.of("cancel_at_period_end",cancel),null,Instant.now());
        r.setNextReconcileAt(DateTimeFormats.now());recoveries.updateById(r);return action.getId();
    }

    private void dispatchPreference(Long actionId) {
        if(actionId!=null){
            try{runDueAction(actionId);}
            catch(PaymentRecoveryReadException readFailure){
                // A completed provider write remains successful if the subsequent reconciliation read fails.
                var completed=actions.selectById(actionId);
                if(completed==null || !"SUCCEEDED".equals(completed.getStatus()))throw readFailure;
                log.warn("Cancellation action {} succeeded; reconciliation read pending: status={}, code={}, request={}",
                        actionId,readFailure.getProviderStatus(),readFailure.getProviderCode(),readFailure.getProviderRequestId());
            }
            var saved=actions.selectById(actionId);
            if(saved==null || !"SUCCEEDED".equals(saved.getStatus()))throw new BillingDomainException("PAYMENT_PROCESSING","Cancellation preference is still being reconciled");
        }
    }
    public void requestReconcile(long id){locked(id,(u,r)->{r.setNextReconcileAt(DateTimeFormats.now());recoveries.updateById(r);return null;});}
    private SubscriptionPaymentRecoveryEntity latestRoot(String subscriptionId){
        if(subscriptionId==null)return null;long after=0;SubscriptionPaymentRecoveryEntity latest=null;
        while(true){var page=recoveries.selectBySubscription(subscriptionId,after,100);if(page.isEmpty())break;
            for(var r:page){after=r.getId();if(r.getOwnerRecoveryId()==null)latest=r;}if(page.size()<100)break;}
        return latest;
    }
    private static boolean currentRecovery(UserSubscriptionEntity user,SubscriptionPaymentRecoveryEntity root) {
        return user!=null && Objects.equals(user.getPaymentRecoveryId(),root.getId()) && Objects.equals(user.getStripeSubscriptionId(),root.getStripeSubscriptionId());
    }
    private boolean obsoletePause(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryActionEntity action,SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        if(!"PAID".equals(root.getStatus()) || !"GRANTED".equals(root.getGrantState()))return false;
        if("CONFIRMED".equals(root.getAnchorSyncState()))return true;
        if(!"PENDING".equals(root.getAnchorSyncState()) || root.getEntitlementEndAt()==null || snapshot.subscription().getPauseCollection()!=null
                || !Objects.equals(snapshot.subscription().getTrialEnd(),DateTimeFormats.toEpochSecond(root.getEntitlementEndAt())))return false;
        return actions.selectByRecovery(root.getId()).stream().anyMatch(a->"SHIFT_RENEWAL".equals(a.getActionType()) && Set.of("SUCCEEDED","UNKNOWN").contains(a.getStatus())
                && a.getFirstDispatchedAt()!=null && action.getScheduledAt()!=null && !action.getScheduledAt().isAfter(a.getFirstDispatchedAt()));
    }
    private boolean hasPendingShift(SubscriptionPaymentRecoveryEntity root){return actions.selectByRecovery(root.getId()).stream().anyMatch(a->"SHIFT_RENEWAL".equals(a.getActionType())&&Set.of("READY","DISPATCHING","UNKNOWN").contains(a.getStatus()));}
    /** A successful remote update can emit its invoice callback before local registration completes. */
    private boolean awaitsShiftInvoiceRegistration(SubscriptionPaymentRecoveryEntity root,String invoiceId) {
        return actions.selectByRecovery(root.getId()).stream().filter(a->"SHIFT_RENEWAL".equals(a.getActionType())
                && "SUCCEEDED".equals(a.getStatus()) && a.getResultJson()!=null).anyMatch(a->{
            var result=SubscriptionRecoveryStripeGateway.thaw(a.getResultJson());
            return Objects.equals(invoiceId,result.get("latest_invoice"))
                    && !Objects.equals(invoiceId,result.get("before_latest_invoice"))
                    && !Objects.equals(invoiceId,root.getEntitlementInvoiceId());
        });
    }
    private boolean isTechnicalInvoice(SubscriptionPaymentRecoveryEntity root,String id){return root.getTechnicalInvoiceIds()!=null&&SubscriptionRecoveryStripeGateway.thaw("{\"ids\":"+root.getTechnicalInvoiceIds()+"}").get("ids") instanceof List<?> ids&&ids.contains(id);}
    private static Event syntheticEvent(String id,String type,String invoice){return ApiResource.GSON.fromJson(JSON.toJson(Map.of("id",id,"type",type,"created",Instant.now().getEpochSecond(),"data",Map.of("object",Map.of("id",invoice,"object","invoice")))),Event.class);}

    private record Reservation(String schedule,String plan,LocalDateTime effectiveAt) {
        static Reservation from(UserSubscriptionEntity user){
            return user==null || user.getPendingPlanCode()==null?null:
                    new Reservation(user.getStripeScheduleId(),user.getPendingPlanCode(),user.getPendingEffectiveAt());
        }
    }

    private void reconcileRenewal(SubscriptionPaymentRecoveryEntity before,SubscriptionRecoveryStripeGateway.Snapshot snapshot,Reservation reservation){
        if(snapshot.subscription()==null)return;
        var root=recoveries.selectById(before.getId());if(root==null||!"PAID".equals(root.getStatus())||root.getEntitlementEndAt()==null)return;
        var userAtRead=users.selectByUser(root.getClerkUserId());
        if(!Objects.equals(reservation,Reservation.from(userAtRead)))return;
        if(!currentRecovery(userAtRead,root) || "CONFIRMED".equals(root.getAnchorSyncState()) && !snapshot.businessNow().isBefore(instant(root.getEntitlementEndAt())))return;
        // A canceled subscription has no upcoming invoice. Keep pre-expiry rights/lifecycle checks,
        // but never ask Stripe to preview a renewal that can no longer exist.
        if("canceled".equals(snapshot.subscription().getStatus())){
            if(!"CONFIRMED".equals(root.getAnchorSyncState()))locked(root.getId(),(u,r)->{
                if(currentRecovery(u,r)){r.setAnchorSyncState("REVIEW");review(r,"REMOTE_CANCELED_PAID_CYCLE_PRESERVED");recoveries.updateById(r);}return null;
            });
            return;
        }
        var shifts=actions.selectByRecovery(root.getId()).stream().filter(a->"SHIFT_RENEWAL".equals(a.getActionType())&&"SUCCEEDED".equals(a.getStatus())).toList();
        if(shifts.isEmpty())return;
        var shift=shifts.get(shifts.size()-1);var details=shift.getResultJson()==null?Map.<String,Object>of():SubscriptionRecoveryStripeGateway.thaw(shift.getResultJson());
        String created=Objects.toString(details.get("latest_invoice"),null);String previous=Objects.toString(details.get("before_latest_invoice"),null);
        List<String> technical=new ArrayList<>();
        if(created!=null&&!Objects.equals(created,previous)&&!created.equals(root.getEntitlementInvoiceId())){
            var technicalSnapshot=stripe.readInvoice(created);var invoice=technicalSnapshot.invoice();
            if(Objects.equals(invoice.getSubscription(),root.getStripeSubscriptionId())&&invoice.getAmountDue()!=null&&invoice.getAmountDue()==0
                    &&"subscription_update".equals(invoice.getBillingReason()))technical.add(created);
            else {locked(root.getId(),(u,r)->{r.setAnchorSyncState("REVIEW");review(r,"TECHNICAL_INVOICE_UNVERIFIED");repairProtection(r,snapshot);recoveries.updateById(r);return null;});return;}
        }
        var all=stripe.listInvoices(root.getStripeSubscriptionId());
        long end=DateTimeFormats.toEpochSecond(root.getEntitlementEndAt());
        var intentAtRead=JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject().get("cancellation_intent");
        var expectedCancellation=intentAtRead==null?null:intentAtRead.deepCopy();
        Boolean periodEnd=renewalCancellationMode(root,snapshot.subscription());
        if(periodEnd==null)return;
        if(periodEnd&&(snapshot.subscription().getSchedule()!=null||!matchesPaidSubscriptionItem(root,snapshot))){reviewCancellationMismatch(root);return;}
        boolean aligned=Objects.equals(snapshot.subscription().getTrialEnd(),end)&&Objects.equals(snapshot.subscription().getCurrentPeriodEnd(),end)
                &&(!periodEnd||(Boolean.TRUE.equals(snapshot.subscription().getCancelAtPeriodEnd())&&Objects.equals(snapshot.subscription().getCancelAt(),end)));
        var preview=periodEnd?null:stripe.preview(root.getStripeSubscriptionId());
        boolean originalVerified=periodEnd || verifyRenewalPreview(root,snapshot,preview,end);
        locked(root.getId(),(u,r)->{
            if(!currentRecovery(u,r))return null;
            if(!Objects.equals(expectedCancellation,JsonParser.parseString(r.getContractSnapshot()).getAsJsonObject().get("cancellation_intent")))return null;
            // Recheck the user's committed change under lock. A preview fetched across the
            // schedule write must never pause the new contract using stale subscription data.
            if(!Objects.equals(reservation,Reservation.from(u)))return null;
            if("IN_PROGRESS".equals(r.getReviewState()) && "REVIEW".equals(r.getAnchorSyncState()))return null;
            boolean retry=retryableReservationReview(r);
            boolean deferred=!periodEnd && ("CONFIRMED".equals(r.getAnchorSyncState()) || retry) && reservation!=null;
            boolean released=deferred && originalVerified && aligned && reservation.schedule()!=null
                    && Objects.equals(reservation.effectiveAt(),LocalDateTime.ofEpochSecond(end,0,ZoneOffset.UTC))
                    && snapshot.subscription().getSchedule()==null
                    && snapshot.schedule()==null && snapshot.subscription().getPauseCollection()==null;
            boolean nextInvoiceVerified=deferred && !released
                    ? aligned && preview!=null && matchesPaidSubscriptionItem(r,snapshot)
                        && scheduledBill(u,r,snapshot,preview.invoice(),preview.lines(),end,true)
                    : originalVerified;
            // Do not reopen collection or touch invoices already under manual investigation.
            if(retry && (snapshot.subscription().getPauseCollection()!=null || !snapshot.businessNow().isBefore(epoch(end))
                    || !deferred || !nextInvoiceVerified))return null;
            r.setTechnicalInvoiceIds(JSON.toJson(technical));
            if("canceled".equals(snapshot.subscription().getStatus())){r.setAnchorSyncState("REVIEW");review(r,"REMOTE_CANCELED_PAID_CYCLE_PRESERVED");}
            else if(!nextInvoiceVerified){r.setAnchorSyncState("REVIEW");review(r,"NEXT_INVOICE_CONTRACT_OR_AMOUNT_MISMATCH");repairProtection(r,snapshot);}
            else if(snapshot.subscription().getPauseCollection()!=null){r.setAnchorSyncState("REVIEW");review(r,"RENEWAL_COLLECTION_STILL_PAUSED");repairProtection(r,snapshot);}
            else if(!aligned){r.setAnchorSyncState("REVIEW");review(r,"RENEWAL_BOUNDARY_OR_CANCELLATION_MISMATCH");repairProtection(r,snapshot);}
            else{
                boolean safe=true;
                for(var invoice:all){
                    if(invoice.getId().equals(r.getEntitlementInvoiceId())||"paid".equals(invoice.getStatus())||"void".equals(invoice.getStatus()))continue;
                    safe=false;
                    if(Boolean.TRUE.equals(invoice.getAutoAdvance())){addAction(r,"DISABLE_ADVANCE","recovery:"+invoice.getId()+":disable-advance",invoice.getId(),Map.of("auto_advance",false),null,Instant.now());}
                    else if("draft".equals(invoice.getStatus())){
                        if(silentDraftCleanupVerified(r))addAction(r,"FINALIZE_INVOICE","recovery:"+r.getId()+":FINALIZE_INVOICE:"+invoice.getId(),invoice.getId(),SubscriptionRecoveryStripeGateway.finalizeParams(),null,Instant.now());
                        else reviewClose(r,"SILENT_DRAFT_CLEANUP_UNVERIFIED");
                    }
                    else if(invoice.getAmountPaid()!=null&&invoice.getAmountPaid()==0&&!paymentInFlight(snapshot))addAction(r,"VOID_INVOICE","recovery:"+r.getId()+":VOID_INVOICE:"+invoice.getId(),invoice.getId(),Map.of(),null,Instant.now());
                }
                if(safe){
                    if(retry)resolveRenewalContractReview(r);
                    if(released){
                        u.setPendingPlanCode(null);u.setPendingEffectiveAt(null);u.setStripeScheduleId(null);
                        saveRecoveryUser(u,false,true);
                    }
                    r.setAnchorSyncState("CONFIRMED");r.setProtectionState("RELEASED");
                }
            }
            recoveries.updateById(r);return null;
        });
    }
    /** Admission is immutable. A later, settled preference action owns the current cancellation intent. */
    static SubscriptionRecoveryActionEntity verifiedCancellationAction(SubscriptionRecoveryActionMapper actions,
            SubscriptionPaymentRecoveryEntity root, JsonObject intent) {
        if (intent == null) return null;
        var requested = intent.get("requested");
        var key = string(intent, "action_key");
        if (key == null || key.isBlank() || requested == null || !requested.isJsonPrimitive()
                || !requested.getAsJsonPrimitive().isBoolean()) return null;
        var action = actions.selectByKey(key);
        if (action == null || !Objects.equals(key, action.getActionKey()) || !Objects.equals(root.getId(), action.getRecoveryId())
                || !"SET_CANCEL_PREFERENCE".equals(action.getActionType())
                || !Objects.equals(root.getStripeSubscriptionId(), action.getTargetId())) return null;
        try {
            var payload = SubscriptionRecoveryStripeGateway.thaw(action.getPayloadJson());
            return payload != null && Objects.equals(requested.getAsBoolean(), payload.get("cancel_at_period_end")) ? action : null;
        } catch (IllegalArgumentException incomplete) { return null; }
    }

    private Boolean renewalCancellationMode(SubscriptionPaymentRecoveryEntity root,Subscription sub) {
        var saved=JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject();
        boolean periodEnd="PERIOD_END".equals(string(saved.getAsJsonObject("recovery_admission"),"cancelMode"));
        var intent=saved.getAsJsonObject("cancellation_intent");
        if(intent!=null){
            var action=verifiedCancellationAction(actions, root, intent);
            if(action==null){reviewCancellationMismatch(root);return null;}
            if(!"SUCCEEDED".equals(action.getStatus())){
                if(!Set.of("READY","DISPATCHING","UNKNOWN","REVIEW").contains(Objects.toString(action.getStatus(),"")))reviewCancellationMismatch(root);
                return null;
            }
            periodEnd=intent.get("requested").getAsBoolean();
            if(periodEnd!=Boolean.TRUE.equals(sub.getCancelAtPeriodEnd())){reviewCancellationMismatch(root);return null;}
        }
        // Untracked cancellation or a custom fixed date cannot be treated as a verified renewal.
        if(!periodEnd&&(Boolean.TRUE.equals(sub.getCancelAtPeriodEnd())||sub.getCancelAt()!=null)){
            reviewCancellationMismatch(root);return null;
        }
        return periodEnd;
    }
    private void reviewCancellationMismatch(SubscriptionPaymentRecoveryEntity root) {
        locked(root.getId(),(u,r)->{
            if(currentRecovery(u,r)){r.setAnchorSyncState("REVIEW");review(r,"RENEWAL_CANCELLATION_INTENT_UNVERIFIED");recoveries.updateById(r);}
            return null;
        });
    }
    private boolean matchesPaidSubscriptionItem(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        if(!equivalentPaidLine(root,snapshot)||!Objects.equals(root.getCurrency(),snapshot.subscription().getCurrency()))return false;
        var saved=JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject();
        String priceId=string(saved,"price_id");long quantity=saved.has("quantity")?saved.get("quantity").getAsLong():1;
        var items=snapshot.subscription().getItems();
        if(items==null || items.getData()==null || items.getData().size()!=1)return false;
        var item=items.getData().get(0);
        return item.getPrice()!=null && Objects.equals(priceId,item.getPrice().getId()) && Objects.equals(quantity,item.getQuantity())
                && item.getPrice().getUnitAmount()!=null;
    }
    private static boolean retryableReservationReview(SubscriptionPaymentRecoveryEntity root){
        return "REVIEW".equals(root.getAnchorSyncState()) && "OPEN".equals(root.getReviewState())
                && "NEXT_INVOICE_CONTRACT_OR_AMOUNT_MISMATCH".equals(root.getReviewReason())
                && "GRANTED".equals(root.getGrantState()) && "RELEASED".equals(root.getProtectionState())
                && "NONE".equals(Objects.toString(root.getRefundState(),"NONE"))
                && "NONE".equals(Objects.toString(root.getDisputeState(),"NONE"));
    }

    // A deferred plan change produces a subscription_update invoice at the paid boundary.
    // Require independent local intent, Stripe schedule and catalog evidence, both before
    // the boundary (preview) and at handoff to the ordinary invoice handler.
    private boolean scheduledBill(UserSubscriptionEntity user,SubscriptionPaymentRecoveryEntity root,
            SubscriptionRecoveryStripeGateway.Snapshot snapshot,Invoice bill,List<InvoiceLineItem> lines,long end,boolean preview) {
        var sub=snapshot.subscription();
        var schedule=snapshot.schedule();
        if(root.getCurrency()==null || root.getStripeCustomerId()==null || root.getStripeSubscriptionId()==null || root.getClerkUserId()==null
                || !currentRecovery(user,root) || !"GRANTED".equals(root.getGrantState())
                || !("CONFIRMED".equals(root.getAnchorSyncState()) || preview && retryableReservationReview(root))
                || !"RELEASED".equals(root.getProtectionState())
                || !Objects.equals(root.getPlanCode(),user.getPlanCode()) || user.getPendingPlanCode()==null
                || !Objects.equals(user.getPendingEffectiveAt(),LocalDateTime.ofEpochSecond(end,0,ZoneOffset.UTC))
                || sub==null || schedule==null || schedule.getId()==null || !schedule.getId().equals(user.getStripeScheduleId())
                || !schedule.getId().equals(sub.getSchedule()) || !root.getStripeSubscriptionId().equals(sub.getId())
                || !sub.getId().equals(schedule.getSubscription()) || !root.getStripeCustomerId().equals(sub.getCustomer())
                || !sub.getCustomer().equals(schedule.getCustomer()) || !sub.getCustomer().equals(user.getStripeCustomerId())
                || !"active".equals(schedule.getStatus()) || !"release".equals(schedule.getEndBehavior()))return false;
        var meta=schedule.getMetadata();
        if(meta==null || !"downgrade".equals(meta.get("change_type"))
                || !root.getClerkUserId().equals(meta.get("clerk_user_id"))
                || !user.getPendingPlanCode().equals(meta.get("pending_plan_code")))return false;
        var phases=schedule.getPhases();
        if(phases==null || phases.isEmpty() || (preview && phases.size()!=2) || phases.size()>2)return false;
        if(phases.stream().anyMatch(Objects::isNull))return false;
        if(phases.size()==2){
            // SHIFT_RENEWAL pins the technical trial to the paid end. Ordinary
            // subscriptions without a paid recovery never use this exception.
            var old=phases.get(0);
            var saved=JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject();
            if(!Objects.equals(end,old.getEndDate()) || !Objects.equals(end,old.getTrialEnd())
                    || old.getItems()==null || old.getItems().size()!=1 || old.getItems().get(0)==null || !Objects.equals(1L,old.getItems().get(0).getQuantity())
                    || !Objects.equals(string(saved,"price_id"),old.getItems().get(0).getPrice()))return false;
        }
        var target=phases.get(phases.size()-1);
        if(!Objects.equals(end,target.getStartDate()) || target.getTrialEnd()!=null || target.getItems()==null
                || target.getItems().size()!=1 || target.getItems().get(0)==null || !Objects.equals(1L,target.getItems().get(0).getQuantity())
                || bill==null || lines==null || lines.size()!=1 || !Objects.equals(0L,bill.getStartingBalance())
                || !root.getCurrency().equals(bill.getCurrency()) || !root.getCurrency().equals(sub.getCurrency()))return false;
        var line=lines.get(0);
        String price=target.getItems().get(0).getPrice();
        if(price==null || line==null || !"subscription".equals(line.getType())
                || line.getSubscription()!=null && !sub.getId().equals(line.getSubscription())
                || line.getPrice()==null || line.getPrice().getRecurring()==null || !price.equals(line.getPrice().getId())
                || !root.getCurrency().equals(line.getCurrency()) || !Objects.equals(1L,line.getQuantity())
                || Boolean.TRUE.equals(line.getProration()) || line.getPeriod()==null || !Objects.equals(end,line.getPeriod().getStart())
                || target.getEndDate()==null || !target.getEndDate().equals(line.getPeriod().getEnd()))return false;
        if(!preview && (sub.getItems()==null || sub.getItems().getData()==null || sub.getItems().getData().size()!=1
                || sub.getItems().getData().get(0)==null || sub.getItems().getData().get(0).getPrice()==null || !price.equals(sub.getItems().getData().get(0).getPrice().getId())
                || !Objects.equals(1L,sub.getItems().getData().get(0).getQuantity())))return false;
        long amount;
        if(user.getPricingZone()!=null){
            if(zonePricing==null)return false;
            var selected=zonePricing.contractSelectionByPriceId(price,root.getCurrency()).orElse(null);
            if(selected==null || !price.equals(selected.stripePriceId()) || !root.getCurrency().equals(selected.currency())
                    || user.getPriceVersion()==null || !"subscription_plan".equals(selected.skuKind())
                    || !user.getPendingPlanCode().equals(selected.skuCode()) || !user.getPricingZone().equals(selected.zoneCode())
                    || !Objects.equals(user.getPriceVersion(),selected.priceVersion())
                    || !Objects.equals(selected.billingInterval(),line.getPrice().getRecurring().getInterval())
                    || !Objects.equals(1,selected.intervalCount()))return false;
            amount=selected.amountMinor();
        }else{
            var plan=planForPrice(price);
            if(plan==null || !price.equals(plan.getStripePriceId()) || !user.getPendingPlanCode().equals(plan.getPlanCode())
                    || !Objects.equals(plan.getBillingInterval(),line.getPrice().getRecurring().getInterval())
                    || !root.getCurrency().equalsIgnoreCase(plan.getCurrency()) || plan.getPriceCents()==null)return false;
            amount=plan.getPriceCents();
        }
        if(amount<=0 || !Objects.equals(1L,line.getPrice().getRecurring().getIntervalCount())
                || !Objects.equals(amount,line.getAmount()) || bill.getAmountDue()==null || bill.getAmountDue()<=0)return false;
        var saved=JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject();
        var original=preview?snapshot.lines().get(0):originalAdjustments(saved);
        var prior=adjustmentKeys(original);
        return prior!=null && prior.equals(adjustmentKeys(line)) && Objects.equals(adjustedAmount(amount,line),bill.getAmountDue());
    }

    private static InvoiceLineItem originalAdjustments(JsonObject saved){
        var line=new JsonObject();
        line.add("discount_amounts",saved.get("discounts"));
        line.add("tax_amounts",saved.get("taxes"));
        return ApiResource.GSON.fromJson(line,InvoiceLineItem.class);
    }

    private static Set<String> adjustmentKeys(InvoiceLineItem line){
        Set<String> keys=new HashSet<>();
        if(line.getDiscountAmounts()!=null)for(var d:line.getDiscountAmounts())
            if(d==null || d.getDiscount()==null || !keys.add("discount:"+d.getDiscount()))return null;
        if(line.getTaxAmounts()!=null)for(var t:line.getTaxAmounts())
            if(t==null || t.getTaxRate()==null || t.getInclusive()==null || !keys.add("tax:"+t.getTaxRate()+":"+t.getInclusive()))return null;
        return keys;
    }

    private static Long adjustedAmount(long base,InvoiceLineItem line){
        if(line.getDiscountAmounts()!=null)for(var d:line.getDiscountAmounts()){
            if(d==null || d.getAmount()==null || d.getAmount()<0 || d.getAmount()>base)return null;
            base-=d.getAmount();
        }
        if(line.getTaxAmounts()!=null)for(var tax:line.getTaxAmounts()){
            if(tax==null || tax.getAmount()==null || tax.getAmount()<0 || tax.getInclusive()==null)return null;
            if(!tax.getInclusive())base=Math.addExact(base,tax.getAmount());
        }
        return base;
    }
    private boolean verifyRenewalPreview(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryStripeGateway.Snapshot snapshot,SubscriptionRecoveryStripeGateway.Preview preview,long end) {
        if(preview==null || preview.invoice()==null || preview.lines()==null || !Objects.equals(root.getCurrency(),preview.invoice().getCurrency())
                || preview.invoice().getStartingBalance()==null || preview.invoice().getStartingBalance()!=0 || !matchesPaidSubscriptionItem(root,snapshot))return false;
        var saved=JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject();
        String priceId=string(saved,"price_id");long quantity=saved.has("quantity")?saved.get("quantity").getAsLong():1;
        var item=snapshot.subscription().getItems().getData().get(0);
        var lines=preview.lines();if(lines.size()!=1)return false;var line=lines.get(0);
        if(line.getPrice()==null || !Objects.equals(priceId,line.getPrice().getId()) || !Objects.equals(quantity,line.getQuantity())
                || !Objects.equals(root.getCurrency(),line.getCurrency()) || Boolean.TRUE.equals(line.getProration())
                || line.getPeriod()==null || !Objects.equals(end,line.getPeriod().getStart()))return false;
        var original=snapshot.lines().get(0);
        long expected;
        if(Objects.equals(root.getCurrency(),item.getPrice().getCurrency()))expected=Math.multiplyExact(item.getPrice().getUnitAmount(),quantity);
        else{
            // Price.unit_amount is in its default currency. A multi-currency subscription's
            // original invoice line already contains the selected currency's full quantity amount.
            if(original.getAmount()==null||original.getAmount()<0||!Objects.equals(original.getAmount(),line.getAmount()))return false;
            expected=original.getAmount();
        }
        // A changed/expired discount or tax must be reviewed rather than silently accepting a different bill.
        Long due=adjustedAmount(expected,original);
        return due!=null && due.equals(preview.invoice().getAmountDue());
    }
    private static boolean matchesReplacementContract(UserSubscriptionEntity user, SubscriptionPaymentRecoveryEntity root,
                                                       SubscriptionRecoveryStripeGateway.Snapshot snapshot,
                                                       String customer, String currency) {
        var sub = snapshot.subscription();
        var invoice = snapshot.invoice();
        return sub != null && invoice != null && currentRecovery(user, root)
                && customer != null && !customer.isBlank() && customer.equals(root.getStripeCustomerId())
                && customer.equals(user.getStripeCustomerId()) && customer.equals(sub.getCustomer())
                && customer.equals(invoice.getCustomer()) && root.getStripeInvoiceId().equals(invoice.getId())
                && root.getStripeSubscriptionId().equals(sub.getId()) && sub.getId().equals(invoice.getSubscription())
                && currency != null && currency.matches("[a-zA-Z]{3}") && currency.equalsIgnoreCase(root.getCurrency())
                && currency.equalsIgnoreCase(invoice.getCurrency()) && currency.equalsIgnoreCase(sub.getCurrency())
                && (user.getCurrency()==null || user.getCurrency().isBlank() || currency.equalsIgnoreCase(user.getCurrency()));
    }

    private boolean canDispatchReplacement(UserSubscriptionEntity user, SubscriptionPaymentRecoveryEntity root,
                                           SubscriptionRecoveryStripeGateway.Snapshot snapshot, SubscriptionRecoveryActionEntity action) {
        JsonObject params = JsonParser.parseString(action.getPayloadJson()).getAsJsonObject();
        String number = metadata(params,"order_no");
        if (number == null || number.isBlank() || !root.getId().equals(action.getRecoveryId())
                || !("recovery-replacement:"+number+":create").equals(action.getActionKey())
                || !root.getStripeCustomerId().equals(action.getTargetId())
                || !matchesReplacementContract(user,root,snapshot,string(params,"customer"),string(params,"currency")))
            return false;
        var replacement = replacements.selectActive(root.getStripeSubscriptionId());
        if (replacement == null || !number.equals(replacement.getOrderNo()) || !root.getId().equals(replacement.getRecoveryId())
                || !root.getStripeSubscriptionId().equals(replacement.getOldSubscriptionId())
                || !root.getClerkUserId().equals(replacement.getClerkUserId())
                || replacement.getCheckoutSessionId()!=null || replacement.getNewSubscriptionId()!=null
                || !("CREATING".equals(replacement.getState()) || "UNKNOWN".equals(replacement.getState()))
                || replacement.getClosedAt()!=null || replacement.getQuoteSnapshot()==null
                || !params.equals(JsonParser.parseString(replacement.getQuoteSnapshot()))) return false;
        var order = orders.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getOrderNo, number).last("FOR UPDATE"));
        return order!=null && number.equals(order.getOrderNo()) && "pending".equals(order.getStatus())
                && "subscription_replacement".equals(order.getOrderType()) && root.getClerkUserId().equals(order.getClerkUserId())
                && replacement.getTargetPlanCode()!=null && replacement.getTargetPlanCode().equals(order.getTargetPlanCode())
                && order.getStripeSubscriptionId()==null
                && root.getCurrency().equalsIgnoreCase(order.getCurrency()) && order.getStripeSessionId()==null
                && order.getStripeInvoiceId()==null && order.getStripePaymentIntentId()==null && order.getPaidAt()==null;
    }

    public ReplacementReservation reserveReplacement(String userId,long id,RechargeOrderEntity order,SessionCreateParams params,Instant expires){
        var root=owned(userId,id);
        var expired = verifiedExpiredPages(root);
        var snapshot=stripe.readInvoice(root.getStripeInvoiceId());
        return checkoutLocked(id,(user,r)->{
            requireReplacementEligible(user,r,snapshot,expired);
            if (!matchesReplacementContract(user,r,snapshot,params.getCustomer(),params.getCurrency())
                    || !r.getCurrency().equalsIgnoreCase(order.getCurrency()))
                throw BillingPricingService.unavailable("Replacement currency changed before reservation");
            if(expires.isAfter(instant(r.getDeadlineAt()))||expires.isBefore(Instant.now().plusSeconds(1800)))throw new BillingDomainException("BILLING_INVOICE_NOT_AVAILABLE","Not enough time remains for checkout");
            var existing=replacements.selectActive(r.getStripeSubscriptionId());if(existing!=null)throw new BillingDomainException("PAYMENT_PROCESSING","Checkout is being verified");
            if(!Objects.equals(order.getClerkUserId(),userId)||!"subscription_replacement".equals(order.getOrderType()))throw new IllegalArgumentException("Invalid replacement order");
            orders.insert(order);
            var replacement=new SubscriptionRecoveryReplacementEntity();replacement.setRecoveryId(id);replacement.setClerkUserId(userId);replacement.setOldSubscriptionId(r.getStripeSubscriptionId());replacement.setOrderNo(order.getOrderNo());replacement.setTargetPlanCode(order.getTargetPlanCode());
            replacement.setState("CREATING");replacement.setActiveSubscriptionKey(r.getStripeSubscriptionId());replacement.setPausedAt(local(snapshot.businessNow()));replacement.setExpiresAt(local(expires));replacement.setQuoteSnapshot(SubscriptionRecoveryStripeGateway.freeze(params.toMap()));replacement.setVersion(0);replacements.insert(replacement);
            var action=addAction(r,"CREATE_CHECKOUT","recovery-replacement:"+order.getOrderNo()+":create",r.getStripeCustomerId(),params.toMap(),null,Instant.now());
            return new ReplacementReservation(id,replacement.getId(),action.getId(),order.getOrderNo(),expires);
        });
    }
    public void assertReplacementEligible(String userId,long id) {
        var root = owned(userId,id);
        var expired = verifiedExpiredPages(root);
        var snapshot = stripe.readInvoice(root.getStripeInvoiceId());
        checkoutLocked(id,(u,r)->{requireReplacementEligible(u,r,snapshot,expired);return null;});
    }

    // Read Stripe outside the transaction. Expired/unpaid is the only immutable negative
    // evidence we can carry across the lock boundary. Do not close a page during a quote.
    private Map<Long,String> verifiedExpiredPages(SubscriptionPaymentRecoveryEntity root) {
        Map<Long,String> expired = new HashMap<>();
        for (var order : BillingDomainServiceImpl.membershipCheckoutOrders(orders,root.getClerkUserId(),false)) {
            String id = order.getStripeSessionId();
            if (id == null || id.isBlank() || order.getId() == null) throw unresolvedPage();
            Session page = stripe.readCheckout(id);
            if (page == null || !id.equals(page.getId()) || !"expired".equals(page.getStatus())
                    || !"unpaid".equals(page.getPaymentStatus())
                    || !root.getClerkUserId().equals(page.getClientReferenceId())
                    || !Objects.equals(root.getStripeCustomerId(),page.getCustomer())) throw unresolvedPage();
            expired.put(order.getId(),id);
        }
        return expired;
    }

    private static BillingDomainException unresolvedPage() {
        return new BillingDomainException("PAYMENT_PROCESSING","Verify the existing membership checkout first");
    }

    private void requireReplacementEligible(UserSubscriptionEntity user,SubscriptionPaymentRecoveryEntity root,
            SubscriptionRecoveryStripeGateway.Snapshot snapshot,Map<Long,String> expired) {
        for (var order : BillingDomainServiceImpl.membershipCheckoutOrders(orders,user.getClerkUserId(),true)) {
            String id = expired.get(order.getId());
            if (id == null || !id.equals(order.getStripeSessionId())) throw unresolvedPage();
        }
        if (checkoutGuard != null) checkoutGuard.checkMembership(user.getClerkUserId(), root.getId());
        BillingDomainServiceImpl.assertMembershipPaymentSettled(orders, user.getClerkUserId(), true);
        if(!Objects.equals(user.getPaymentRecoveryId(),root.getId())||!Objects.equals(user.getStripeSubscriptionId(),root.getStripeSubscriptionId())
                ||root.getOwnerRecoveryId()!=null||!Set.of("OPEN_AUTO","OPEN_MANUAL").contains(root.getStatus())||!"ACTIVE".equals(root.getProtectionState())
                ||root.getAmountPaidMinor()==null||root.getAmountPaidMinor()!=0||snapshot.invoice().getAmountPaid()==null||snapshot.invoice().getAmountPaid()!=0
                ||!freshProtection(snapshot)||!snapshot.businessNow().isBefore(instant(root.getDeadlineAt()))
                ||paymentInFlight(snapshot)||hasUncertainPayment(root,null)||isPaid(snapshot))throw new BillingDomainException("PAYMENT_PROCESSING","Payment status must be refreshed");
    }
    // Stripe reads and action responses may predate an already committed payment.
    private static boolean acceptsCheckoutUpdate(SubscriptionRecoveryReplacementEntity replacement) {
        return !"PAID".equals(replacement.getState()) && !"PROCESSING".equals(replacement.getState())
                && !"EXPIRED".equals(replacement.getState()) && !"CANCELED".equals(replacement.getState());
    }

    private void checkPaymentAvailable(String payment, RechargeOrderEntity order) {
        Long id = order == null ? null : order.getId();
        if (payment == null || payment.isBlank() || !orders.selectObjs(new LambdaQueryWrapper<RechargeOrderEntity>()
                .select(RechargeOrderEntity::getId).eq(RechargeOrderEntity::getStripePaymentIntentId, payment)
                .ne(id != null, RechargeOrderEntity::getId, id).last("LIMIT 1")).isEmpty())
            throw incomplete(order == null ? null : order.getOrderNo());
    }

    private void bindReplacementPage(RechargeOrderEntity order, Session session) {
        if (order.getStripeSessionId() != null && !order.getStripeSessionId().equals(session.getId()))
            throw incomplete(order.getOrderNo());
        if (order.getStripeSessionId() == null) {
            order.setStripeSessionId(session.getId());
            orders.updateById(order);
        }
    }

    private static void verifySessionBinding(SubscriptionRecoveryReplacementEntity replacement, Session session) {
        if (replacement == null || session.getId() == null || session.getId().isBlank()
                || replacement.getCheckoutSessionId() != null && !replacement.getCheckoutSessionId().equals(session.getId())
                || replacement.getNewSubscriptionId() != null && session.getSubscription() != null
                    && !replacement.getNewSubscriptionId().equals(session.getSubscription())) {
            throw incomplete(session.getId());
        }
    }

    // D06: even a failed refund can leave a replacement unsafe to activate. Preserve the
    // receipt for review. Never attempt a second refund or change the existing membership.
    private String replacementRefundState(SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        if (!verifiedCash(snapshot)) throw incomplete(snapshot.invoice().getId());
        Charge charge = snapshot.charge();
        var receipts = stripe.listChargeRefunds(charge.getId());
        if (receipts.isEmpty() && Long.valueOf(0).equals(charge.getAmountRefunded())
                && !Boolean.TRUE.equals(charge.getRefunded())) return null;
        if (receipts.isEmpty()) return "UNVERIFIED";
        try {
            return confirmedRefunds(charge, null, receipts).state();
        } catch (IllegalStateException inconsistent) {
            return "UNVERIFIED";
        }
    }

    private void reconcileReplacement(SubscriptionRecoveryReplacementEntity before, Event event) {
        reconcileReplacement(before, event, null);
    }

    private void reconcileReplacement(SubscriptionRecoveryReplacementEntity before, Event event, String reversalInvoice) {
        var root=recoveries.selectById(before.getRecoveryId());if(root==null)throw incomplete(before.getOrderNo());
        Session session=before.getCheckoutSessionId()==null?stripe.findCheckout(root.getStripeCustomerId(),before.getOrderNo()):stripe.readCheckout(before.getCheckoutSessionId());
        if (reversalInvoice != null && (session == null || !reversalInvoice.equals(session.getInvoice())
                || !"paid".equals(session.getPaymentStatus()))) throw incomplete(reversalInvoice);
        if(session==null){locked(root.getId(),(u,r)->{var replacement=replacements.selectByOrder(before.getOrderNo());
            if (!acceptsCheckoutUpdate(replacement)) return null;
            replacement.setState("UNKNOWN");if(replacement.getUnknownSince()==null)replacement.setUnknownSince(DateTimeFormats.now());
            if(!Instant.now().isBefore(instant(replacement.getUnknownSince()).plusSeconds(86400))||!Instant.now().isBefore(instant(r.getDeadlineAt())))review(r,"REPLACEMENT_RESULT_UNKNOWN");
            replacements.updateById(replacement);recoveries.updateById(r);return null;});return;}
        verifySessionBinding(before, session);
        if(session.getMetadata()==null||!Objects.equals(before.getOrderNo(),session.getMetadata().get("order_no"))||!Objects.equals(root.getStripeCustomerId(),session.getCustomer()))throw incomplete(before.getOrderNo());
        if("paid".equals(session.getPaymentStatus())){
            if(session.getInvoice()==null)throw incomplete(session.getId());
            if ("PAID".equals(before.getState())) return;
            var snapshot=stripe.readInvoice(session.getInvoice());
            String observed = replacementRefundState(snapshot);
            if (reversalInvoice != null) {
                var object = eventObject(event);
                String charge = string(object, "charge.refunded".equals(event.getType()) ? "id" : "charge");
                String intent = string(object,"payment_intent");
                if ((charge != null && !charge.equals(snapshot.charge().getId()))
                        || (intent != null && !intent.equals(snapshot.invoice().getPaymentIntent()))) throw incomplete(reversalInvoice);
            }
            String refundState = reversalInvoice != null && observed == null ? "UNVERIFIED" : observed;
            locked(root.getId(),(user,r)->{var replacement=replacements.selectByOrder(before.getOrderNo());
                verifySessionBinding(replacement,session);
                if("PAID".equals(replacement.getState())){
                    if (reversalInvoice != null) throw incomplete(reversalInvoice);
                    return null;
                }
                var order=orders.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                        .eq(RechargeOrderEntity::getOrderNo,before.getOrderNo()).last("FOR UPDATE"));
                if(order==null)throw incomplete(before.getOrderNo());
                if(!verifiedReplacementPayment(r,replacement,order,session,snapshot))throw incomplete(session.getId());
                // Provider reads precede the user lock. A newer financial hold wins over a stale paid result.
                if (Set.of("refunded", "disputed", "partially_refunded", "refund_pending", "review_required")
                        .contains(Objects.toString(order.getStatus(), ""))) {
                    if (!activeReview(r)) {
                        review(r, "REPLACEMENT_PAYMENT_FINANCIAL_HOLD");
                        recoveries.updateById(r);
                    }
                    return null;
                }
                checkPaymentAvailable(snapshot.invoice().getPaymentIntent(), order);
                order.setStripeSessionId(session.getId());
                replacement.setCheckoutSessionId(session.getId());
                boolean refunded="FULL".equals(refundState);
                boolean disputed=Boolean.TRUE.equals(snapshot.charge().getDisputed());
                if (refundState == null && !disputed && awaitingReplacementActivation(snapshot)) {
                    throw incomplete(session.getId());
                }
                if(refundState != null || disputed || !currentReplacementPeriod(snapshot)){
                    if (refundState != null) order.setFailureReason("replacement_refund_" + refundState.toLowerCase(Locale.ROOT));
                    order.setStatus(refunded?"refunded":disputed?"disputed":"review_required");order.setPriceCents(Math.toIntExact(snapshot.invoice().getAmountPaid()));order.setPaidAt(local(epoch(snapshot.invoice().getStatusTransitions().getPaidAt())));
                    order.setStripeInvoiceId(snapshot.invoice().getId());order.setStripeSubscriptionId(snapshot.subscription().getId());order.setStripePaymentIntentId(snapshot.invoice().getPaymentIntent());orders.updateById(order);
                    replacement.setState("PROCESSING");replacement.setNewSubscriptionId(snapshot.subscription().getId());replacements.updateById(replacement);
                    reviewClose(r,refundState != null || disputed ? "REPLACEMENT_PAYMENT_FINANCIAL_HOLD" : "REPLACEMENT_PERIOD_UNVERIFIED");
                    recoveries.updateById(r);return null;
                }
                if(r.getAccountClosedAt()!=null || !Objects.equals(user.getPaymentRecoveryId(),r.getId())
                        || !Objects.equals(user.getStripeSubscriptionId(),r.getStripeSubscriptionId())){
                    order.setStatus("completed");order.setPriceCents(Math.toIntExact(snapshot.invoice().getAmountPaid()));order.setPaidAt(local(epoch(snapshot.invoice().getStatusTransitions().getPaidAt())));
                    order.setStripeInvoiceId(snapshot.invoice().getId());order.setStripeSubscriptionId(snapshot.invoice().getSubscription());order.setStripePaymentIntentId(snapshot.invoice().getPaymentIntent());orders.updateById(order);
                    replacement.setState("PROCESSING");replacement.setNewSubscriptionId(snapshot.invoice().getSubscription());replacements.updateById(replacement);
                    review(r,"REPLACEMENT_RECEIPT_AFTER_OWNERSHIP_CHANGED");recoveries.updateById(r);return null;
                }
                Boolean cancel = snapshot.subscription().getCancelAtPeriodEnd();
                if (cancel == null) {
                    // Webhook attempts are bounded by the inbox. A scheduler-only observation
                    // has no delivery to retry, so surface the unresolved preference for review.
                    if (event != null) throw incomplete(session.getId());
                    if (!activeReview(r)) {
                        review(r, "REPLACEMENT_RENEWAL_PREFERENCE_UNKNOWN");
                        recoveries.updateById(r);
                    }
                    return null;
                }
                var plan=plans.selectOne(new LambdaQueryWrapper<SubscriptionPlanEntity>().eq(SubscriptionPlanEntity::getPlanCode,replacement.getTargetPlanCode()));if(plan==null)throw incomplete(order.getOrderNo());
                Instant paid=epoch(snapshot.invoice().getStatusTransitions().getPaidAt());Instant end=epoch(snapshot.subscription().getCurrentPeriodEnd());
                Instant quotaEnd="year".equals(plan.getBillingInterval())?SubscriptionRecoveryPolicy.quotaPeriodEnd(paid,"year",1):end;
                replacement.setState("PAID");replacement.setNewSubscriptionId(snapshot.subscription().getId());replacement.setCheckoutSessionId(session.getId());replacement.setClosedAt(DateTimeFormats.now());replacement.setActiveSubscriptionKey(null);replacements.updateById(replacement);
                order.setStatus("completed");order.setPriceCents(Math.toIntExact(snapshot.invoice().getAmountPaid()));order.setPaidAt(local(paid));order.setStripeInvoiceId(snapshot.invoice().getId());order.setStripeSubscriptionId(snapshot.subscription().getId());order.setStripePaymentIntentId(snapshot.invoice().getPaymentIntent());orders.updateById(order);
                user.setStripeSubscriptionId(snapshot.subscription().getId());user.setStripeCustomerId(snapshot.invoice().getCustomer());user.setStripeScheduleId(null);user.setPlanCode(plan.getPlanCode());user.setTier(plan.getTier());user.setStatus(snapshot.subscription().getStatus());user.setPaymentRecoveryId(null);user.setGraceEndAt(null);
                user.setCurrentPeriodStart(local(paid));user.setCurrentPeriodEnd(local(end));user.setQuotaPeriodStart(local(paid));user.setQuotaPeriodEnd(local(quotaEnd));user.setSubscriptionPhase(IntroTrialPlans.PHASE_STANDARD);
                user.setCurrentPeriodTimeZone(DateTimeFormats.APP_ZONE.getId());
                user.setQuotaPeriodTimeZone(DateTimeFormats.APP_ZONE.getId());
                user.setCancelAtPeriodEnd(cancel);
                user.setPendingPlanCode(null);
                user.setPendingEffectiveAt(null);
                user.setPendingUpgradeOrderNo(null);
                user.setPendingUpgradeExpiresAt(null);
                // The old contract's event watermark cannot suppress a new contract update.
                user.setLastStripeEventId(null);
                user.setLastStripeEventCreatedAt(null);
                saveRecoveryUser(user, false, true, true);
                var quota=quotaProvider==null?null:quotaProvider.getIfAvailable();if(quota==null)throw new IllegalStateException("BillingQuotaGateway unavailable");
                quota.resetFromPaidInvoiceAt(user.getClerkUserId(),user.getStripeSubscriptionId(),plan.getPlanCode(),paid,quotaEnd,snapshot.invoice().getId(),requiredBusinessTime(snapshot));quota.resumeEligibleAddonsAt(user.getClerkUserId(),user.getStripeSubscriptionId(),"replacement:"+order.getOrderNo()+":addons",requiredBusinessTime(snapshot));endStudyPasses(r);
                if(r.getEntitlementInvoiceId()!=null){
                    r.setGrantState("HELD");
                    review(r,"OLD_PAYMENT_AFTER_REPLACEMENT");
                }
                r.setCloseReason("REPLACEMENT_PAID");r.setStatus("CLOSING");skipRetries(r,"SWITCHED");r.setNextReconcileAt(DateTimeFormats.now());recoveries.updateById(r);return null;
            });
        }else if("expired".equals(session.getStatus())){
            locked(root.getId(),(u,r)->{
                var replacement=replacements.selectByOrder(before.getOrderNo());
                verifySessionBinding(replacement,session);
                if (!"unpaid".equals(session.getPaymentStatus())) throw incomplete(session.getId());
                if(acceptsCheckoutUpdate(replacement)){
                    replacement.setState("EXPIRED");replacement.setCheckoutSessionId(session.getId());
                    // Late events must not extend the pause interval and cover future retry slots.
                    if(replacement.getClosedAt()==null)replacement.setClosedAt(DateTimeFormats.now());
                    replacement.setActiveSubscriptionKey(null);replacements.updateById(replacement);
                }
                return null;
            });
        }else{
            locked(root.getId(),(u,r)->{
                var replacement = replacements.selectByOrder(before.getOrderNo());
                verifySessionBinding(replacement,session);
                if (!acceptsCheckoutUpdate(replacement)) return null;
                replacement.setCheckoutSessionId(session.getId());
                replacement.setNewSubscriptionId(session.getSubscription());
                if ("complete".equals(session.getStatus())) replacement.setState("PROCESSING");
                else if ("open".equals(session.getStatus()) && "unpaid".equals(session.getPaymentStatus())) replacement.setState("OPEN");
                else throw incomplete(session.getId());
                replacements.updateById(replacement);
                return null;
            });
        }
    }
    private static boolean awaitingReplacementActivation(SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        var sub = snapshot.subscription();
        var period = snapshot.lines().get(0).getPeriod();
        return sub.getStatus() == null || sub.getStatus().isBlank() || "incomplete".equals(sub.getStatus())
                || ("active".equals(sub.getStatus()) && (sub.getCurrentPeriodStart() == null
                || sub.getCurrentPeriodEnd() == null || period == null || period.getStart() == null
                || period.getEnd() == null || snapshot.businessNow() == null));
    }

    private static boolean currentReplacementPeriod(SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        var sub = snapshot.subscription();
        var period = snapshot.lines().get(0).getPeriod();
        Long paid = snapshot.invoice().getStatusTransitions().getPaidAt();
        return "active".equals(sub.getStatus()) && period != null && snapshot.businessNow() != null
                && period.getStart() != null && period.getEnd() != null
                && period.getStart().equals(sub.getCurrentPeriodStart()) && period.getEnd().equals(sub.getCurrentPeriodEnd())
                && period.getStart() <= paid && paid < period.getEnd()
                && snapshot.businessNow().getEpochSecond() < period.getEnd();
    }

    private boolean verifiedReplacementPayment(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryReplacementEntity replacement,
            RechargeOrderEntity order,Session session,SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        if(snapshot.subscription()==null || !isPaid(snapshot) || !verifiedCash(snapshot)
                || !Objects.equals(session.getInvoice(),snapshot.invoice().getId()) || snapshot.invoice().getStatusTransitions()==null || snapshot.invoice().getStatusTransitions().getPaidAt()==null
                || !Objects.equals(root.getStripeCustomerId(),snapshot.invoice().getCustomer()) || !Objects.equals(order.getCurrency(),snapshot.invoice().getCurrency())
                || !Objects.equals(order.getCurrency(),session.getCurrency()) || !Objects.equals(snapshot.invoice().getAmountPaid(),session.getAmountTotal())
                || !Objects.equals(session.getSubscription(),snapshot.invoice().getSubscription()) || !Objects.equals(session.getSubscription(),snapshot.subscription().getId())
                || (order.getStripeInvoiceId()!=null && !order.getStripeInvoiceId().equals(session.getInvoice()))
                || (order.getStripeSessionId()!=null && !order.getStripeSessionId().equals(session.getId()))
                || (order.getStripePaymentIntentId()!=null && !order.getStripePaymentIntentId().equals(snapshot.invoice().getPaymentIntent()))
                || (order.getStripeSubscriptionId()!=null && !order.getStripeSubscriptionId().equals(session.getSubscription()))
                || (replacement.getNewSubscriptionId()!=null && !replacement.getNewSubscriptionId().equals(session.getSubscription()))
                || !Objects.equals(order.getClerkUserId(),root.getClerkUserId()) || !Objects.equals(order.getOrderNo(),replacement.getOrderNo())
                || !"subscription_replacement".equals(order.getOrderType()) || !Objects.equals(replacement.getTargetPlanCode(),order.getTargetPlanCode()))return false;
        var metadata=session.getMetadata();
        if(metadata==null || !"subscription_replacement".equals(metadata.get("purchase_type")) || !Objects.equals(String.valueOf(root.getId()),metadata.get("recovery_id"))
                || !Objects.equals(root.getClerkUserId(),metadata.get("clerk_user_id")) || !Objects.equals(root.getStripeSubscriptionId(),metadata.get("old_subscription_id")))return false;
        var subscriptionMetadata=snapshot.subscription().getMetadata();
        if(subscriptionMetadata==null || !Objects.equals(root.getStripeCustomerId(),snapshot.subscription().getCustomer()))return false;
        for(String key:List.of("order_no","purchase_type","recovery_id","clerk_user_id","old_subscription_id"))
            if(!Objects.equals(metadata.get(key),subscriptionMetadata.get(key)))return false;
        if(order.getQuotedAmountCents()==null || !Objects.equals(order.getQuotedAmountCents().longValue(),session.getAmountSubtotal()))return false;
        var frozen=JsonParser.parseString(replacement.getQuoteSnapshot()).getAsJsonObject();
        if(!frozen.has("line_items") || frozen.getAsJsonArray("line_items").size()!=1 || snapshot.lines()==null || snapshot.lines().size()!=1)return false;
        var quoted=frozen.getAsJsonArray("line_items").get(0).getAsJsonObject();var actual=snapshot.lines().get(0);
        return actual.getPrice()!=null && "subscription".equals(actual.getType()) && !Boolean.TRUE.equals(actual.getProration())
                && Objects.equals(string(quoted,"price"),actual.getPrice().getId()) && quoted.has("quantity")
                && Objects.equals(quoted.get("quantity").getAsLong(),actual.getQuantity()) && Objects.equals(order.getCurrency(),actual.getCurrency());
    }
    public BillingHostedInvoiceResult createHostedInvoice(String userId,long id){
        var root=owned(userId,id);
        var expired = verifiedExpiredPages(root);
        var snapshot=stripe.readInvoice(root.getStripeInvoiceId());
        checkoutLocked(id,(user,r)->{requireReplacementEligible(user,r,snapshot,expired);if(replacements.selectActive(r.getStripeSubscriptionId())!=null)throw new BillingDomainException("PAYMENT_PROCESSING","Checkout is in progress");return null;});
        if(!"open".equals(snapshot.invoice().getStatus())||snapshot.invoice().getHostedInvoiceUrl()==null)throw new BillingDomainException("BILLING_INVOICE_NOT_AVAILABLE","Invoice is not available");
        return BillingHostedInvoiceResult.builder().url(snapshot.invoice().getHostedInvoiceUrl()).build();
    }
    /** Authenticated, read-only lookup: opening a mail link never reconciles or creates payment links. */
    public PaymentRecoverySummary summaryByPublicReference(String userId,String reference){
        var root=new RecoveryPublicLinks(recoveries).owned(userId,reference);
        return summary(userId,root.getId());
    }
    public PaymentRecoverySummary summary(String userId,long id){
        var root=owned(userId,id);var user=users.selectByUser(userId);var current=access.resolve(userId,user==null?null:user.getStripeSubscriptionId());
        if(current.summary()!=null&&String.valueOf(id).equals(current.summary().recoveryId()))return current.summary();
        var invoice = PaymentRecoveryAccessServiceImpl.selectedInvoice(recoveries, root, false);
        return new PaymentRecoverySummary(String.valueOf(id), root.getStatus(), false, root.getDisplayTier(),
                root.getPlanCode(), invoice.getAmountDueMinor(), invoice.getAmountPaidMinor(),
                invoice.getAmountRemainingMinor(), invoice.getCurrency(), root.getFirstFailedAt(), root.getDeadlineAt(),
                null, List.of(), root.getAnchorSyncState(), root.getReviewState(), null, invoice.getStripeInvoiceStatus(), false);
    }
    public void requestReplacementExit(String userId,long id,String orderNo){
        var root=owned(userId,id);locked(id,(u,r)->{var replacement=replacements.selectByOrder(orderNo);
            if(replacement==null||!Objects.equals(replacement.getRecoveryId(),id)||!Objects.equals(replacement.getClerkUserId(),userId))throw new BillingDomainException("BILLING_RECORD_NOT_FOUND","Order not found");
            if(replacement.getCheckoutSessionId()!=null&&!"PAID".equals(replacement.getState()))addAction(r,"EXPIRE_CHECKOUT","recovery:"+id+":expire:"+replacement.getCheckoutSessionId(),replacement.getCheckoutSessionId(),Map.of(),null,Instant.now());
            return null;});
    }
    public SubscriptionRecoveryReplacementEntity replacement(String userId,String orderNo){var result=replacements.selectByOrder(orderNo);if(result==null||!userId.equals(result.getClerkUserId()))throw new BillingDomainException("BILLING_RECORD_NOT_FOUND","Order not found");return result;}
    private SubscriptionPaymentRecoveryEntity owned(String userId,long id){var r=recoveries.selectById(id);if(r==null||!userId.equals(r.getClerkUserId())||r.getOwnerRecoveryId()!=null)throw new BillingDomainException("BILLING_RECORD_NOT_FOUND","Recovery not found");return r;}

    private static boolean switched(SubscriptionPaymentRecoveryEntity root) {
        return "REPLACEMENT_PAID".equals(root.getCloseReason()) || "SWITCHED".equals(root.getStatus());
    }

    record RefundTotals(long confirmed, String state, Map<String,Long> succeeded, Map<String,Long> failed) {}

    // Read every page before taking the membership lock. The charge counter alone cannot
    // distinguish a completed refund from a pending or subsequently failed transfer.
    private RefundTotals confirmedRefunds(Charge charge, String expectedRefund) {
        return confirmedRefunds(charge, expectedRefund, stripe.listChargeRefunds(charge.getId()));
    }

    static RefundTotals confirmedRefunds(Charge charge, String expectedRefund, List<Refund> receipts) {
        var seen = new HashSet<String>();
        Map<String,Long> successful = new LinkedHashMap<>(), returned = new LinkedHashMap<>();
        long total = 0, inFlight = 0;
        boolean failed = false;
        for (Refund refund : receipts) {
            if (refund == null || refund.getId() == null || refund.getId().isBlank() || !seen.add(refund.getId())
                    || !charge.getId().equals(refund.getCharge())
                    || !charge.getPaymentIntent().equals(refund.getPaymentIntent())
                    || !charge.getCurrency().equalsIgnoreCase(refund.getCurrency())
                    || refund.getAmount() == null || refund.getAmount() <= 0
                    || refund.getAmount() > charge.getAmountCaptured()) throw incomplete(charge.getId());
            switch (Objects.toString(refund.getStatus(), "")) {
                case "succeeded" -> {
                    if (refund.getAmount() > charge.getAmountCaptured() - total) throw incomplete(charge.getId());
                    total += refund.getAmount();
                    successful.put(refund.getId(), refund.getAmount());
                }
                case "failed", "canceled" -> { failed = true; returned.put(refund.getId(), refund.getAmount()); }
                case "pending", "requires_action" -> {
                    if (refund.getAmount() > charge.getAmountCaptured() - inFlight) throw incomplete(charge.getId());
                    inFlight += refund.getAmount();
                }
                default -> throw incomplete(charge.getId());
            }
        }
        if (seen.isEmpty() || (expectedRefund != null && !seen.contains(expectedRefund))
                || charge.getAmountRefunded() == null || charge.getAmountRefunded() < total
                || charge.getAmountRefunded() > charge.getAmountCaptured()
                || inFlight > charge.getAmountCaptured() - total
                || charge.getAmountRefunded() - total > inFlight) throw incomplete(charge.getId());
        return new RefundTotals(total, total == charge.getAmountCaptured() ? "FULL" :
                inFlight > 0 ? "PENDING" : failed ? "FAILED" : "PARTIAL", successful, returned);
    }

    private void verifyOldCharge(SubscriptionPaymentRecoveryEntity parent,
            SubscriptionRecoveryStripeGateway.Snapshot snapshot, Charge charge, JsonObject object,
            String chargeId, String invoiceId, boolean refundObject) {
        String intent = string(object,"payment_intent");
        if (!isPaid(snapshot) || !verifiedCash(snapshot) || charge == null || charge.getId() == null
                || !invoiceId.equals(snapshot.invoice().getId())
                || (chargeId != null && !chargeId.equals(charge.getId()))
                || !charge.getId().equals(snapshot.charge().getId())
                || (intent != null && !intent.equals(charge.getPaymentIntent()))
                || !snapshot.invoice().getPaymentIntent().equals(charge.getPaymentIntent())
                || !invoiceId.equals(charge.getInvoice())
                || !parent.getStripeCustomerId().equals(charge.getCustomer())
                || !snapshot.invoice().getCurrency().equalsIgnoreCase(charge.getCurrency())
                || !snapshot.invoice().getAmountPaid().equals(charge.getAmountCaptured())
                || (refundObject && string(object,"id")==null)) throw incomplete(invoiceId);
        if (snapshot.invoice().getPaymentIntent().isBlank() || charge.getId().isBlank()) throw incomplete(invoiceId);
    }

    private void verifyOldOrder(SubscriptionPaymentRecoveryEntity root, SubscriptionPaymentRecoveryEntity row,
                                RechargeOrderEntity order, SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        if (order == null || !root.getClerkUserId().equals(order.getClerkUserId())
                || !root.getStripeSubscriptionId().equals(order.getStripeSubscriptionId())
                || !row.getStripeInvoiceId().equals(order.getStripeInvoiceId())
                || !"subscription".equals(order.getOrderType())
                || (order.getStripePaymentIntentId() != null && snapshot.invoice().getPaymentIntent() != null
                    && !snapshot.invoice().getPaymentIntent().equals(order.getStripePaymentIntentId()))
                || !row.getCurrency().equalsIgnoreCase(order.getCurrency()) || order.getPriceCents() == null
                || order.getPriceCents().longValue() != snapshot.invoice().getAmountPaid()) throw incomplete(row.getStripeInvoiceId());
    }

    // All pages are fetched by the gateway before the membership lock is acquired.
    private RefundTotals snapshotRefunds(SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        Charge charge = snapshot.charge();
        if (charge == null) return null;
        var collection = charge.getRefunds();
        boolean empty = collection == null || collection.getData() == null || collection.getData().isEmpty();
        if (empty && !Boolean.TRUE.equals(charge.getRefunded())
                && (charge.getAmountRefunded() == null || charge.getAmountRefunded() == 0)
                && (collection == null || Boolean.FALSE.equals(collection.getHasMore()))) return null;
        if (!empty && Boolean.FALSE.equals(collection.getHasMore()) && verifiedCash(snapshot)) {
            try {
                var totals = confirmedRefunds(charge, null, collection.getData());
                if (!totals.failed().isEmpty()) return new RefundTotals(totals.confirmed(), "FAILED",
                        totals.succeeded(), totals.failed());
                return totals;
            } catch (IllegalStateException inconsistent) {
                // Hold this receipt for review without using the charge counter as cash.
            }
        }
        return new RefundTotals(0, "UNVERIFIED", Map.of(), Map.of());
    }

    private static boolean unresolvedRefund(String state) {
        return "PENDING".equals(state) || "FAILED".equals(state) || "UNVERIFIED".equals(state);
    }

    private void reconcilePaidRefund(SubscriptionPaymentRecoveryEntity row,
                                     SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        var totals = snapshotRefunds(snapshot);
        if (totals == null) return;
        if ("UNVERIFIED".equals(row.getRefundState()) && !"FAILED".equals(totals.state())) return;
        if ("UNVERIFIED".equals(totals.state())) {
            if (!"FULL".equals(row.getRefundState())) row.setRefundState("UNVERIFIED");
            return;
        }
        try {
            saveRefundEvidence(row, totals);
        } catch (IllegalStateException conflict) {
            // A stale snapshot cannot undo a confirmed refund or its subsequent return.
            if (!"FULL".equals(row.getRefundState()) && !"FAILED".equals(row.getRefundState()))
                row.setRefundState("UNVERIFIED");
        }
    }

    private void saveRefundEvidence(SubscriptionPaymentRecoveryEntity row, RefundTotals totals) {
        var proof = JsonParser.parseString(row.getPaymentEvidence()).getAsJsonObject();
        long returned = 0;
        if (proof.has("refund_receipts")) {
            var prior = proof.getAsJsonObject("refund_receipts");
            for (var entry : prior.getAsJsonObject("succeeded").entrySet()) {
                String id = entry.getKey();
                long amount = entry.getValue().getAsLong();
                if (Objects.equals(totals.succeeded().get(id), amount)) continue;
                if (!Objects.equals(totals.failed().get(id), amount)) throw incomplete(row.getStripeInvoiceId());
                returned += amount;
            }
            // A second attempt has its own ID. A failed transfer cannot become a new successful refund.
            for (var entry : prior.getAsJsonObject("failed").entrySet()) {
                if (!Objects.equals(totals.failed().get(entry.getKey()), entry.getValue().getAsLong()))
                    throw incomplete(row.getStripeInvoiceId());
            }
        }
        if (row.getRefundedAmountMinor() != null && totals.confirmed() < row.getRefundedAmountMinor() - returned)
            throw incomplete(row.getStripeInvoiceId());
        proof.add("refund_receipts", JSON.toJsonTree(Map.of("succeeded", totals.succeeded(), "failed", totals.failed())));
        row.setPaymentEvidence(JSON.toJson(proof));
        row.setRefundedAmountMinor(totals.confirmed());
        row.setRefundState(totals.state());
    }

    private void applyOldRefund(SubscriptionPaymentRecoveryEntity row, RechargeOrderEntity order, RefundTotals totals) {
        saveRefundEvidence(row, totals);
        order.setStatus(switch (totals.state()) {
            case "FULL" -> "refunded";
            case "PARTIAL" -> "partially_refunded";
            default -> "review_required";
        });
        order.setFailureReason("recovery_refund_" + totals.state().toLowerCase(Locale.ROOT));
    }

    private boolean holdUnsettledReplacement(Invoice invoice, Event event) {
        String subscription = invoice.getSubscription();
        if (subscription == null || invoice.getCustomer() == null) return false;
        var replacement = replacements.selectByNewSubscription(subscription);
        if (replacement == null) {
            // A paid Checkout can be visible in Stripe before CREATE_CHECKOUT is acknowledged.
            var pending = recoveries.selectOpenByCustomer(invoice.getCustomer()).stream()
                    .anyMatch(r -> replacements.selectActive(r.getStripeSubscriptionId()) != null);
            if (!pending) return false;
            var sub = stripe.readSubscription(subscription);
            if (sub == null || !subscription.equals(sub.getId()) || !invoice.getCustomer().equals(sub.getCustomer()))
                throw incomplete(invoice.getId());
            var meta = sub.getMetadata();
            if (meta == null || !"subscription_replacement".equals(meta.get("purchase_type"))) return false;
            replacement = replacements.selectByOrder(meta.get("order_no"));
            if (replacement == null) throw incomplete(invoice.getId());
        }
        if ("PAID".equals(replacement.getState())) return false;
        reviewLaterReplacementInvoice(replacement, subscription, invoice.getId());
        reconcileReplacement(replacement, event, invoice.getId());
        return true;
    }

    private static boolean reportsRefundFailure(Event event, JsonObject object) {
        return "refund.failed".equals(event.getType()) || "failed".equals(string(object,"status"))
                || "canceled".equals(string(object,"status"));
    }

    private static boolean refundConflict(Event event, JsonObject object, Charge paid, Charge current) {
        if (!Objects.equals(paid.getAmountRefunded(), current.getAmountRefunded())
                || !Objects.equals(paid.getRefunded(), current.getRefunded())
                || !Objects.equals(paid.getPaymentIntent(), current.getPaymentIntent())
                || !Objects.equals(paid.getInvoice(), current.getInvoice())
                || !Objects.equals(paid.getCustomer(), current.getCustomer())
                || !Objects.equals(paid.getCurrency(), current.getCurrency())
                || !Objects.equals(paid.getAmountCaptured(), current.getAmountCaptured())) return true;
        if ("charge.refunded".equals(event.getType())) return paid.getRefunds() == null
                || paid.getRefunds().getData() == null || paid.getRefunds().getData().isEmpty();
        return reportsRefundFailure(event, object) && paid.getRefunds().getData().stream().noneMatch(receipt -> receipt != null
                && Objects.equals(receipt.getId(), string(object,"id"))
                && ("failed".equals(receipt.getStatus()) || "canceled".equals(receipt.getStatus())));
    }

    // detachPaidCycle releases the pointer before the ordinary handler records its sale.
    // The old schedule may already be gone. Verify the durable renewal under the user lock,
    // and retry a delivery in the handoff gap instead of adopting it as an old debt.
    private boolean detachedRenewal(UserSubscriptionEntity user, SubscriptionPaymentRecoveryEntity root,
                                    SubscriptionRecoveryStripeGateway.Snapshot snapshot) {
        var invoice = snapshot.invoice();
        if (!"PAID".equals(root.getStatus()) || currentRecovery(user, root)
                || !"subscription_update".equals(invoice.getBillingReason()) || !isPaid(snapshot)) return false;
        var boundary = instant(root.getEntitlementEndAt());
        var start = firstPeriodStart(snapshot);
        var created = epoch(invoice.getCreated());
        if (boundary == null || start == null || created == null || start.isBefore(boundary)
                || created.isBefore(boundary)) return false;
        var order = orders.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getStripeInvoiceId, invoice.getId()).last("LIMIT 1"));
        if (order == null || !"subscription_renewal".equals(order.getOrderType())
                || !root.getClerkUserId().equals(order.getClerkUserId())
                || !root.getStripeSubscriptionId().equals(order.getStripeSubscriptionId())
                || !invoice.getId().equals(order.getStripeInvoiceId())
                || invoice.getPaymentIntent() == null || !invoice.getPaymentIntent().equals(order.getStripePaymentIntentId())
                || order.getPriceCents() == null || !Objects.equals(invoice.getAmountPaid(), order.getPriceCents().longValue())
                || invoice.getCurrency() == null || !invoice.getCurrency().equalsIgnoreCase(order.getCurrency()))
            throw incomplete(invoice.getId());
        return true;
    }

    private static FinancialReviewRequiredException disputeReview(String invoice) {
        return new FinancialReviewRequiredException("Verify recovery dispute for invoice " + invoice);
    }

    private String verifiedDispute(SubscriptionPaymentRecoveryEntity root, SubscriptionRecoveryStripeGateway.Snapshot payment,
                                   Charge charge, Dispute dispute, JsonObject object, String invoice) {
        String id = string(object,"id");
        String chargeId = string(object,"charge");
        String sentStatus = string(object,"status");
        String pi = payment.invoice().getPaymentIntent();
        Long amount = payment.invoice().getAmountPaid();
        String currency = payment.invoice().getCurrency();
        if (id == null || id.isBlank() || chargeId == null || pi == null || currency == null || dispute == null
                || !id.equals(dispute.getId()) || !chargeId.equals(dispute.getCharge()) || !pi.equals(dispute.getPaymentIntent())
                || amount == null || !amount.equals(dispute.getAmount()) || !currency.equalsIgnoreCase(dispute.getCurrency())
                || !amount.toString().equals(string(object,"amount"))
                || !currency.equalsIgnoreCase(string(object,"currency"))
                || !pi.equals(string(object,"payment_intent"))
                || sentStatus == null || !sentStatus.equals(dispute.getStatus())
                || charge == null || !Boolean.TRUE.equals(charge.getPaid()) || !Boolean.TRUE.equals(charge.getCaptured())
                || !"succeeded".equals(charge.getStatus()) || !amount.equals(charge.getAmount())
                || !Long.valueOf(0).equals(charge.getAmountRefunded()) || Boolean.TRUE.equals(charge.getRefunded())
                || snapshotRefunds(payment) != null) throw disputeReview(invoice);
        try {
            verifyOldCharge(root,payment,charge,object,chargeId,invoice,false);
        } catch (IllegalStateException mismatch) {
            throw disputeReview(invoice);
        }
        return switch (Objects.toString(dispute.getStatus(),"")) {
            case "needs_response", "under_review" -> "OPEN";
            case "lost" -> "LOST";
            case "won" -> "WON";
            default -> throw disputeReview(invoice);
        };
    }

    // Called under the user and recovery locks. A dispute may freeze an existing
    // period, but it must never create a grant or replace a different dispute.
    private void applyDispute(UserSubscriptionEntity user, SubscriptionPaymentRecoveryEntity root,
                              SubscriptionPaymentRecoveryEntity row, SubscriptionRecoveryStripeGateway.Snapshot payment,
                              String id, String incoming) {
        String invoice = payment.invoice().getId();
        String previous = row.getDisputeState();
        boolean same = id.equals(row.getLastDisputeId());
        boolean won = "WON".equals(incoming);
        if (row.getLastDisputeId()!=null && !same) throw disputeReview(invoice);
        if (same && (incoming.equals(previous) || "WON".equals(previous)
                || "LOST".equals(previous) && "OPEN".equals(incoming))) return;
        if (!"NONE".equals(Objects.toString(row.getRefundState(),"NONE"))
                || row.getRefundedAmountMinor()!=null && row.getRefundedAmountMinor()>0
                || upgradeEvents.hasInvoiceRefund(invoice,payment.invoice().getPaymentIntent())) throw disputeReview(invoice);

        boolean selected = invoice.equals(root.getEntitlementInvoiceId());
        boolean prior = switched(root) || root.getEntitlementInvoiceId()!=null && !selected;
        var order = orders.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getStripeInvoiceId,invoice).last("LIMIT 1 FOR UPDATE"));
        if (order != null) {
            try { verifyOldOrder(root,row,order,payment); }
            catch (IllegalStateException mismatch) { throw disputeReview(invoice); }
            if (!payment.invoice().getPaymentIntent().equals(order.getStripePaymentIntentId())
                    || !root.getPlanCode().equals(order.getPlanCode())
                    || ("disputed".equals(order.getStatus()) && !("recovery_dispute:"+id).equals(order.getFailureReason()))
                    || !Set.of("completed","disputed").contains(Objects.toString(order.getStatus(),"")))
                throw disputeReview(invoice);
        }
        if (!prior && (!currentRecovery(user,root) || root.getAccountClosedAt()!=null
                || !root.getStripeCustomerId().equals(user.getStripeCustomerId()) || !equivalentPaidLine(root,payment)
                || "PAYMENT_REFUNDED".equals(root.getCloseReason()))) throw disputeReview(invoice);
        if (selected && !prior) {
            Instant now = requiredBusinessTime(payment);
            var proof = row.getPaymentEvidence() == null ? null : JsonParser.parseString(row.getPaymentEvidence()).getAsJsonObject();
            var paidAt = payment.invoice().getStatusTransitions() == null ? null : payment.invoice().getStatusTransitions().getPaidAt();
            if (order == null || proof == null || paidAt == null
                    || (!same && !"GRANTED".equals(root.getGrantState()))
                    || !invoice.equals(string(proof,"invoice_id"))
                    || !payment.charge().getId().equals(string(proof,"charge_id"))
                    || !payment.invoice().getPaymentIntent().equals(string(proof,"payment_intent_id"))
                    || !payment.invoice().getAmountPaid().toString().equals(string(proof,"amount_paid"))
                    || !paidAt.toString().equals(string(proof,"paid_at"))
                    || payment.subscription()==null || !root.getStripeSubscriptionId().equals(payment.subscription().getId())
                    || !root.getStripeCustomerId().equals(payment.subscription().getCustomer())
                    || !"PAID".equals(root.getStatus()) || !root.getPlanCode().equals(user.getPlanCode())
                    || root.getEntitlementStartAt()==null || root.getEntitlementEndAt()==null
                    || !root.getEntitlementStartAt().equals(user.getCurrentPeriodStart())
                    || !root.getEntitlementEndAt().equals(user.getCurrentPeriodEnd())
                    || now.isBefore(instant(root.getEntitlementStartAt())) || !now.isBefore(instant(root.getEntitlementEndAt())))
                throw disputeReview(invoice);
        }
        if (won && (!same || !"OPEN".equals(previous) || order == null || !"disputed".equals(order.getStatus())
                || !("recovery_dispute:"+id).equals(order.getFailureReason())
                || !prior && (!selected || !"HELD".equals(root.getGrantState()) || "IN_PROGRESS".equals(root.getReviewState())
                    || activeReview(root) && !"SELECTED_PAYMENT_FINANCIAL_HOLD".equals(root.getReviewReason()))))
            throw disputeReview(invoice);

        row.setLastDisputeId(id);
        row.setDisputeState(incoming);
        if (order == null) {
            if (prior && activeReview(root)) throw disputeReview(invoice);
            // A formal dispute can arrive before the invoice is recorded. The
            // OPEN/LOST state above prevents any transient grant for this cash.
            fillInvoice(row,payment);
            applyPaid(user,root,row,payment);
        } else {
            order.setStatus(won?"completed":"disputed");
            order.setFailureReason((won?"recovery_dispute_won:":"recovery_dispute:")+id);
            orders.updateById(order);
        }
        if (!prior && selected) {
            var quota = quotaProvider.getIfAvailable();
            if (quota == null) throw new IllegalStateException("BillingQuotaGateway unavailable");
            if (won) {
                root.setGrantState("GRANTED");
                quota.resumeEligibleAddonsAt(user.getClerkUserId(),root.getStripeSubscriptionId(),
                        "recovery:dispute-won:"+id,requiredBusinessTime(payment));
            } else {
                if ("GRANTED".equals(root.getGrantState())) {
                    root.setGrantState("HELD");
                    quota.pauseAddonsAt(user.getClerkUserId(),root.getStripeSubscriptionId(),
                            "recovery:dispute:"+id,requiredBusinessTime(payment));
                }
                if (!activeReview(root)) review(root,"SELECTED_PAYMENT_FINANCIAL_HOLD");
            }
        } else if (prior && !activeReview(root)) {
            review(root, switched(root) ? "OLD_PAYMENT_AFTER_REPLACEMENT" : "NON_ENTITLEMENT_PAYMENT_FINANCIAL_REVIEW");
        }
        if (row!=root) recoveries.updateById(row);
        recoveries.updateById(root);
    }

    private boolean processFinancialEvent(Event event,JsonObject object){
        String chargeId=event.getType().equals("charge.refunded")?string(object,"id"):string(object,"charge");
        String invoiceId=string(object,"invoice");
        Invoice invoice=invoiceId==null?stripe.invoiceForPayment(string(object,"payment_intent"),chargeId):stripe.readInvoice(invoiceId).invoice();
        if(invoice==null)return false;
        if (invoiceId != null && !invoiceId.equals(invoice.getId())) throw incomplete(invoiceId);
        var owned=recoveries.selectByInvoice(invoice.getId());
        boolean refundObject = event.getType().startsWith("refund.") || "charge.refund.updated".equals(event.getType());
        boolean refundEvent = refundObject || "charge.refunded".equals(event.getType());
        if (owned == null && refundEvent && holdUnsettledReplacement(invoice, event)) return true;
        var parent=owned==null?latestRoot(invoice.getSubscription()):owned.getOwnerRecoveryId()==null?owned:recoveries.selectById(owned.getOwnerRecoveryId());
        if(parent==null)return false;
        var snapshot=stripe.readInvoice(invoice.getId());
        if(owned==null && !belongsToWindow(parent,snapshot))return false;
        if (!Objects.equals(parent.getStripeCustomerId(),snapshot.invoice().getCustomer())
                || !Objects.equals(parent.getStripeSubscriptionId(),snapshot.invoice().getSubscription())) {
            if (event.getType().startsWith("charge.dispute.")) throw disputeReview(invoice.getId());
            throw incomplete(invoice.getId());
        }
        Charge charge=chargeId==null?snapshot.charge():stripe.readCharge(chargeId);
        String dispute = event.getType().startsWith("charge.dispute.")
                ? verifiedDispute(parent,snapshot,charge,stripe.readDispute(string(object,"id")),object,invoice.getId()) : null;
        if (!switched(parent) && refundEvent) {
            Charge paid = snapshot.charge();
            if (!isPaid(snapshot) || !verifiedCash(snapshot) || charge == null || !paid.getId().equals(chargeId)
                    || !paid.getId().equals(charge.getId())
                    || (string(object,"payment_intent") != null && !paid.getPaymentIntent().equals(string(object,"payment_intent"))))
                throw incomplete(invoice.getId());
            if (refundObject && (paid.getRefunds() == null || paid.getRefunds().getData() == null
                    || paid.getRefunds().getData().stream().noneMatch(item -> item != null
                        && item.getId() != null && item.getId().equals(string(object,"id"))))) throw incomplete(invoice.getId());
        }
        if (switched(parent)) {
            verifyOldCharge(parent, snapshot, charge, object, chargeId, invoice.getId(), refundObject);
        }
        boolean conflict = !switched(parent) && refundEvent && refundConflict(event, object, snapshot.charge(), charge);
        RefundTotals receipts = switched(parent) && refundEvent
                ? confirmedRefunds(charge, refundObject ? string(object,"id") : null) : null;
        // A return can arrive before Stripe's list reflects it. A different failed
        // transfer cannot corroborate this event. Leave the old receipt intact for retry.
        if (receipts != null && refundObject && reportsRefundFailure(event, object)
                && !receipts.failed().containsKey(string(object, "id"))) throw incomplete(invoice.getId());
        return locked(parent.getId(),(user,root)->{
            if (switched(root) != switched(parent) || (switched(root) && !Objects.equals(root.getVersion(),parent.getVersion())))
                throw incomplete(invoice.getId());
            var row=Objects.equals(root.getStripeInvoiceId(),invoice.getId())?root:recoveries.selectByInvoice(invoice.getId());
            if (row == null && detachedRenewal(user, root, snapshot)) return false;
            if(row==null){insertChild(root,snapshot,event);row=recoveries.selectByInvoice(invoice.getId());}
            if(row==null || row!=root && !Objects.equals(row.getOwnerRecoveryId(),root.getId()))throw incomplete(invoice.getId());
            if (dispute != null) {
                applyDispute(user,root,row,snapshot,string(object,"id"),dispute);
                return true;
            }
            fillInvoice(row,snapshot);
            if (conflict) {
                row.setRefundState("UNVERIFIED");
                if (!activeReview(root)) review(root, "REFUND_EVIDENCE_CONFLICT");
            }
            if(isPaid(snapshot))applyPaid(user,root,row,snapshot);
            boolean source=Objects.equals(root.getEntitlementInvoiceId(),row.getStripeInvoiceId());
            if (switched(root) && isPaid(snapshot)) {
                // This receipt is evidence only. The replacement now owns the user's membership.
                root.setGrantState("HELD");
                row.setGrantState("HELD");
                review(root, "OLD_PAYMENT_AFTER_REPLACEMENT");
            } else if(source){
                if("OPEN".equals(row.getDisputeState())||"LOST".equals(row.getDisputeState())||"FULL".equals(row.getRefundState())){
                    root.setGrantState("HELD");review(root,"SELECTED_PAYMENT_FINANCIAL_HOLD");
                    if(Objects.equals(user.getStripeSubscriptionId(),root.getStripeSubscriptionId())&&Objects.equals(user.getPaymentRecoveryId(),root.getId())){
                        var quota=quotaProvider.getIfAvailable();if(quota==null)throw new IllegalStateException("BillingQuotaGateway unavailable");
                        quota.pauseAddonsAt(user.getClerkUserId(),root.getStripeSubscriptionId(),"recovery:financial:"+event.getId(),requiredBusinessTime(snapshot));
                        if("FULL".equals(row.getRefundState())){root.setCloseReason("PAYMENT_REFUNDED");root.setStatus("CLOSING");root.setNextReconcileAt(DateTimeFormats.now());}
                    }
                }
            } else if (!"PARTIAL".equals(row.getRefundState()) || !activeReview(root)) {
                review(root,"NON_ENTITLEMENT_PAYMENT_FINANCIAL_REVIEW");
            }
            var order=orders.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>().eq(RechargeOrderEntity::getStripeInvoiceId,row.getStripeInvoiceId()).last("LIMIT 1 FOR UPDATE"));
            if (switched(root) || refundEvent) verifyOldOrder(root, row, order, snapshot);
            if (!switched(root) && unresolvedRefund(row.getRefundState())) {
                if (order != null && !"PENDING".equals(row.getRefundState())) {
                    order.setStatus("review_required");
                    order.setFailureReason("recovery_refund_" + row.getRefundState().toLowerCase(Locale.ROOT));
                    orders.updateById(order);
                }
            } else if (receipts != null) {
                applyOldRefund(row, order, receipts);
                orders.updateById(order);
            // recordPaidOrder already handled a partial refund of the selected invoice.
            // Keep pre-existing holds, including a separate order review, unchanged.
            } else if (order != null && (switched(root) ? !"review_required".equals(order.getStatus())
                    : !"PARTIAL".equals(row.getRefundState()))) {
                if("FULL".equals(row.getRefundState()))order.setStatus("refunded");else if("PARTIAL".equals(row.getRefundState()))order.setStatus("partially_refunded");else if("OPEN".equals(row.getDisputeState())||"LOST".equals(row.getDisputeState()))order.setStatus("disputed");orders.updateById(order);}
            if(row!=root)recoveries.updateById(row);recoveries.updateById(root);return true;
        });
    }
    private SubscriptionRecoveryStripeGateway.WriteResult executeApplicationAction(SubscriptionRecoveryActionEntity action,SubscriptionPaymentRecoveryEntity root){
        var payload=SubscriptionRecoveryStripeGateway.thaw(action.getPayloadJson());
        switch(action.getActionType()){
            case "CAPTURE_FAILURE" -> {
                if(analytics==null)throw new IllegalStateException("Analytics unavailable");
                analytics.capture(root.getClerkUserId(),com.studyagent.common.analytics.AnalyticsEvents.BILLING_PAYMENT_FAILED,payload);
                return new SubscriptionRecoveryStripeGateway.WriteResult("UNKNOWN",null,"local_adapter_completed; external delivery not acknowledged",null);
            }
            case "NOTIFY_INTERNAL_FAILURE" -> {
                var gateway=internalNotifications==null?null:internalNotifications.getIfAvailable();if(gateway==null)throw new IllegalStateException("Internal notification gateway unavailable");
                gateway.notifyPaymentFailed(BillingPaymentFailedNotifyRequest.builder().notifyEventId(action.getActionKey()).clerkUserId(root.getClerkUserId()).purchaseType("subscription")
                        .planCode(root.getPlanCode()).priceCents(Math.toIntExact(((Number)payload.get("amount_minor")).longValue())).currency(root.getCurrency()).invoiceId(root.getStripeInvoiceId())
                        .failureReason(Objects.toString(payload.get("decline_code"),"unknown")).stripeEventType(Objects.toString(payload.get("event_type"),"unknown")).build());
                return new SubscriptionRecoveryStripeGateway.WriteResult("UNKNOWN",null,"local_adapter_completed; provider delivery not acknowledged",null);
            }
            case "NOTIFY_REVIEW" -> {
                var gateway=internalNotifications==null?null:internalNotifications.getIfAvailable();if(gateway==null)throw new IllegalStateException("Internal notification gateway unavailable");
                gateway.notifyBillingReviewRequired(BillingReviewNotifyRequest.builder().stripeEventId(action.getActionKey()).stripeEventType("payment_recovery.review_due").objectId(root.getStripeInvoiceId()).status(root.getStatus()).reason(Objects.toString(payload.get("reason"),"review_due")+"; assignee="+Objects.toString(payload.get("assignee"),"UNASSIGNED")+"; due="+Objects.toString(payload.get("due_at"),"")).attemptCount(0).build());
                return new SubscriptionRecoveryStripeGateway.WriteResult("UNKNOWN",null,"review notification adapter completed; provider delivery not acknowledged",null);
            }
            case "SEND_EMAIL" -> {
                var result=emailSender.send(action.getPayloadJson(),action.getProviderIdempotencyKey());
                return new SubscriptionRecoveryStripeGateway.WriteResult(result.state(),result.messageId(),result.error(),null);
            }
            case "END_STUDY_PASS" -> {
                // Local supersession already committed. Register each network target as a separate durable action.
                String subscription=Objects.toString(payload.get("subscription_id"),null),checkout=Objects.toString(payload.get("checkout_id"),null);
                Session session=checkout==null?null:stripe.readCheckout(checkout);
                if(session!=null && (!Objects.equals(checkout,session.getId()) || !Objects.equals(root.getStripeCustomerId(),session.getCustomer())))throw incomplete(checkout);
                if(subscription==null && session!=null)subscription=session.getSubscription();
                final Subscription current=subscription==null?null:stripe.readSubscription(subscription);
                if(current!=null && !Objects.equals(root.getStripeCustomerId(),current.getCustomer()))throw incomplete(subscription);
                var receipt=session!=null && "paid".equals(session.getPaymentStatus()) && session.getInvoice()!=null?stripe.readInvoice(session.getInvoice()):null;
                locked(root.getId(),(u,r)->{
                    if(current!=null&& !"canceled".equals(current.getStatus())){
                        String target=current.getSchedule()==null?current.getId():current.getSchedule();
                        addAction(r,current.getSchedule()==null?"CANCEL_SUBSCRIPTION":"CANCEL_SCHEDULE",action.getActionKey()+":cancel:"+target,target,SubscriptionRecoveryStripeGateway.cancelParams(),null,Instant.now());
                    }
                    if(session!=null&&"open".equals(session.getStatus())&&!"paid".equals(session.getPaymentStatus()))addAction(r,"EXPIRE_CHECKOUT",action.getActionKey()+":expire:"+session.getId(),session.getId(),Map.of(),null,Instant.now());
                    else if(session!=null&&"paid".equals(session.getPaymentStatus()))recordSupersededPassReceipt(r,action,session,receipt);
                    recoveries.updateById(r);return null;
                });return new SubscriptionRecoveryStripeGateway.WriteResult("SUCCEEDED",null,"child cleanup intents persisted",null);
            }
            default -> throw new IllegalArgumentException("Unknown application action");
        }
    }

    private void recordSupersededPassReceipt(SubscriptionPaymentRecoveryEntity root,SubscriptionRecoveryActionEntity cleanup,Session session,SubscriptionRecoveryStripeGateway.Snapshot payment) {
        var payload=SubscriptionRecoveryStripeGateway.thaw(cleanup.getPayloadJson());long passId=((Number)payload.get("study_pass_id")).longValue();
        var pass=passes==null?null:passes.selectById(passId);
        if(pass==null || !Objects.equals(root.getClerkUserId(),pass.getClerkUserId()))throw incomplete(String.valueOf(passId));
        review(root,"SUPERSEDED_STUDY_PASS_PAYMENT:"+(payment==null?session==null?String.valueOf(passId):session.getId():payment.invoice().getId()));
        if(payment==null || !isPaid(payment) || !verifiedCash(payment))return;
        String expectedSub=pass.getStripeSubscriptionId()==null?session==null?null:session.getSubscription():pass.getStripeSubscriptionId();
        if(expectedSub==null || !Objects.equals(expectedSub,payment.invoice().getSubscription()) || !Objects.equals(root.getStripeCustomerId(),payment.invoice().getCustomer()))throw incomplete(payment.invoice().getId());
        var order=orders.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>().eq(RechargeOrderEntity::getStripeInvoiceId,payment.invoice().getId()).last("LIMIT 1"));
        if(order==null && pass.getOrderId()!=null){var pending=orders.selectById(pass.getOrderId());if(pending!=null && (pending.getStripeInvoiceId()==null || Objects.equals(pending.getStripeInvoiceId(),payment.invoice().getId())))order=pending;}
        boolean insert=order==null;
        if(insert){order=new RechargeOrderEntity();order.setOrderNo("recovery_pass_"+payment.invoice().getId());order.setOrderType("study_pass");order.setClerkUserId(root.getClerkUserId());order.setPackageCode(pass.getPassCode());}
        if(!Objects.equals(root.getClerkUserId(),order.getClerkUserId()) || !"study_pass".equals(order.getOrderType()))throw incomplete(payment.invoice().getId());
        if (!insert && CheckoutRefundEvidence.protectedReceipt(order)) return;
        var totals = snapshotRefunds(payment);
        String incoming = totals != null && "FULL".equals(totals.state()) ? "refunded"
                : totals != null && unresolvedRefund(totals.state()) ? "review_required"
                : Boolean.TRUE.equals(payment.charge().getDisputed()) ? "disputed" : "completed";
        if("refunded".equals(incoming) || !Set.of("refunded","partially_refunded","disputed").contains(Objects.toString(order.getStatus(),"")))order.setStatus(incoming);
        order.setCurrency(payment.invoice().getCurrency());order.setPriceCents(Math.toIntExact(payment.invoice().getAmountPaid()));order.setPaidAt(payment.invoice().getStatusTransitions()==null?null:local(epoch(payment.invoice().getStatusTransitions().getPaidAt())));
        order.setStripeInvoiceId(payment.invoice().getId());order.setStripeSubscriptionId(expectedSub);order.setStripePaymentIntentId(payment.invoice().getPaymentIntent());if(session!=null)order.setStripeSessionId(session.getId());order.setFailureReason("superseded_pass_paid_review");
        if(insert)orders.insert(order);else orders.updateById(order);
        if(!"refunded".equals(pass.getStatus()))pass.setStatus("superseded");if(pass.getLastPaidInvoiceId()==null)pass.setLastPaidInvoiceId(payment.invoice().getId());passes.updateById(pass);
    }
    private LocalDateTime reviewDue(LocalDateTime entered){
        LocalDateTime due=entered;int days=0;while(days<2){due=due.plusDays(1);var date=due.toLocalDate();
            if(config.getReviewWorkingDates().contains(date)||(!config.getReviewHolidays().contains(date)&&due.getDayOfWeek()!=DayOfWeek.SATURDAY&&due.getDayOfWeek()!=DayOfWeek.SUNDAY))days++;
        }return due;
    }
    public void registerOverdueReviewAlerts(){
        var now=DateTimeFormats.now();
        for(long id:recoveries.selectOverdueReviewIds(now,config.getBatchSize()))locked(id,(u,r)->{
            if(!Set.of("OPEN","IN_PROGRESS").contains(r.getReviewState()))return null;
            LocalDateTime due=r.getReviewNextFollowupAt()==null?r.getReviewDueAt():r.getReviewNextFollowupAt();if(due==null||due.isAfter(now))return null;
            Map<String,Object> payload=new LinkedHashMap<>();payload.put("reason",r.getReviewReason());payload.put("assignee",r.getReviewAssignee());payload.put("due_at",DateTimeFormats.formatApi(due));
            addAction(r,"NOTIFY_REVIEW","recovery:"+r.getId()+":review:"+DateTimeFormats.toEpochSecond(due),r.getStripeInvoiceId(),payload,null,Instant.now());return null;
        });
    }
    public BillingPortalSessionResult createPortalSession(String userId,long id,String purpose,Map<String,Object> params){
        var root=owned(userId,id);
        if(!Objects.equals(root.getStripeCustomerId(),params.get("customer")))throw new IllegalArgumentException("Portal customer must match current recovery");
        if(!Set.of("manage","payment_method_update").contains(purpose))throw new BillingDomainException("INVALID_PORTAL_PURPOSE","Invalid portal purpose");
        var action=locked(id,(user,r)->{
            if(!Objects.equals(user.getPaymentRecoveryId(),r.getId())||!Objects.equals(user.getStripeSubscriptionId(),r.getStripeSubscriptionId()))throw new BillingDomainException("PAYMENT_PROCESSING","Refresh current account before opening portal");
            boolean methodOnly="payment_method_update".equals(purpose)||methodOnlyPortal(r);
            String expected=methodOnly?config.getPortalMethodOnlyConfigurationId():config.getPortalManagementConfigurationId();
            if(expected==null||expected.isBlank()||!expected.equals(params.get("configuration")))throw new BillingDomainException("BILLING_INVOICE_NOT_AVAILABLE","Verified restricted portal configuration is required");
            return addAction(r,"CREATE_PORTAL","recovery:"+id+":portal:"+UUID.randomUUID(),r.getStripeCustomerId(),params,null,Instant.now());
        });
        var response=new java.util.concurrent.atomic.AtomicReference<com.stripe.model.billingportal.Session>();
        immediateResponse.set(object->{if(object instanceof com.stripe.model.billingportal.Session portal)response.set(portal);});
        try{
            runDueAction(action.getId());var saved=actions.selectById(action.getId());
            if(saved==null||!"SUCCEEDED".equals(saved.getStatus())||response.get()==null)throw new BillingDomainException("PAYMENT_PROCESSING","Portal session result is being verified");
            return BillingPortalSessionResult.builder().url(response.get().getUrl()).build();
        }finally{immediateResponse.remove();}
    }
    public boolean requiresMethodOnlyPortal(String user,long id){return methodOnlyPortal(owned(user,id));}
    private boolean methodOnlyPortal(SubscriptionPaymentRecoveryEntity r){
        return replacements.selectActive(r.getStripeSubscriptionId())!=null||Set.of("CLOSING","REVIEW").contains(r.getStatus())||hasUncertainPayment(r,null)
                ||("PAID".equals(r.getStatus())&&!"CONFIRMED".equals(r.getAnchorSyncState()))||Set.of("OPEN","IN_PROGRESS").contains(Objects.toString(r.getReviewState(),"NONE"))
                ||(r.getAmountPaidMinor()!=null&&r.getAmountPaidMinor()>0&&!"PAID".equals(r.getStatus()));
    }
    public SubscriptionRecoveryReplacementEntity activeReplacement(String user,long id){var r=owned(user,id);return replacements.selectActive(r.getStripeSubscriptionId());}
}
