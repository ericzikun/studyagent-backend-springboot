package com.studyagent.api.interceptor;

import com.studyagent.service.domain.user.ClerkClient;
import org.junit.jupiter.api.Test;
import com.studyagent.api.controller.verla.VerlaSseController;
import com.studyagent.api.sse.VerlaSseGateway;
import com.studyagent.service.application.verla.VerlaConversationService;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AuthInterceptorTest {

    @Test
    void internalVerlaUploadShouldBypassBearerAuth() {
        ClerkClient clerkClient = mock(ClerkClient.class);
        AuthInterceptor interceptor = new AuthInterceptor(clerkClient);
        MockHttpServletRequest request = new MockHttpServletRequest(
                "PUT",
                "/v1/internal/verla/v2/uploads/att_1/content");
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean allowed = interceptor.preHandle(request, response, new Object());

        assertThat(allowed).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
        verifyNoInteractions(clerkClient);
    }

    @Test
    void sseQueryTokenShouldUseSharedSignatureVerification() {
        ClerkClient clerkClient = mock(ClerkClient.class);
        when(clerkClient.verifyToken("signed-sse-token")).thenReturn(userInfo("user_sse"));
        AuthInterceptor interceptor = new AuthInterceptor(clerkClient);
        MockHttpServletRequest request = new MockHttpServletRequest(
                "GET", "/v1/verla/conversations/vc_123/events");
        request.addParameter("access_token", "signed-sse-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean allowed = interceptor.preHandle(request, response, new Object());

        assertThat(allowed).isTrue();
        assertThat(request.getAttribute("clerkUserId")).isEqualTo("user_sse");
        verify(clerkClient).verifyToken("signed-sse-token");
    }

    @Test
    void authorizationHeaderShouldUseSharedSignatureVerification() {
        ClerkClient clerkClient = mock(ClerkClient.class);
        when(clerkClient.verifyToken("signed-header-token")).thenReturn(userInfo("user_header"));
        AuthInterceptor interceptor = new AuthInterceptor(clerkClient);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/auth/me");
        request.addHeader("Authorization", "Bearer signed-header-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean allowed = interceptor.preHandle(request, response, new Object());

        assertThat(allowed).isTrue();
        assertThat(request.getAttribute("clerkUserId")).isEqualTo("user_header");
        verify(clerkClient).verifyToken("signed-header-token");
    }

    @Test
    void forgedSseTokenShouldReturnUnauthorizedWithoutFallback() throws Exception {
        ClerkClient clerkClient = mock(ClerkClient.class);
        when(clerkClient.verifyToken("forged-token"))
                .thenThrow(new IllegalArgumentException("Invalid Clerk token: TOKEN_INVALID_SIGNATURE"));
        AuthInterceptor interceptor = new AuthInterceptor(clerkClient);
        MockHttpServletRequest request = new MockHttpServletRequest(
                "GET", "/v1/verla/conversations/vc_123/events");
        request.addParameter("access_token", "forged-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean allowed = interceptor.preHandle(request, response, new Object());

        assertThat(allowed).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("TOKEN_SIGNATURE_INVALID");
        verify(clerkClient).verifyToken("forged-token");
    }

    @Test
    void verificationInfrastructureFailureShouldReturnServiceUnavailable() throws Exception {
        ClerkClient clerkClient = mock(ClerkClient.class);
        when(clerkClient.verifyToken("signed-token"))
                .thenThrow(new IllegalStateException("Clerk token verification unavailable"));
        AuthInterceptor interceptor = new AuthInterceptor(clerkClient);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/auth/me");
        request.addHeader("Authorization", "Bearer signed-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean allowed = interceptor.preHandle(request, response, new Object());

        assertThat(allowed).isFalse();
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentAsString()).contains("AUTH_SERVICE_UNAVAILABLE");
        verify(clerkClient).verifyToken("signed-token");
    }

    @Test
    void queryTokenOutsideVerlaSsePathShouldNotBeAccepted() {
        ClerkClient clerkClient = mock(ClerkClient.class);
        AuthInterceptor interceptor = new AuthInterceptor(clerkClient);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/auth/me");
        request.addParameter("access_token", "query-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean allowed = interceptor.preHandle(request, response, new Object());

        assertThat(allowed).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        verify(clerkClient, never()).verifyToken("query-token");
    }

    private ClerkClient.UserInfo userInfo(String clerkUserId) {
        ClerkClient.UserInfo userInfo = new ClerkClient.UserInfo();
        userInfo.clerkUserId = clerkUserId;
        return userInfo;
    }

    @Test
    void onlySameAuthenticatedStreamCanFinishWithoutVerifyingAgain() throws Exception {
        var clerk = mock(ClerkClient.class);
        when(clerk.verifyToken("old")).thenReturn(userInfo("owner"))
                .thenThrow(new IllegalArgumentException("Invalid Clerk token: TOKEN_EXPIRED"));
        var interceptor = new AuthInterceptor(clerk);
        String uri = "/v1/verla/conversations/vc_123/events";
        var req = new MockHttpServletRequest("GET", uri);
        req.addParameter("access_token", "old");
        var resp = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(req, resp, this)).isTrue();
        interceptor.afterConcurrentHandlingStarted(req, resp, this);
        resp.getOutputStream().write(42);
        req.setDispatcherType(jakarta.servlet.DispatcherType.ASYNC);
        assertThat(interceptor.preHandle(req, resp, this)).isTrue();
        assertThat(req.getAttribute("clerkUserId")).isEqualTo("owner");
        req.setDispatcherType(jakarta.servlet.DispatcherType.ERROR);
        req.setRequestURI("/error");
        assertThat(interceptor.preHandle(req, resp, this)).isFalse();
        assertThat(resp.getContentAsByteArray()).containsExactly(42);
        assertThat(resp.getStatus()).isEqualTo(200);
        verify(clerk).verifyToken("old");
        for (var type : jakarta.servlet.DispatcherType.values()) {
            var next = new MockHttpServletRequest("GET", uri);
            next.addParameter("access_token", "old");
            next.setDispatcherType(type);
            var denied = new MockHttpServletResponse();
            assertThat(interceptor.preHandle(next, denied, this)).isFalse();
            assertThat(denied.getStatus()).isEqualTo(401);
        }
    }

    @Test
    void mvcCompletesStreamAfterExpiryButRejectsExpiredReconnect() throws Exception {
        var clerk = mock(ClerkClient.class);
        when(clerk.verifyToken("old")).thenReturn(userInfo("owner"))
                .thenThrow(new IllegalArgumentException("Invalid Clerk token: TOKEN_EXPIRED"));
        var conversations = mock(VerlaConversationService.class);
        var gateway = mock(VerlaSseGateway.class);
        var emitter = new SseEmitter();
        when(gateway.register(42L, 12L, "owner")).thenReturn(emitter);
        var mvc = MockMvcBuilders.standaloneSetup(new VerlaSseController(conversations, gateway))
                .addInterceptors(new AuthInterceptor(clerk)).build();
        String uri = "/v1/verla/conversations/42/events";
        var result = mvc.perform(get(uri).param("access_token", "old").header("Last-Event-ID", "12"))
                .andExpect(request().asyncStarted()).andReturn();
        emitter.send(SseEmitter.event().data("done"));
        emitter.complete();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk())
                .andExpect(content().string("data:done\n\n"));
        verify(clerk).verifyToken("old");
        mvc.perform(get(uri).param("access_token", "old")).andExpect(status().isUnauthorized());
        verify(conversations).getOwned("owner", 42L);
        verify(gateway).register(42L, 12L, "owner");
    }

    @Test
    void failedAuthNeverOverwritesACommittedOrStreamedResponse() throws Exception {
        for (boolean committed : new boolean[]{true, false}) {
            var response = mock(jakarta.servlet.http.HttpServletResponse.class);
            when(response.isCommitted()).thenReturn(committed);
            when(response.getWriter()).thenThrow(new IllegalStateException("Output stream selected"));
            var interceptor = new AuthInterceptor(mock(ClerkClient.class));
            assertThat(interceptor.preHandle(new MockHttpServletRequest("GET", "/error"), response, this)).isFalse();
            verify(response, never()).setStatus(org.mockito.ArgumentMatchers.anyInt());
            if (committed) verify(response, never()).getWriter();
        }
    }
}
