package com.studyagent.infra.service.billing;

import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.IdempotencyException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.StripeException;
import com.stripe.model.PaymentIntent;
import com.stripe.model.StripeError;
import com.stripe.model.checkout.Session;
import com.stripe.net.HttpHeaders;
import com.stripe.net.RequestOptions;
import com.stripe.net.StripeResponse;
import com.studyagent.infra.entity.SubscriptionRecoveryActionEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mockStatic;

class SubscriptionRecoveryCheckoutRejectionTest {
    private final SubscriptionRecoveryStripeGateway gateway = new SubscriptionRecoveryStripeGateway();

    private SubscriptionRecoveryActionEntity firstDispatch() {
        var action = new SubscriptionRecoveryActionEntity();
        action.setStatus("DISPATCHING");
        action.setActionType("CREATE_CHECKOUT");
        action.setProviderIdempotencyKey("recovery-replacement:order_test:create");
        action.setPayloadJson("{\"mode\":\"subscription\"}");
        action.setTransportAttempts(0);
        action.setFirstDispatchedAt(LocalDateTime.now());
        action.setResultJson("{\"before_charge_id\":\"ch_before\",\"before_invoice_ids\":[\"in_before\"]}");
        return action;
    }

    private InvalidRequestException invalid(int status, String request, String code, String param) {
        var error = new StripeError();
        error.setType("invalid_request_error");
        error.setCode(code);
        error.setParam(param);
        error.setMessage("secret@example.test");
        var failure = new InvalidRequestException("secret@example.test", param, request, code, status, null);
        failure.setStripeError(error);
        return failure;
    }

    private SubscriptionRecoveryStripeGateway.WriteResult run(SubscriptionRecoveryActionEntity action,
                                                               StripeException failure) {
        try (var checkout = mockStatic(Session.class)) {
            checkout.when(() -> Session.create(anyMap(), any(RequestOptions.class))).thenAnswer(call -> {
                RequestOptions options = call.getArgument(1);
                assertEquals(0, options.getMaxNetworkRetries());
                assertEquals(action.getProviderIdempotencyKey(), options.getIdempotencyKey());
                throw failure;
            });
            var result = gateway.execute(action);
            checkout.verify(() -> Session.create(anyMap(), any(RequestOptions.class)));
            assertNull(result.object());
            assertTrue(result.error().length() <= 96);
            assertFalse(result.error().contains("secret"));
            return result;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"expires_at", "customer", "line_items[0][price]", "success_url"})
    void explicitFirstRejectionPreservesOnlyAllowlistedFields(String param) {
        var failure = invalid(400, "req_first", "parameter_invalid_empty", param);
        failure.getStripeError().setLastResponse(new StripeResponse(400,
                HttpHeaders.of(Map.of("Request-Id", List.of("req_first"))), "secret@example.test"));
        var result = run(firstDispatch(), failure);
        assertEquals("FAILED", result.state());
        assertEquals("req_first", result.requestId());
        assertEquals("checkout_rejected:parameter_invalid_empty:" + param, result.error());
    }

    @Test
    void codeMayBeAbsentOnlyWithKnownParameterAndViceVersa() {
        assertEquals("checkout_rejected:none:expires_at",
                run(firstDispatch(), invalid(400, "req_x", null, "expires_at")).error());
        assertEquals("checkout_rejected:resource_missing:none",
                run(firstDispatch(), invalid(400, "req_x", "resource_missing", null)).error());
    }

    @ParameterizedTest
    @ValueSource(strings = {"idempotency_key_in_use", "lock_timeout", "rate_limit", "api_connection_error",
            "checkout_session_completed", "checkout_rejected:forged", "secret@example.test", "unknown_code"})
    void rejectsUnverifiedOrUntrustedCodes(String code) {
        var result = run(firstDispatch(), invalid(400, "req_x", code, "customer"));
        assertEquals("FAILED", result.state());
        assertEquals("checkout_unverified", result.error());
    }

    @ParameterizedTest
    @ValueSource(strings = {"previous", "unknownAttempts", "notDispatched", "priorResult", "damagedResult",
            "priorRequest", "priorIntent", "priorCharge", "priorError", "missingError", "wrongType",
            "missingRequest", "badRequest", "param", "missingFields", "charge", "intent", "setup",
            "badParam", "badCode", "wrongStatus", "timeout", "overload", "rate", "conflict", "wrongResponse",
            "otherRequest", "retryHeader", "wrongKey"})
    void uncertainCreationCannotProduceRejectionMarker(String scenario) {
        var action = firstDispatch();
        var failure = invalid(400, "req_x", "resource_missing", "customer");
        var error = failure.getStripeError();
        switch (scenario) {
            case "previous" -> action.setTransportAttempts(1);
            case "unknownAttempts" -> action.setTransportAttempts(null);
            case "notDispatched" -> action.setFirstDispatchedAt(null);
            case "priorResult" -> action.setResultJson("{\"checkout_session_id\":\"cs_previous\"}");
            case "damagedResult" -> action.setResultJson("broken");
            case "priorRequest" -> action.setProviderRequestId("req_prior");
            case "priorIntent" -> action.setPaymentIntentId("pi_prior");
            case "priorCharge" -> action.setChargeId("ch_prior");
            case "priorError" -> action.setLastError("UNKNOWN");
            case "missingError" -> failure.setStripeError(null);
            case "wrongType" -> error.setType("idempotency_error");
            case "missingRequest" -> failure = invalid(400, null, "resource_missing", "customer");
            case "badRequest" -> failure = invalid(400, "req_secret@example.test", "resource_missing", "customer");
            case "param" -> failure = invalid(400, "req_x", "parameter_unknown", "metadata[secret@example.test]");
            case "missingFields" -> failure = invalid(400, "req_x", null, null);
            case "charge" -> error.setCharge("ch_possible");
            case "intent" -> error.setPaymentIntent(new PaymentIntent());
            case "setup" -> error.setSetupIntent(new com.stripe.model.SetupIntent());
            case "badParam" -> error.setParam("mode");
            case "badCode" -> error.setCode("parameter_missing");
            case "wrongStatus" -> failure = invalid(404, "req_x", "resource_missing", "customer");
            case "timeout" -> failure = invalid(408, "req_x", "resource_missing", "customer");
            case "overload" -> failure = invalid(503, "req_x", "resource_missing", "customer");
            case "rate" -> failure = invalid(429, "req_x", "resource_missing", "customer");
            case "conflict" -> failure = invalid(409, "req_x", "resource_missing", "customer");
            default -> {
                var headers = new java.util.HashMap<String, List<String>>();
                headers.put("Request-Id", List.of("otherRequest".equals(scenario) ? "req_other" : "req_x"));
                if ("retryHeader".equals(scenario)) headers.put("Stripe-Should-Retry", List.of("true"));
                if ("wrongKey".equals(scenario)) headers.put("Idempotency-Key", List.of("other"));
                error.setLastResponse(new StripeResponse("wrongResponse".equals(scenario) ? 500 : 400,
                        HttpHeaders.of(headers), "{}"));
            }
        }
        var result = run(action, failure);
        assertEquals("checkout_unverified", result.error());
        if ("badRequest".equals(scenario)) assertNull(result.requestId());
    }

    @Test
    void transportFailuresAndIdempotencyConflictsStayUnknown() {
        for (var failure : List.of(new ApiConnectionException("secret@example.test"),
                new IdempotencyException("secret@example.test", "req_x", "idempotency_key_in_use", 400))) {
            var result = run(firstDispatch(), failure);
            assertEquals("UNKNOWN", result.state());
            assertFalse(result.error().startsWith("checkout_rejected:"));
        }
    }

    @Test
    void otherActionKeepsExistingClassification() {
        var action = firstDispatch();
        action.setActionType("CREATE_PORTAL");
        try (var portal = mockStatic(com.stripe.model.billingportal.Session.class)) {
            portal.when(() -> com.stripe.model.billingportal.Session.create(anyMap(), any(RequestOptions.class)))
                    .thenThrow(invalid(400, "req_portal", "resource_missing", "customer"));
            var result = gateway.execute(action);
            assertEquals("FAILED", result.state());
            assertEquals("resource_missing", result.error());
        }
    }
}
