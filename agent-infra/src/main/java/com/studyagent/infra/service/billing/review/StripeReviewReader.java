package com.studyagent.infra.service.billing.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;

/** One page per call. The caller owns retry timing and the cross-instance budget. */
@FunctionalInterface
interface StripeReviewReader {
    JsonNode get(String path,Map<String,String> params) throws Exception;
    final class Limited extends RuntimeException {
        final long seconds;
        Limited(long seconds) {this.seconds=Math.max(60,seconds);}
    }
    static StripeReviewReader restricted(String env,String key) {
        if(!key.startsWith("LIVE".equals(env)?"rk_live_":"rk_test_") || key.length()<24) return null;
        var http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var json=new ObjectMapper();
        return (path,params)->{
            if(!path.matches("/(account|invoice_payments|checkout/sessions/cs_[A-Za-z0-9_]+|(charges|refunds|disputes)(/[a-z]+_[A-Za-z0-9_]+)?)"))
                throw new IllegalArgumentException();
            var query=params.entrySet().stream().map(e->encode(e.getKey())+"="+encode(e.getValue()))
                    .collect(Collectors.joining("&"));
            var request=HttpRequest.newBuilder(URI.create("https://api.stripe.com/v1"+path+(query.isEmpty()?"":"?"+query)))
                    .GET().timeout(Duration.ofSeconds(8)).header("Authorization","Bearer "+key)
                    .header("Stripe-Version","2025-12-15.clover").build();
            var response=http.send(request,HttpResponse.BodyHandlers.ofByteArray());
            if(response.statusCode()==429) throw new Limited(response.headers().firstValueAsLong("Retry-After").orElse(120));
            if(response.statusCode()!=200 || response.body().length>4194304) throw new IllegalStateException();
            return json.readTree(response.body());
        };
    }
    private static String encode(String s) {return URLEncoder.encode(s,StandardCharsets.UTF_8);}
}
