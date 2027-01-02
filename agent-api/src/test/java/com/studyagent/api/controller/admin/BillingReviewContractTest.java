package com.studyagent.api.controller.admin;

import com.studyagent.common.log.annotation.ApiLog;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;

import static org.assertj.core.api.Assertions.assertThat;

class BillingReviewContractTest {
    @Test
    void accessEndpointMustExcludeGenericRequestAndResponseLogging() throws Exception {
        String controller = "com.studyagent.api.controller.admin.BillingReviewController";
        assertThat(org.springframework.util.ClassUtils.isPresent(controller, getClass().getClassLoader()))
                .as("B31 controller registered in the API module").isTrue();
        var type = Class.forName(controller);
        assertThat(type.getAnnotation(RequestMapping.class).value()).containsExactly("/v1/admin/billing-review");
        var access = java.util.Arrays.stream(type.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(GetMapping.class))
                .filter(m -> java.util.Arrays.asList(m.getAnnotation(GetMapping.class).value()).contains("/access"))
                .findFirst().orElseThrow();
        var annotation = access.getAnnotation(ApiLog.class);
        assertThat(annotation.logRequest() || annotation.logResponse() || annotation.logHeaders()).isFalse();
    }
}
