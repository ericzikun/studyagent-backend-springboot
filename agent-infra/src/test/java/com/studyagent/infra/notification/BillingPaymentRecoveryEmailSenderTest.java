package com.studyagent.infra.notification;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.infra.entity.SubscriptionPaymentRecoveryEntity;
import com.studyagent.infra.service.billing.PaymentRecoveryProperties;
import com.studyagent.service.domain.user.ClerkClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.reactive.function.client.*;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Mono;
import java.net.URI;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BillingPaymentRecoveryEmailSenderTest {
    private static final LocalDateTime MAIL_DEADLINE = LocalDateTime.of(2099, 1, 31, 23, 59, 45);
    private static final String RECOVERY_TARGET = "https://app.example.test/billing/recovery/pr_0123456789abcdef0123456789abcdef";

    @ParameterizedTest(name = "{0} minor={1} is rendered as {2}")
    @CsvSource({
            "usd, 2900, USD 29.00",
            "usd, 1, USD 0.01",
            "eur, 12345, EUR 123.45",
            "jpy, 2900, JPY 2900",
            "jpy, 1, JPY 1",
            "krw, 2490, KRW 2490",
            "kwd, 1234, KWD 1.234",
            "kwd, 1, KWD 0.001"
    })
    void prepareFreezesNeutralCopyWithInvoiceMinorAmountCurrencyAndDeadline(
            String currency, long remainingMinor, String displayedAmount) throws Exception {
        var row = manual();
        row.setCurrency(currency);
        row.setAmountRemainingMinor(remainingMinor);
        row.setAmountDueMinor(999999L);
        row.setDeadlineAt(MAIL_DEADLINE);
        var sender = prepareOnlySender("billing@example.test", "own@example.test");

        JsonNode frozen = new ObjectMapper().readTree(sender.prepare(row, RECOVERY_TARGET));

        assertEquals(5, frozen.size());
        assertEquals("billing@example.test", frozen.path("from").asText());
        assertTrue(frozen.path("to").isArray());
        assertEquals(1, frozen.path("to").size());
        assertEquals("own@example.test", frozen.path("to").get(0).asText());
        assertEquals("Action needed: complete your Verla subscription payment", frozen.path("subject").asText());
        String text=frozen.path("text").asText(),html=frozen.path("html").asText();
        assertTrue(text.startsWith("Your subscription payment couldn’t be completed\n\n"));
        assertTrue(text.contains("Amount due: " + displayedAmount));
        assertTrue(html.contains(displayedAmount));
        assertTrue(text.contains("Original payment deadline: January 31, 2099, 11:59 PM (UTC+8)"));
        assertTrue(html.contains("January 31, 2099, 11:59 PM (UTC+8)"));
        assertTrue(text.contains("Review payment\n"+RECOVERY_TARGET));
        assertTrue(html.contains("href=\""+RECOVERY_TARGET+"\""));
        assertTrue(html.contains(">Review payment</a>"));
        for(String copy:java.util.List.of(
                "Please review your payment details to restore access to your membership benefits.",
                "You can update your payment method, complete any verification requested by your bank, or pay the original invoice.",
                "While payment is pending, paid features and credits—including add-on credits—are paused. Your existing work remains available to view.",
                "Once payment is completed, your subscription will restart with a full billing period and full plan credits from the payment date.",
                "If you turn off auto-renewal, the subscription may end sooner. Check the payment page for the current deadline.",
                "The Verla team")){
            assertTrue(text.contains(copy),copy);assertTrue(html.contains(copy),copy);
        }
        assertFalse(html.contains("<script"));assertFalse(html.contains("<img"));
    }

    @Test
    void prepareKeepsOnlyTheApplicationRecoveryTargetWithoutLeakingStripePaymentLinks() throws Exception {
        var row = manual();
        String hostedInvoice = "https://invoice.stripe.com/i/acct_test/opaque_payable_invoice";
        String portalSession = "https://billing.stripe.com/p/session/opaque_portal_session";
        String checkoutSession = "https://checkout.stripe.com/c/pay/opaque_checkout_session";
        row.setFailureEvidence("{\"hosted_invoice_url\":\"" + hostedInvoice
                + "\",\"portal_url\":\"" + portalSession + "\"}");
        row.setContractSnapshot("{\"checkout_url\":\"" + checkoutSession + "\"}");

        String prepared = prepareOnlySender("billing@example.test", "own@example.test")
                .prepare(row, RECOVERY_TARGET);
        String text = new ObjectMapper().readTree(prepared).path("text").asText();
        var links = text.lines().filter(line -> line.startsWith("https://")).toList();

        assertEquals(java.util.List.of(RECOVERY_TARGET), links);
        URI target = URI.create(links.get(0));
        assertEquals("app.example.test", target.getHost());
        assertEquals("/billing/recovery/pr_0123456789abcdef0123456789abcdef", target.getPath());
        assertNull(target.getQuery());
        assertFalse(prepared.contains(hostedInvoice));
        assertFalse(prepared.contains(portalSession));
        assertFalse(prepared.contains(checkoutSession));
        assertFalse(prepared.contains("stripe.com"));
    }

    @Test
    void htmlEscapesTheRecoveryTargetWhilePlainTextKeepsTheOriginalUrl() throws Exception {
        String target=RECOVERY_TARGET+"?a=1&label=\"quoted\"><img src=x onerror='bad'>";
        var body=new ObjectMapper().readTree(prepareOnlySender("billing@example.test","own@example.test").prepare(manual(),target));
        String html=body.path("html").asText();
        assertTrue(body.path("text").asText().contains(target));
        assertTrue(html.contains("?a=1&amp;label=&quot;quoted&quot;&gt;&lt;img src=x onerror=&#39;bad&#39;&gt;"));
        assertFalse(html.contains("<img"));assertFalse(html.contains("href=\""+target+"\""));
    }

    @Test
    void sendUsesTheOriginalFrozenHtmlAndTextWithoutPreparingANewTemplate() throws Exception {
        var bodies=new java.util.ArrayList<String>();
        var keys=new java.util.ArrayList<String>();
        var strategies=ExchangeStrategies.withDefaults();
        var web=WebClient.builder().exchangeFunction(request->{
            var output=new org.springframework.mock.http.client.reactive.MockClientHttpRequest(request.method(),request.url());
            request.writeTo(output,strategies).block();bodies.add(output.getBodyAsString().block());
            keys.add(request.headers().getFirst("Idempotency-Key"));
            return Mono.just(ClientResponse.create(HttpStatus.OK).header("Content-Type","application/json").body("{\"id\":\"email_1\"}").build());
        }).build();
        var props=new PaymentRecoveryProperties();props.setEmailFrom("billing@example.test");
        var clerk=mock(ClerkClient.class);when(clerk.getUserEmailOrThrowIfMissing("user")).thenReturn("own@example.test");
        var sender=new BillingPaymentRecoveryEmailSender(clerk,web,props);
        org.springframework.test.util.ReflectionTestUtils.setField(sender,"apiKey","test-only");
        var row=manual();String frozen=sender.prepare(row,RECOVERY_TARGET);
        assertFalse(new ObjectMapper().readTree(frozen).path("html").asText().isBlank());
        row.setAmountRemainingMinor(1L);props.setEmailFrom("changed@example.test");
        sender.send(frozen,"saved-key");sender.send(frozen,"saved-key");
        assertEquals(java.util.List.of(frozen,frozen),bodies);
        assertEquals(java.util.List.of("saved-key","saved-key"),keys);
        verify(clerk,times(1)).getUserEmailOrThrowIfMissing("user");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t\n"})
    void prepareRejectsMissingSenderBeforeFreezingMail(String from) {
        var sender = prepareOnlySender(from, "own@example.test");

        var error = assertThrows(IllegalStateException.class, () -> sender.prepare(manual(), RECOVERY_TARGET));

        assertEquals("Recovery mail sender or recipient unavailable", error.getMessage());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t\n"})
    void prepareRejectsMissingRecipientBeforeFreezingMail(String recipient) {
        var sender = prepareOnlySender("billing@example.test", recipient);

        var error = assertThrows(IllegalStateException.class, () -> sender.prepare(manual(), RECOVERY_TARGET));

        assertEquals("Recovery mail sender or recipient unavailable", error.getMessage());
    }

    private BillingPaymentRecoveryEmailSender prepareOnlySender(String from, String recipient) {
        var props = new PaymentRecoveryProperties();
        props.setEmailFrom(from);
        var clerk = mock(ClerkClient.class);
        when(clerk.getUserEmailOrThrowIfMissing("user")).thenReturn(recipient);
        var web = WebClient.builder().exchangeFunction(request -> {
            throw new AssertionError("prepare must never dispatch provider HTTP");
        }).build();
        return new BillingPaymentRecoveryEmailSender(clerk, web, props);
    }

    @Test void insufficientFundsNeverQualifiesIncludingManualAdviceAndD30(){
        var r=manual();r.setLatestDeclineCode("insufficient_funds");assertFalse(BillingPaymentRecoveryEmailSender.eligible(r));
        for(String state:new String[]{"OPEN_AUTO","CLOSING","EXPIRED","PAID"}){r.setStatus(state);assertFalse(BillingPaymentRecoveryEmailSender.eligible(r));}
    }
    @Test void onlyCurrentUnpaidManualWindowQualifies(){var r=manual();assertTrue(BillingPaymentRecoveryEmailSender.eligible(r));r.setAmountPaidMinor(1L);assertFalse(BillingPaymentRecoveryEmailSender.eligible(r));}
    @Test void providerMessageIdAndFrozenIdempotencyHeaderAreReturned(){
        var request=new AtomicReference<ClientRequest>();
        WebClient web=WebClient.builder().exchangeFunction(req->{request.set(req);return Mono.just(ClientResponse.create(HttpStatus.OK).header("Content-Type","application/json").body("{\"id\":\"email_1\"}").build());}).build();
        var props=new PaymentRecoveryProperties();props.setEmailFrom("billing@example.test");var clerk=mock(ClerkClient.class);when(clerk.getUserEmailOrThrowIfMissing("user")).thenReturn("own@example.test");
        var sender=new BillingPaymentRecoveryEmailSender(clerk,web,props);org.springframework.test.util.ReflectionTestUtils.setField(sender,"apiKey","test-only");
        String frozen=sender.prepare(manual(),"https://example.test/?payment_recovery_id=1");
        var result=sender.send(frozen,"recovery:in_1:manual-email");assertEquals("SUCCEEDED",result.state());assertEquals("email_1",result.messageId());
        assertEquals("recovery:in_1:manual-email",request.get().headers().getFirst("Idempotency-Key"));
    }
    @Test void connectionTimeoutRemainsUnknown(){
        var web=WebClient.builder().exchangeFunction(req->Mono.error(new RuntimeException("timeout"))).build();
        var sender=new BillingPaymentRecoveryEmailSender(mock(ClerkClient.class),web,new PaymentRecoveryProperties());org.springframework.test.util.ReflectionTestUtils.setField(sender,"apiKey","test-only");
        assertEquals("UNKNOWN",sender.send("{\"to\":\"own@example.test\"}","saved-key").state());
    }
    private SubscriptionPaymentRecoveryEntity manual(){var r=new SubscriptionPaymentRecoveryEntity();r.setId(1L);r.setClerkUserId("user");r.setStatus("OPEN_MANUAL");r.setLatestDeclineCode("do_not_honor");r.setAmountPaidMinor(0L);r.setAmountRemainingMinor(2900L);r.setCurrency("usd");r.setDeadlineAt(com.studyagent.common.datetime.DateTimeFormats.now().plusDays(1));return r;}

    /**
     * The application context holds both {@code webClient} and {@code humanizerWebClient};
     * an unqualified WebClient parameter fails the whole boot, not just this bean.
     */
    @Test
    void wiringResolvesQualifiedWebClientWhenTwoCandidatesExist() {
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.registerBean("webClient", WebClient.class, () -> WebClient.builder().build());
            context.registerBean("humanizerWebClient", WebClient.class, () -> WebClient.builder().build());
            context.registerBean(ClerkClient.class, () -> mock(ClerkClient.class));
            context.registerBean(PaymentRecoveryProperties.class, PaymentRecoveryProperties::new);
            context.register(BillingPaymentRecoveryEmailSender.class);
            context.refresh();
            assertNotNull(context.getBean(BillingPaymentRecoveryEmailSender.class));
        }
    }
}
