package com.studyagent.api.controller.admin;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.api.common.Result;
import com.studyagent.common.api.ApiCode;
import com.studyagent.common.log.annotation.ApiLog;
import com.studyagent.infra.service.billing.review.BillingReviewCases;
import com.studyagent.service.application.billing.review.BillingReviewAccessService;
import com.studyagent.service.application.billing.review.BillingReviewAccessService.*;
import com.studyagent.service.application.billing.review.CaseWorkflow.*;
import com.studyagent.service.domain.user.ClerkClient;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.studyagent.infra.service.billing.review.BillingReviewPatrol;
import java.io.IOException;
import java.util.List;
import java.util.function.Function;

@RestController
@RequestMapping("/v1/admin/billing-review")
public class BillingReviewController {
    private final BillingReviewAccessService accessService;
    private final BillingReviewCases cases;
    private final BillingReviewPatrol patrol;
    private final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public BillingReviewController(BillingReviewAccessService accessService, BillingReviewCases cases, BillingReviewPatrol patrol) {
        this.accessService = accessService;
        this.cases = cases;
        this.patrol = patrol;
    }

    @ApiLog(logRequest = false, logResponse = false)
    @GetMapping("/access")
    public ResponseEntity<Result<Access>> access(HttpServletRequest request) {
        return checked(request,s-> {
            String version=cases.scopeVersion(s.person());
            return new Access(s.access().environment(),s.access().capabilities(),
                    version==null ? List.of() : List.of("CASES"),version);
        });
    }

    @ApiLog(logRequest = false, logResponse = false)
    @GetMapping("/cases/overview")
    public ResponseEntity<Result<BillingReviewPatrol.Overview>> overview(HttpServletRequest request) {
        return checked(request,s->cases.overview(s.person(),patrol));
    }

    @ApiLog(logRequest = false, logResponse = false)
    @PostMapping("/cases/search")
    public ResponseEntity<Result<Page>> search(HttpServletRequest request) {
        return checked(request,s->cases.search(s.person(),body(request,Search.class)));
    }

    @ApiLog(logRequest = false, logResponse = false)
    @PostMapping("/cases")
    public ResponseEntity<Result<Detail>> create(HttpServletRequest request) {
        return checked(request,s->cases.create(s.person(),body(request,Create.class)));
    }

    @ApiLog(logRequest = false, logResponse = false)
    @GetMapping("/cases/{ref}")
    public ResponseEntity<Result<Detail>> detail(HttpServletRequest request,@PathVariable("ref") String ref) {
        return checked(request,s->cases.read(s.person(),ref));
    }

    @ApiLog(logRequest = false, logResponse = false)
    @PostMapping("/cases/{ref}/actions")
    public ResponseEntity<Result<Detail>> act(HttpServletRequest request,@PathVariable("ref") String ref) {
        return checked(request,s->cases.act(s.person(),ref,body(request,Action.class)));
    }

    // Bound and parse only after authentication. Never echo validation failures containing case data.
    private <T> T body(HttpServletRequest request, Class<T> type) {
        try {
            if (!"application/json".equalsIgnoreCase(request.getContentType())) throw new Invalid();
            byte[] input = request.getInputStream().readNBytes(8193);
            if (input.length > 8192) throw new Invalid();
            T result = json.readValue(input,type);
            if (result == null) throw new Invalid();
            return result;
        } catch (IOException invalid) { throw new Invalid(); }
    }

    private <T> ResponseEntity<Result<T>> checked(HttpServletRequest request, Function<Session,T> operation) {
        try {
            if (!(request.getAttribute("userInfo") instanceof ClerkClient.UserInfo user)) throw new Denied();
            String host=single(request,"Host");
            if ("POST".equals(request.getMethod()) && !("https://"+host).equals(single(request,"Origin")))
                throw new Denied();
            var session = accessService.authorize(host, single(request, "X-Verla-Review-Origin"),
                    single(request, "Cf-Access-Jwt-Assertion"), user.clerkUserId, user.authorizedParty);
            if (session == null) throw new Denied();
            return response(200,Result.success(operation.apply(session)));
        } catch (Denied denied) {
            return response(403,Result.error(ApiCode.NO_PERMISSION));
        } catch (MissingOrder missing) {
            return response(422,Result.error(422,"Add a verifiable local order reference"));
        } catch (Invalid invalid) {
            return response(400,Result.error(400,"Invalid review request"));
        } catch (Conflict conflict) {
            return response(409,Result.error(409,"Refresh review data"));
        } catch (RuntimeException unavailable) {
            return response(503,Result.error(503,"Billing review unavailable"));
        }
    }

    private static <T> ResponseEntity<Result<T>> response(int status, Result<T> body) {
        return ResponseEntity.status(status).header("Cache-Control","no-store").body(body);
    }

    private static String single(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        if (values == null || !values.hasMoreElements()) return null;
        String value = values.nextElement();
        return values.hasMoreElements() ? null : value;
    }
}
