package com.studyagent.start.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.*;
import static org.assertj.core.api.Assertions.assertThat;

class BillingReviewCorsTest {
    private static final String PATH = "/v1/admin/billing-review/cases/search";
    private static final String TEST = "https://review-test.verla.io";
    private static final String LIVE = "https://review.verla.io";

    private int post(String environment, String path, String origin) throws Exception {
        var env = new MockEnvironment().withProperty("billing.review.environment", environment);
        var req = new MockHttpServletRequest("POST",path);
        req.setScheme("http");
        req.setServerPort(8080);
        req.setServerName("review-test.verla.io");
        req.addHeader("Origin",origin);
        req.addHeader("X-Forwarded-Proto","https");
        var response = new MockHttpServletResponse();
        new CorsConfig().corsFilter(env).doFilter(req,response,new MockFilterChain());
        return response.getStatus();
    }

    @Test void proxyToHttpAcceptsOnlyTheConfiguredReviewOrigin() throws Exception {
        assertThat(post("TEST",PATH,TEST)).isEqualTo(200);
        assertThat(post("LIVE",PATH,LIVE)).isEqualTo(200);
        assertThat(post("TEST",PATH,LIVE)).isEqualTo(403);
        assertThat(post("",PATH,TEST)).isEqualTo(403);
        assertThat(post("TEST",PATH,"https://verla.io")).isEqualTo(403);
        assertThat(post("TEST","/v1/other",TEST)).isEqualTo(403);
        assertThat(post("TEST","/v1/other","https://verla.io")).isEqualTo(200);
    }
}
