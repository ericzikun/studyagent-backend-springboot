package com.studyagent.api.controller.admin;

import com.studyagent.api.interceptor.AuthInterceptor;
import com.studyagent.service.application.billing.review.BillingReviewAccessService;
import com.studyagent.service.application.billing.review.BillingReviewAccessService.*;
import com.studyagent.service.domain.user.ClerkClient;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.util.ReflectionTestUtils;
import com.studyagent.infra.client.clerk.ClerkClientImpl;
import com.studyagent.service.domain.user.UserRepository;
import org.springframework.web.reactive.function.client.WebClient;
import java.security.KeyPairGenerator;
import java.util.Base64;
import com.studyagent.infra.service.billing.review.BillingReviewPatrol;
import java.util.Date;
import io.jsonwebtoken.Jwts;
import java.util.Set;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class BillingReviewControllerTest {
    private final com.studyagent.infra.service.billing.review.BillingReviewCases cases =
            mock(com.studyagent.infra.service.billing.review.BillingReviewCases.class);
    private final BillingReviewPatrol patrol=mock(BillingReviewPatrol.class);
    private final Grants grants = mock(Grants.class);
    private final Identity identity = mock(Identity.class);
    private final ClerkClient.UserInfo user = new ClerkClient.UserInfo();
    private MockMvc http;
    private static final String PATH = "/v1/admin/billing-review/access";

    @Test void overviewRequiresAReviewSession() throws Exception {
        http.perform(get("/v1/admin/billing-review/cases/overview")
                .header("Host","review-test.verla.io").header("Authorization","Bearer local-credential")
                .header("X-Verla-Review-Origin","proof").header("Cf-Access-Jwt-Assertion","assertion"))
                .andExpect(status().isForbidden()).andExpect(header().string("Cache-Control","no-store"));
    }

    @Test void caseRequestsRequireSameOriginAndActiveRole() throws Exception {
        http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post("/v1/admin/billing-review/cases/search")
                .header("Host","review-test.verla.io").header("Authorization","Bearer local-credential")
                .header("X-Verla-Review-Origin","proof").header("Cf-Access-Jwt-Assertion","assertion")
                .header("Origin","https://verla.io").contentType("application/json").content("{\"page\":1}"))
                .andExpect(status().isForbidden());
    }

    @Test void overviewDoesNotTreatTheRouteAsACaseReference() throws Exception {
        when(grants.activeRoles(Environment.TEST,"issuer","person","operator")).thenReturn(Set.of("FINANCE"));
        http.perform(get("/v1/admin/billing-review/cases/overview")
                .header("Host","review-test.verla.io").header("Authorization","Bearer local-credential")
                .header("X-Verla-Review-Origin","proof").header("Cf-Access-Jwt-Assertion","assertion"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"));
        verify(cases,never()).read(any(),any());
        verify(cases).overview(any(),same(patrol));
    }

    @BeforeEach void setup() {
        user.clerkUserId = "operator";
        user.authorizedParty = "https://review-test.verla.io";
        var clerk = mock(ClerkClient.class);
        when(clerk.verifyBillingReviewToken("local-credential")).thenReturn(user);
        when(identity.environment()).thenReturn(Environment.TEST);
        when(identity.issuer()).thenReturn("issuer");
        when(identity.verify("proof","assertion")).thenReturn("person");
        http = MockMvcBuilders.standaloneSetup(new BillingReviewController(new BillingReviewAccessService(identity,grants),cases,patrol))
                .addInterceptors(new AuthInterceptor(clerk)).build();
    }

    private MockHttpServletRequestBuilder request(String host) {
        return get(PATH).header("Host",host).header("X-Verla-Review-Origin","proof")
                .header("Cf-Access-Jwt-Assertion","assertion").header("Authorization","Bearer local-credential");
    }

    @Test void reviewSessionWorksWithAPublicOnlyClerkAllowlistWithoutBroadeningIt() throws Exception {
        var pair = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        var clerk = new ClerkClientImpl(WebClient.builder().build(), mock(UserRepository.class));
        String pem = "-----BEGIN PUBLIC KEY-----\n" +
                Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(pair.getPublic().getEncoded()) +
                "\n-----END PUBLIC KEY-----";
        ReflectionTestUtils.setField(clerk, "clerkJwtKey", pem);
        ReflectionTestUtils.setField(clerk, "clerkAuthorizedParties", "https://verla.io");
        ReflectionTestUtils.setField(clerk, "reviewEnvironment", "TEST");
        String signed = Jwts.builder().subject("operator").issuer("https://fixture.invalid")
                .issuedAt(new Date(System.currentTimeMillis()-1000))
                .expiration(new Date(System.currentTimeMillis()+90000))
                .claim("azp","https://review-test.verla.io").signWith(pair.getPrivate()).compact();
        var mvc = MockMvcBuilders.standaloneSetup(new BillingReviewController(new BillingReviewAccessService(identity,grants),cases,patrol))
                .addInterceptors(new AuthInterceptor(clerk)).build();
        when(grants.activeRoles(Environment.TEST,"issuer","person","operator")).thenReturn(Set.of("AUDIT"));
        mvc.perform(get(PATH).header("Host","review-test.verla.io").header("X-Verla-Review-Origin","proof")
                .header("Cf-Access-Jwt-Assertion","assertion").header("Authorization","Bearer " + signed))
                .andExpect(status().isOk());
        Assertions.assertThrows(IllegalArgumentException.class, () -> clerk.verifyToken(signed));
    }

    @Test void returnsOnlyRoleCapabilitiesAndNoUnconnectedFeatures() throws Exception {
        when(grants.activeRoles(Environment.TEST,"issuer","person","operator"))
                .thenReturn(Set.of("FINANCE","OTHER")).thenReturn(Set.of());
        http.perform(request("review-test.verla.io")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.meta.statusCode").value(0))
                .andExpect(jsonPath("$.data.environment").value("TEST"))
                .andExpect(jsonPath("$.data.capabilities.length()").value(1))
                .andExpect(jsonPath("$.data.capabilities[0]").value("FINANCE"))
                .andExpect(jsonPath("$.data.enabledFeatures").isEmpty())
                .andExpect(jsonPath("$.data.clerkUserId").doesNotExist());
        http.perform(request("review-test.verla.io")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.meta.statusCode").value(1004));
    }

    @Test void otherHostsMismatchedIdentityAndUnverifiedRequestsNeverReachGrants() throws Exception {
        http.perform(get(PATH)).andExpect(status().isUnauthorized())
                .andExpect(header().string("Cache-Control", "no-store"));
        http.perform(request("verla.io")).andExpect(status().isForbidden());
        http.perform(request("review.verla.io")).andExpect(status().isForbidden());
        http.perform(request("review-test.verla.io").header("X-Verla-Review-Origin","second")).andExpect(status().isForbidden());
        user.authorizedParty = "https://verla.io";
        http.perform(request("review-test.verla.io")).andExpect(status().isForbidden());
        user.authorizedParty = null;
        http.perform(request("review-test.verla.io")).andExpect(status().isForbidden());
        verifyNoInteractions(grants);
    }

    @Test void accessProviderUnavailableOrMissingTableFailsClosed() throws Exception {
        when(grants.activeRoles(Environment.TEST,"issuer","person","operator")).thenThrow(new IllegalStateException());
        http.perform(request("review-test.verla.io")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.data").doesNotExist());
        when(identity.environment()).thenReturn(null);
        http.perform(request("review-test.verla.io")).andExpect(status().isServiceUnavailable());
    }
}
