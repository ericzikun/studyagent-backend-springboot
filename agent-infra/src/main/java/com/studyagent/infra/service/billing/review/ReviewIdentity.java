package com.studyagent.infra.service.billing.review;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.BadJOSEException;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import com.studyagent.service.application.billing.review.BillingReviewAccessService.Environment;
import com.studyagent.service.application.billing.review.BillingReviewAccessService.Identity;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.ParseException;
import java.time.Instant;
import java.util.Set;

/** Dedicated Access application. No identity or key material comes from client-supplied URLs. */
@Component
class ReviewIdentity implements Identity {
    private final Environment environment;
    private final String issuer;
    private final byte[] secret;
    private final DefaultJWTProcessor<SecurityContext> verifier = new DefaultJWTProcessor<>();

    @Autowired
    ReviewIdentity(@Value("${billing.review.environment:}") String environment,
                   @Value("${billing.review.origin-secret:}") String secret,
                   @Value("${billing.review.team:}") String team,
                   @Value("${billing.review.audience:}") String audience) {
        this(environment, secret, team, audience, null);
    }

    ReviewIdentity(String env, String secret, String team, String audience, JWKSource<SecurityContext> keys) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.issuer = "https://" + team + ".cloudflareaccess.com";
        if (Environment.configured(env) == null || !secret.matches("[!-~]{32,256}")
                || !team.matches("[a-z0-9][a-z0-9-]{0,62}") || audience.isBlank()) {
            environment = null;
            return;
        }
        environment = Environment.valueOf(env);
        if (keys == null) {
            try {
                keys = JWKSourceBuilder.<SecurityContext>create(new URL(issuer + "/cdn-cgi/access/certs"),
                        new DefaultResourceRetriever(1500, 2000, 131072)).rateLimited(30000).build();
            } catch (MalformedURLException e) {
                throw new IllegalStateException("Invalid Access team", e);
            }
        }
        verifier.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, keys));
        var claims = new DefaultJWTClaimsVerifier<SecurityContext>(audience,
                new JWTClaimsSet.Builder().issuer(issuer).claim("type", "app").build(),
                Set.of("iat", "exp", "sub", "email"));
        claims.setMaxClockSkew(0);
        verifier.setJWTClaimsSetVerifier(claims);
    }

    @Override public Environment environment() { return environment; }
    @Override public String issuer() { return issuer; }

    @Override
    public String verify(String originProof, String assertion) {
        if (environment == null || originProof == null || assertion == null || assertion.isBlank()
                || !MessageDigest.isEqual(secret, originProof.getBytes(StandardCharsets.UTF_8))) return null;
        try {
            var claims = verifier.process(assertion, null);
            if (claims.getIssueTime().toInstant().isAfter(Instant.now()) || claims.getStringClaim("email").isBlank()
                    || claims.getSubject().isBlank()) return null;
            return claims.getSubject();
        } catch (ParseException | BadJOSEException invalid) {
            return null;
        } catch (JOSEException unavailable) {
            throw new IllegalStateException("Access verification unavailable");
        }
    }
}
