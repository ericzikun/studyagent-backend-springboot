package com.studyagent.service.application.billing.review;

import org.springframework.stereotype.Service;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

@Service
public class BillingReviewAccessService {
    public enum Environment {
        LIVE("review.verla.io"), TEST("review-test.verla.io");
        public final String host;
        Environment(String host) { this.host = host; }

        public static Environment configured(String value) {
            for (Environment env : values()) {
                if (env.name().equals(value)) return env;
            }
            return null;
        }
    }

    public enum Capability { FINANCE, TECHNICAL, ASSIGN, REVIEW, AUDIT }
    public record Access(Environment environment, Set<Capability> capabilities, List<String> enabledFeatures,String scopeVersion) {}
    public interface Identity {
        Environment environment();
        String verify(String originProof, String assertion);
        String issuer();
    }
    public interface Grants {
        Set<String> activeRoles(Environment environment, String issuer, String subject, String clerkUserId);
    }

    private final Identity identity;
    private final Grants grants;

    public BillingReviewAccessService(Identity identity, Grants grants) {
        this.identity = identity;
        this.grants = grants;
    }

    /** Re-check the exact pair for every request. Global admin and recovery owner confer no rights. */
    public record Session(CaseWorkflow.Person person, Access access) {}

    public Session authorize(String host, String originProof, String assertion, String clerkUserId, String party) {
        Environment env = identity.environment();
        if (env == null) throw new IllegalStateException("Billing review is disabled");
        if (!env.host.equals(host) || !("https://" + env.host).equals(party)
                || clerkUserId == null || clerkUserId.isBlank()) return null;
        String subject = identity.verify(originProof, assertion);
        if (subject == null || subject.isBlank()) return null;
        Set<String> roles = grants.activeRoles(env, identity.issuer(), subject, clerkUserId);
        var capabilities = EnumSet.noneOf(Capability.class);
        for (Capability role : Capability.values()) {
            if (roles.contains(role.name())) capabilities.add(role);
        }
        return capabilities.isEmpty() ? null : new Session(
                new CaseWorkflow.Person(env.name(),identity.issuer(),subject,clerkUserId),
                new Access(env, Set.copyOf(capabilities), List.of(),null));
    }
}
