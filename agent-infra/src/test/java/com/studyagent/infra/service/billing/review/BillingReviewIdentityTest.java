package com.studyagent.infra.service.billing.review;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.studyagent.service.application.billing.review.BillingReviewAccessService.Environment;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import java.util.Date;
import java.time.Instant;
import static org.assertj.core.api.Assertions.assertThat;

class BillingReviewIdentityTest {
    private static final String SECRET = "only-in-test-".repeat(4);
    private static final String ISSUER = "https://fixture.cloudflareaccess.com";
    private static RSAKey key;
    private static ReviewIdentity identity;

    @BeforeAll static void fixtures() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("local").generate();
        identity = new ReviewIdentity("TEST", SECRET, "fixture", "test-app",
                new ImmutableJWKSet<>(new JWKSet(key.toPublicJWK())));
    }

    private JWTClaimsSet.Builder claims() {
        Instant now = Instant.now();
        return new JWTClaimsSet.Builder().issuer(ISSUER).subject("access-person")
                .claim("type", "app").claim("email","test@example.invalid")
                .audience("test-app").issueTime(Date.from(now.minusSeconds(5)))
                .expirationTime(Date.from(now.plusSeconds(90)));
    }

    private String sign(JWTClaimsSet.Builder claims, RSAKey signingKey) throws Exception {
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("local").build(), claims.build());
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }

    @Test void onlyBoundOriginAndVerifiedHumanIdentityAreAccepted() throws Exception {
        assertThat(identity.environment()).isEqualTo(Environment.TEST);
        assertThat(identity.issuer()).isEqualTo(ISSUER);
        String jwt = sign(claims(), key);
        assertThat(identity.verify(SECRET, jwt)).isEqualTo("access-person");
        assertThat(identity.verify("other", jwt)).isNull();
        assertThat(identity.verify(null, jwt)).isNull();
        assertThat(identity.verify(SECRET, "invalid")).isNull();
        assertThat(identity.verify(SECRET, null)).isNull();
    }

    @Test void rejectsWrongSignatureIssuerAudienceTypeAndLifetime() throws Exception {
        assertThat(identity.verify(SECRET, sign(claims(), new RSAKeyGenerator(2048).generate()))).isNull();
        for (var input : java.util.List.of(claims().issuer("https://other.cloudflareaccess.com"),
                claims().audience("live-app"), claims().subject(""), claims().claim("type", "org"),
                claims().claim("email", null), claims().expirationTime(null),
                claims().expirationTime(Date.from(Instant.now().minusSeconds(1))),
                claims().notBeforeTime(Date.from(Instant.now().plusSeconds(300))))) {
            assertThat(identity.verify(SECRET, sign(input, key))).isNull();
        }
    }

    @Test void absentOrInvalidConfigLeavesOnlyReviewDisabled() {
        assertThat(new ReviewIdentity("TEST", "", "fixture", "test-app", null).environment()).isNull();
        assertThat(new ReviewIdentity("TEST", SECRET, "bad/url", "test-app", null).environment()).isNull();
        assertThat(new ReviewIdentity("", SECRET, "fixture", "test-app", null).environment()).isNull();
    }
}
