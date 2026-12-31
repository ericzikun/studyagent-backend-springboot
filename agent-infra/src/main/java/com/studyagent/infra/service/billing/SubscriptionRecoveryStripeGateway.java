package com.studyagent.infra.service.billing;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.*;
import com.stripe.exception.*;
import com.stripe.model.*;
import com.stripe.model.checkout.Session;
import com.stripe.model.testhelpers.TestClock;
import com.stripe.net.RequestOptions;
import com.stripe.param.SubscriptionScheduleUpdateParams;
import com.studyagent.infra.entity.SubscriptionRecoveryActionEntity;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.time.Clock;
import java.time.Duration;
import java.util.*;

/** All recovery Stripe I/O lives here. Writes require a claimed, frozen, persisted action. */
@Component
public class SubscriptionRecoveryStripeGateway {
    @Autowired(required=false) private RecoveryTestClockSupport testClockSupport;
    private final Clock evidenceClock;
    public SubscriptionRecoveryStripeGateway(){this(Clock.systemUTC());}
    SubscriptionRecoveryStripeGateway(Clock clock){this.evidenceClock=clock;}
    public record FirstFailure(Instant occurredAt,String source,String eventId,String chargeId,Instant businessObservedAt){
        public FirstFailure(Instant occurredAt,String source,String eventId,String chargeId){this(occurredAt,source,eventId,chargeId,null);}
    }
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.USE_LONG_FOR_INTS).enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    public record Snapshot(Invoice invoice, Subscription subscription, SubscriptionSchedule schedule,
            List<InvoiceLineItem> lines, PaymentIntent paymentIntent, Charge charge, Instant businessNow) {}
    public record Preview(Invoice invoice,List<InvoiceLineItem> lines){}
    public record WriteResult(String state, String requestId, String error, StripeObject object) {}

    static Map<String,Object> retryParams(){return Map.of("off_session",true);}
    static Map<String,Object> cancelParams(){return Map.of("invoice_now",false,"prorate",false);}
    static Map<String,Object> finalizeParams(){return Map.of("auto_advance",false);}
    static Map<String,Object> shiftParams(String invoice,Instant end){
        return Map.of("trial_end",end.getEpochSecond(),"proration_behavior","none","pause_collection","",
                "metadata",Map.of("payment_recovery_invoice_id",invoice));
    }
    static String freeze(Map<String,Object> map){
        try{return JSON.writeValueAsString(map);}catch(Exception e){throw new IllegalArgumentException("Invalid recovery action payload",e);}
    }
    static Map<String,Object> thaw(String json){
        try{return JSON.readValue(json,new TypeReference<LinkedHashMap<String,Object>>(){});}catch(Exception e){throw new IllegalArgumentException("Invalid frozen recovery payload",e);}
    }
    public Invoice readInvoiceHeader(String id){outsideTransaction();try{return Invoice.retrieve(id);}catch(StripeException e){throw readFailure(id,e);}}
    public Snapshot readInvoice(String id) {
        outsideTransaction();
        if(testClockSupport!=null)testClockSupport.safeRuntime();
        try {
            Invoice invoice=Invoice.retrieve(id);
            if(invoice.getSubscription()==null) return new Snapshot(invoice,null,null,List.of(),null,null,Instant.now());
            List<InvoiceLineItem> lines=new ArrayList<>();
            if(invoice.getLines()==null)throw new IllegalStateException("RECOVERY_INVOICE_LINES_UNKNOWN:"+id);
            if(Boolean.FALSE.equals(invoice.getLines().getHasMore()))lines.addAll(invoice.getLines().getData());
            else for(var line:invoice.getLines().list(Map.of("limit",100L)).autoPagingIterable())lines.add(line);
            PaymentIntent pi=invoice.getPaymentIntent()==null?null:PaymentIntent.retrieve(invoice.getPaymentIntent());
            Charge charge=pi==null||pi.getLatestCharge()==null?null:Charge.retrieve(pi.getLatestCharge());
            // Read refund history outside membership transactions, including returned
            // transfers where Stripe has already reset amount_refunded to zero.
            if (charge != null && Boolean.TRUE.equals(charge.getPaid()) && Boolean.TRUE.equals(charge.getCaptured())) {
                var receipts = new RefundCollection();
                receipts.setData(listChargeRefunds(charge.getId()));
                receipts.setHasMore(false);
                charge.setRefunds(receipts);
            }
            Subscription sub=null;SubscriptionSchedule schedule=null;
            try {
                sub=Subscription.retrieve(invoice.getSubscription());
                if(sub.getSchedule()!=null)schedule=SubscriptionSchedule.retrieve(sub.getSchedule());
            } catch(StripeException metadataFailure) {
                // Cash proof is independent of renewal metadata. Unpaid reads still fail closed.
                if(!"paid".equals(invoice.getStatus()))throw metadataFailure;
            }
            Instant businessNow=Instant.now();
            if(sub!=null && Boolean.FALSE.equals(sub.getLivemode())&&sub.getTestClock()!=null){
                var clock=TestClock.retrieve(sub.getTestClock());
                if(testClockSupport!=null)testClockSupport.observeReadyClock(sub,clock);
                businessNow=Instant.ofEpochSecond(clock.getFrozenTime());
            }
            return new Snapshot(invoice,sub,schedule,List.copyOf(lines),pi,charge,businessNow);
        } catch(StripeException e){throw readFailure(id,e);}
    }
    public FirstFailure readFirstFailure(Snapshot snapshot,Event incoming){
        outsideTransaction();
        var invoice=snapshot.invoice();
        if(invoice.getCreated()==null || incoming.getCreated()==null)throw new IllegalStateException("RECOVERY_FIRST_FAILURE_HISTORY_UNKNOWN:"+invoice.getId());
        boolean testClock=snapshot.subscription()!=null && Boolean.FALSE.equals(snapshot.subscription().getLivemode()) && snapshot.subscription().getTestClock()!=null;
        if(testClock){
            if(testClockSupport!=null)return testClockSupport.firstFailure(snapshot,incoming);
            throw new IllegalStateException("RECOVERY_FIRST_FAILURE_TEST_CLOCK_BUSINESS_EVIDENCE_REQUIRED:"+invoice.getId());
        }
        try{
            long historyStart=invoice.getCreated();
            if(Instant.ofEpochSecond(historyStart).isBefore(evidenceClock.instant().minus(Duration.ofDays(30))))throw new IllegalStateException("RECOVERY_FIRST_FAILURE_HISTORY_EXPIRED:"+invoice.getId());
            var charges=new LinkedHashMap<String,Charge>();FirstFailure first=null;
            if(invoice.getPaymentIntent()!=null)for(var charge:Charge.list(Map.of("payment_intent",invoice.getPaymentIntent(),"limit",100L)).autoPagingIterable()){
                if(!Objects.equals(invoice.getCustomer(),charge.getCustomer()) || !Objects.equals(invoice.getPaymentIntent(),charge.getPaymentIntent())
                        || charge.getInvoice()!=null && !Objects.equals(invoice.getId(),charge.getInvoice()))throw new IllegalStateException("RECOVERY_FIRST_FAILURE_CHARGE_SCOPE_UNKNOWN:"+invoice.getId());
                charges.put(charge.getId(),charge);
            }
            var events=Event.list(Map.of("types",List.of("invoice.payment_failed","invoice.payment_action_required"),"created",Map.of("gte",historyStart),"limit",100L));
            for(var event:events.autoPagingIterable())first=firstFailureEvent(first,event,invoice,charges);
            first=firstFailureEvent(first,incoming,invoice,charges);
            if(first==null || first.occurredAt().isBefore(Instant.ofEpochSecond(invoice.getCreated())))throw new IllegalStateException("RECOVERY_FIRST_FAILURE_HISTORY_UNKNOWN:"+invoice.getId());
            if(Instant.ofEpochSecond(historyStart).isBefore(evidenceClock.instant().minus(Duration.ofDays(30))))throw new IllegalStateException("RECOVERY_FIRST_FAILURE_HISTORY_EXPIRED:"+invoice.getId());
            Instant observed=evidenceClock.instant();
            return new FirstFailure(first.occurredAt(),first.source(),first.eventId(),first.chargeId(),observed);
        }catch(StripeException e){throw readFailure(invoice.getId(),e);}
    }
    private FirstFailure firstFailureEvent(FirstFailure first,Event event,Invoice invoice,Map<String,Charge> charges) throws StripeException {
        if(!Set.of("invoice.payment_failed","invoice.payment_action_required").contains(Objects.toString(event.getType(),"")))return first;
        var raw=com.google.gson.JsonParser.parseString(event.getDataObjectDeserializer().getRawJson()).getAsJsonObject();
        if(!raw.has("id") || !invoice.getId().equals(raw.get("id").getAsString()))return first;
        if(event.getCreated()==null)throw new IllegalStateException("RECOVERY_FIRST_FAILURE_EVENT_TIME_UNKNOWN:"+invoice.getId());
        String chargeId=raw.has("charge") && !raw.get("charge").isJsonNull()?raw.get("charge").isJsonPrimitive()?raw.get("charge").getAsString():raw.getAsJsonObject("charge").get("id").getAsString():null;
        Charge charge=chargeId==null?null:charges.get(chargeId);
        if(charge==null && chargeId!=null){charge=Charge.retrieve(chargeId);if(!Objects.equals(invoice.getCustomer(),charge.getCustomer()) || !Objects.equals(invoice.getId(),charge.getInvoice()))throw new IllegalStateException("RECOVERY_FIRST_FAILURE_EVENT_SCOPE_UNKNOWN:"+invoice.getId());charges.put(chargeId,charge);}
        first=earlier(first,new FirstFailure(Instant.ofEpochSecond(event.getCreated()),"stripe_failure_event_history",event.getId(),chargeId));
        return first;
    }
    private static FirstFailure earlier(FirstFailure current,FirstFailure candidate){return current==null || candidate.occurredAt().isBefore(current.occurredAt())?candidate:current;}
    public List<SubscriptionSchedule> listSubscriptionSchedules(String customerId,String subscriptionId){
        outsideTransaction();try{
            var matches=new ArrayList<SubscriptionSchedule>();
            for(var schedule:SubscriptionSchedule.list(Map.of("customer",customerId,"limit",100L)).autoPagingIterable())
                if(Objects.equals(subscriptionId,schedule.getSubscription()) || Objects.equals(subscriptionId,schedule.getReleasedSubscription()))matches.add(schedule);
            return List.copyOf(matches);
        }catch(StripeException e){throw readFailure(subscriptionId,e);}
    }
    public Subscription readSubscription(String id){outsideTransaction();try{return Subscription.retrieve(id);}catch(StripeException e){throw readFailure(id,e);}}
    public SubscriptionSchedule readSchedule(String id){outsideTransaction();try{return SubscriptionSchedule.retrieve(id);}catch(StripeException e){throw readFailure(id,e);}}
    public Preview preview(String subscriptionId){
        outsideTransaction();try{
            var invoice=Invoice.upcoming(Map.of("subscription",subscriptionId));var lines=new ArrayList<InvoiceLineItem>();
            for(var line:Invoice.upcomingLines(Map.of("subscription",subscriptionId,"limit",100L)).autoPagingIterable())lines.add(line);
            return new Preview(invoice,List.copyOf(lines));
        }catch(StripeException e){throw readFailure(subscriptionId,e);}
    }
    public PaymentMethod readPaymentMethod(String id){outsideTransaction();try{return PaymentMethod.retrieve(id);}catch(StripeException e){throw readFailure(id,e);}}
    public Customer readCustomer(String id){outsideTransaction();try{return Customer.retrieve(id);}catch(StripeException e){throw readFailure(id,e);}}
    public PaymentIntent readUpgradePayment(String id) {
        outsideTransaction();
        try { return PaymentIntent.retrieve(id); }
        catch (StripeException e) { throw readFailure(id, e); }
    }
    public Charge readCharge(String id){outsideTransaction();try{return Charge.retrieve(id);}catch(StripeException e){throw readFailure(id,e);}}
    // A Simulation pass has no recharge_order. Bind the paid Checkout to its
    // original line, payment and captured charge before any local entitlement.
    public boolean hasSimulationPaymentConflict(Session event, String expectedPrice) {
        outsideTransaction();
        Session page = readCheckout(event.getId());
        String user = event.getClientReferenceId();
        if (page == null || !event.getId().equals(page.getId())
                || !"payment".equals(page.getMode()) || !"complete".equals(page.getStatus())
                || !"paid".equals(page.getPaymentStatus()) || !user.equals(page.getClientReferenceId())
                || !event.getPaymentIntent().equals(page.getPaymentIntent())
                || !event.getAmountTotal().equals(page.getAmountTotal())
                || !event.getCurrency().equalsIgnoreCase(page.getCurrency())
                || page.getMetadata() == null || page.getLineItems() == null
                || Boolean.TRUE.equals(page.getLineItems().getHasMore())
                || page.getLineItems().getData() == null || page.getLineItems().getData().size() != 1)
            return true;
        var line = page.getLineItems().getData().get(0);
        if (line == null || line.getPrice() == null || !expectedPrice.equals(line.getPrice().getId())
                || !Long.valueOf(1L).equals(line.getQuantity())) return true;
        for (String key : List.of("clerk_user_id", "purchase_type", "pass_code", "checkout_attempt_id", "stripe_price_id"))
            if (!Objects.equals(page.getMetadata().get(key), event.getMetadata().get(key))) return true;

        var intent = readUpgradePayment(page.getPaymentIntent());
        if (intent == null || !page.getPaymentIntent().equals(intent.getId())
                || !"succeeded".equals(intent.getStatus()) || intent.getMetadata() == null
                || !page.getAmountTotal().equals(intent.getAmountReceived())
                || !page.getCurrency().equalsIgnoreCase(intent.getCurrency())
                || intent.getLatestCharge() == null || intent.getLatestCharge().isBlank()) return true;
        for (String key : List.of("clerk_user_id", "purchase_type", "pass_code"))
            if (!Objects.equals(page.getMetadata().get(key), intent.getMetadata().get(key))) return true;

        var charge = readCharge(intent.getLatestCharge());
        return charge == null || !intent.getLatestCharge().equals(charge.getId())
                || !"succeeded".equals(charge.getStatus()) || !page.getAmountTotal().equals(charge.getAmount())
                || !intent.getId().equals(charge.getPaymentIntent())
                || !page.getCurrency().equalsIgnoreCase(charge.getCurrency())
                || !page.getAmountTotal().equals(charge.getAmountCaptured())
                || !Boolean.TRUE.equals(charge.getPaid()) || !Boolean.TRUE.equals(charge.getCaptured())
                || !Boolean.FALSE.equals(charge.getRefunded()) || !Long.valueOf(0).equals(charge.getAmountRefunded())
                || !Boolean.FALSE.equals(charge.getDisputed());
    }

    // Payment-scoped lookup also covers a missing or delayed dispute webhook.
    public List<Dispute> paymentDisputes(String paymentId) {
        outsideTransaction();
        try {
            var page = Dispute.list(com.stripe.param.DisputeListParams.builder()
                    .setPaymentIntent(paymentId).setLimit(2L).build());
            if (page == null || page.getData() == null || !Boolean.FALSE.equals(page.getHasMore()))
                throw new IllegalStateException("Incomplete dispute history");
            return page.getData();
        } catch (StripeException e) {
            throw readFailure(paymentId, e);
        }
    }

    public boolean hasPaymentRefund(String paymentId) {
        outsideTransaction();
        // Even a failed transfer can leave charge.amount_refunded at zero.
        try {
            var page = Refund.list(Map.of("payment_intent", paymentId, "limit", 1L));
            if (page == null || page.getData() == null) throw new IllegalStateException("Missing payment refund history");
            return !page.getData().isEmpty() || Boolean.TRUE.equals(page.getHasMore());
        } catch (StripeException e) {
            throw readFailure(paymentId, e);
        }
    }

    public List<Refund> listChargeRefunds(String chargeId) {
        outsideTransaction();
        try {
            List<Refund> refunds = new ArrayList<>();
            for (Refund refund : Refund.list(Map.of("charge", chargeId, "limit", 100L)).autoPagingIterable()) {
                refunds.add(refund);
            }
            return List.copyOf(refunds);
        } catch (StripeException e) {
            throw readFailure(chargeId, e);
        }
    }
    public Dispute readDispute(String id){outsideTransaction();try{return Dispute.retrieve(id);}catch(StripeException e){throw readFailure(id,e);}}
    public Session findCheckout(String customerId,String orderNo){
        outsideTransaction();try{
            for(var session:Session.list(Map.of("customer",customerId,"limit",100L)).autoPagingIterable())
                if(session.getMetadata()!=null&&orderNo.equals(session.getMetadata().get("order_no")))return session;
            return null;
        }catch(StripeException e){throw readFailure(orderNo,e);}
    }
    public Session readCheckout(String id){outsideTransaction();try{return Session.retrieve(id,com.stripe.param.checkout.SessionRetrieveParams.builder().addExpand("line_items.data.price").build(),null);}catch(StripeException e){throw readFailure(id,e);}}
    public List<Invoice> listCustomerInvoices(String customerId){
        outsideTransaction();try{List<Invoice> invoices=new ArrayList<>();for(var invoice:Invoice.list(Map.of("customer",customerId,"limit",100L)).autoPagingIterable())invoices.add(invoice);return invoices;}
        catch(StripeException e){throw readFailure(customerId,e);}
    }
    public List<Invoice> listInvoices(String subscriptionId){
        outsideTransaction();try{
            List<Invoice> invoices=new ArrayList<>();
            for(var invoice:Invoice.list(Map.of("subscription",subscriptionId,"limit",100L)).autoPagingIterable())invoices.add(invoice);
            return invoices;
        }catch(StripeException e){throw readFailure(subscriptionId,e);}
    }
    public Invoice invoiceForPayment(String paymentIntentId,String chargeId){
        outsideTransaction();try{
            Charge charge=chargeId==null?null:Charge.retrieve(chargeId);
            if(charge!=null&&charge.getInvoice()!=null)return Invoice.retrieve(charge.getInvoice());
            if(paymentIntentId!=null){
                PaymentIntent pi=PaymentIntent.retrieve(paymentIntentId);
                if(pi.getLatestCharge()!=null){charge=Charge.retrieve(pi.getLatestCharge());if(charge.getInvoice()!=null)return Invoice.retrieve(charge.getInvoice());}
            }
            return null;
        }catch(StripeException e){throw readFailure(chargeId==null?paymentIntentId:chargeId,e);}
    }
    static boolean receiptPending(Invoice invoice, PaymentIntent intent, Charge charge) {
        if (intent != null && ("processing".equals(intent.getStatus()) || "requires_capture".equals(intent.getStatus()))) return true;
        // The invoice is read before its PI/Charge. A newer cash receipt must settle before another payment or close.
        long recorded=invoice.getAmountPaid()==null?0:invoice.getAmountPaid();
        // Failed Link charges can retain captured=true and a positive amount_captured without any cash receipt.
        // Exclude only an explicit failed/unpaid attempt confirmed by its PI; incomplete or conflicting reads still wait.
        boolean failedWithoutReceipt=intent!=null && "requires_payment_method".equals(intent.getStatus())
                && Long.valueOf(0).equals(intent.getAmountReceived()) && charge!=null
                && "failed".equals(charge.getStatus()) && Boolean.FALSE.equals(charge.getPaid())
                && charge.getBalanceTransaction()==null;
        return intent!=null&&(("succeeded".equals(intent.getStatus())&&recorded==0)
                ||intent.getAmountReceived()!=null&&intent.getAmountReceived()>recorded)
                ||charge!=null&&!failedWithoutReceipt&&(charge.getAmountCaptured()!=null&&charge.getAmountCaptured()>recorded
                ||recorded==0&&Boolean.TRUE.equals(charge.getPaid()));
    }
    // This read is after the lease was claimed. A failure here precedes any write.
    private WriteResult closeInvoice(String type, String target, Map<String,Object> params, RequestOptions options)
            throws StripeException {
        Invoice invoice;
        boolean finalizeDraft = "FINALIZE_INVOICE".equals(type);
        try {
            invoice = Invoice.retrieve(target);
            if (!target.equals(invoice.getId())) return new WriteResult("FAILED",null,"invoice_id_mismatch",null);
            if (("paid".equals(invoice.getStatus()) && Long.valueOf(0).equals(invoice.getAmountRemaining()))
                    || "void".equals(invoice.getStatus()) || (finalizeDraft && "open".equals(invoice.getStatus())))
                return new WriteResult("SKIPPED",null,"invoice_already_terminal",invoice);
            boolean eligible = finalizeDraft ? "draft".equals(invoice.getStatus())
                    : "open".equals(invoice.getStatus()) || "uncollectible".equals(invoice.getStatus());
            if (!eligible || !Long.valueOf(0).equals(invoice.getAmountPaid()))
                return new WriteResult("READY",null,"invoice_state_changed",null);
            var pi = invoice.getPaymentIntent() == null ? null : PaymentIntent.retrieve(invoice.getPaymentIntent());
            String chargeId = pi != null && pi.getLatestCharge() != null ? pi.getLatestCharge() : invoice.getCharge();
            var charge = chargeId == null ? null : Charge.retrieve(chargeId);
            if (receiptPending(invoice,pi,charge))
                return new WriteResult("READY",null,"invoice_payment_pending",null);
        } catch (StripeException | RuntimeException unavailable) {
            return new WriteResult("READY",null,"invoice_preflight_unavailable",null);
        }
        Invoice result = finalizeDraft ? invoice.finalizeInvoice(params,options) : invoice.voidInvoice(params,options);
        return new WriteResult("SUCCEEDED",result.getLastResponse()==null?null:result.getLastResponse().requestId(),null,result);
    }

    public WriteResult execute(SubscriptionRecoveryActionEntity action){
        return execute(action, null);
    }
    WriteResult expireReplacement(SubscriptionRecoveryActionEntity action, Session page) {
        if (!"EXPIRE_CHECKOUT".equals(action.getActionType()) || page == null || page.getId() == null
                || !page.getId().equals(action.getTargetId()) || !"open".equals(page.getStatus())
                || !"unpaid".equals(page.getPaymentStatus())) throw new IllegalArgumentException("Unverified checkout expiry");
        return execute(action, page);
    }
    private WriteResult execute(SubscriptionRecoveryActionEntity action, Session expiryPage) {
        outsideTransaction();
        if(testClockSupport!=null)testClockSupport.safeRuntime();
        if(!"DISPATCHING".equals(action.getStatus())||action.getProviderIdempotencyKey()==null||action.getPayloadJson()==null)
            throw new IllegalStateException("Recovery writes require a claimed persistent action");
        Map<String,Object> params=thaw(action.getPayloadJson());
        RequestOptions options=RequestOptions.builder().setIdempotencyKey(action.getProviderIdempotencyKey()).setMaxNetworkRetries(0).build();
        String target=action.getTargetId();
        try {
            if ("FINALIZE_INVOICE".equals(action.getActionType()) || "VOID_INVOICE".equals(action.getActionType()))
                return closeInvoice(action.getActionType(), target, params, options);
            StripeObject object=switch(action.getActionType()){
                case "DISABLE_ADVANCE", "RESTORE_ADVANCE" -> Invoice.retrieve(target).update(params,options);
                case "PAUSE_COLLECTION", "SHIFT_RENEWAL", "RELEASE_PAUSE", "SET_CANCEL_PREFERENCE" -> Subscription.retrieve(target).update(params,options);
                case "RETRY_PAY" -> Invoice.retrieve(target).pay(params,options);
                case "CANCEL_SUBSCRIPTION" -> Subscription.retrieve(target).cancel(params,options);
                case "CANCEL_SCHEDULE" -> SubscriptionSchedule.retrieve(target).cancel(params,options);
                case "RELEASE_SCHEDULE" -> SubscriptionSchedule.retrieve(target).release(params,options);
                case "CREATE_CHECKOUT" -> Session.create(params,options);
                case "CREATE_PORTAL" -> com.stripe.model.billingportal.Session.create(params,options);
                case "EXPIRE_CHECKOUT" -> (expiryPage != null ? expiryPage : Session.retrieve(target)).expire(params,options);
                case "UPDATE_METHOD" -> {
                    String resource=Objects.toString(params.remove("resource"),"");
                    String method=Objects.toString(params.get("default_payment_method"),"");
                    if("schedule".equals(resource)){
                        if(method.isBlank())throw new IllegalArgumentException("Schedule payment method is required");
                        var scheduleParams=SubscriptionScheduleUpdateParams.builder()
                                .setDefaultSettings(SubscriptionScheduleUpdateParams.DefaultSettings.builder()
                                        .setDefaultPaymentMethod(method).build())
                                .build();
                        yield SubscriptionSchedule.retrieve(target).update(scheduleParams,options);
                    }
                    yield switch(resource){case "subscription"->Subscription.retrieve(target).update(params,options);
                        case "invoice"->Invoice.retrieve(target).update(params,options);
                        default->throw new IllegalArgumentException("Invalid payment-method target");};
                }
                default -> throw new IllegalArgumentException("Unsupported Stripe recovery action: "+action.getActionType());
            };
            return new WriteResult("SUCCEEDED",object.getLastResponse()==null?null:object.getLastResponse().requestId(),null,object);
        }catch(CardException e){
            var nativeError=e.getStripeError();var proof=nativeError==null?null:nativeError.getPaymentIntent();
            if(proof==null)proof=new PaymentIntent();
            // Preserve the real HTTP error response for forward-compatible advice fields without creating an error->PI cycle.
            var receiptError=new com.stripe.model.StripeError();receiptError.setDeclineCode(nativeError!=null&&nativeError.getDeclineCode()!=null?nativeError.getDeclineCode():e.getDeclineCode());
            if(nativeError!=null)receiptError.setLastResponse(nativeError.getLastResponse());
            proof.setLastPaymentError(receiptError);if(proof.getLatestCharge()==null&&e.getCharge()!=null)proof.setLatestCharge(e.getCharge());
            return new WriteResult("DECLINED",e.getRequestId(),e.getDeclineCode(),proof);
        }catch(InvalidRequestException e){
            if ("CREATE_CHECKOUT".equals(action.getActionType())) return checkoutFailure(action, e);
            return new WriteResult("FAILED",e.getRequestId(),Objects.toString(e.getCode(),"invalid_request"),null);
        }catch(StripeException e){
            return new WriteResult("UNKNOWN",e.getRequestId(),e.getClass().getSimpleName(),null);
        }
    }
    private static final Set<String> CHECKOUT_VALIDATION_CODES = Set.of(
            "parameter_invalid_boolean", "parameter_invalid_empty", "parameter_invalid_integer",
            "parameter_invalid_string_blank", "parameter_invalid_string_empty", "parameter_missing",
            "parameter_unknown", "resource_missing", "url_invalid", "currency_not_supported",
            "amount_too_large", "amount_too_small");
    private static final Set<String> CHECKOUT_VALIDATION_PARAMS = Set.of(
            "customer", "currency", "expires_at", "mode", "client_reference_id", "allow_promotion_codes",
            "line_items", "line_items[0][price]", "line_items[0][quantity]", "success_url", "cancel_url",
            "subscription_data", "metadata");

    private static WriteResult checkoutFailure(SubscriptionRecoveryActionEntity action, InvalidRequestException e) {
        String request = e.getRequestId();
        if (request == null || !request.matches("req_[A-Za-z0-9_]{1,92}")) request = null;
        var unverified = new WriteResult("FAILED", request, "checkout_unverified", null);
        StripeError detail = e.getStripeError();
        if (request == null || !Integer.valueOf(400).equals(e.getStatusCode()) || e.getCause() != null
                || detail == null || !"invalid_request_error".equals(detail.getType())
                || detail.getPaymentIntent() != null || detail.getCharge() != null || detail.getSetupIntent() != null
                || detail.getPaymentMethod() != null || detail.getDeclineCode() != null
                || !firstCheckoutDispatch(action)) return unverified;

        var response = detail.getLastResponse();
        if (response != null && (response.code() != 400 || !request.equals(response.requestId())
                || (response.idempotencyKey() != null && !action.getProviderIdempotencyKey().equals(response.idempotencyKey()))
                || !"false".equalsIgnoreCase(response.headers().firstValue("Stripe-Should-Retry").orElse("false"))
                || !"false".equalsIgnoreCase(response.headers().firstValue("Idempotent-Replayed").orElse("false")))) {
            return unverified;
        }
        // Never copy provider text, metadata paths or unknown codes into persisted evidence.
        String code = detail.getCode();
        String param = detail.getParam();
        if (!Objects.equals(code, e.getCode()) || !Objects.equals(param, e.getParam())
                || (code == null && param == null)
                || (code != null && !CHECKOUT_VALIDATION_CODES.contains(code))
                || (param != null && !CHECKOUT_VALIDATION_PARAMS.contains(param))) return unverified;
        String reason = "checkout_rejected:" + Objects.toString(code, "none") + ":" + Objects.toString(param, "none");
        return reason.length() <= 96 ? new WriteResult("FAILED", request, reason, null) : unverified;
    }

    private static boolean firstCheckoutDispatch(SubscriptionRecoveryActionEntity action) {
        // markDispatched increments the DB count only. The claimed object still has the pre-dispatch count.
        if (!Integer.valueOf(0).equals(action.getTransportAttempts()) || action.getFirstDispatchedAt() == null
                || action.getProviderIdempotencyKey().isBlank() || action.getProviderRequestId() != null
                || action.getChargeId() != null || action.getPaymentIntentId() != null || action.getLastError() != null) {
            return false;
        }
        if (action.getResultJson() == null) return true;
        try {
            var evidence = thaw(action.getResultJson());
            return evidence != null && Set.of("before_charge_id", "before_latest_invoice", "before_invoice_ids")
                    .containsAll(evidence.keySet());
        } catch (IllegalArgumentException invalidEvidence) {
            return false;
        }
    }

    private static void outsideTransaction(){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Recovery network I/O cannot run inside a database transaction");
    }
    private static IllegalStateException readFailure(String id,StripeException e){
        return new com.studyagent.service.domain.billing.PaymentRecoveryReadException(
                id,e.getStatusCode(),e.getCode(),e.getRequestId(),e);
    }
}
