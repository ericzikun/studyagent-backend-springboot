package com.studyagent.service.application.billing.review;

import java.util.List;
import java.util.Set;

public final class CaseWorkflow {
    private CaseWorkflow() {}

    public record Person(String environment, String issuer, String subject, String user) {}
    public record Create(String requestId, String queue, String category, String risk, String impact,
                         String kind, String reference, String source, String note, Long dueAt, Long externalAt) {}
    public record Action(String requestId, String action, long caseVersion, long evidenceVersion,
                         String note, String target, String waitingFor, Long followAt,
                         String kind, String reference, String source, boolean confirmed) {}
    public record Search(String query, String stage, String risk, String queue, String owner, int page) {}
    public record Row(String caseRef, String queue, String category, String risk, String impact, String kind,
                      String reference, String stage, String owner, String helper, String reviewer,
                      String waitingFor, long dueAt, Long externalAt, Long followAt,
                      long caseVersion, long evidenceVersion, long createdAt, long updatedAt) {}
    public record Event(long at, String actor, String action, String fromStage, String toStage,
                        String target, String note, Long followAt, String waitingFor, long evidenceVersion) {}
    public record Evidence(String kind, String reference, String source, String note, String actor, long at) {}
    public record Detail(Row item, List<Event> events, List<Evidence> evidence,
                         List<String> operators, Set<String> actions, boolean changed) {}
    public record Page(List<Row> items, boolean more, String actor, Set<String> createQueues) {}

    public static class MissingOrder extends Invalid {}
    public static class Invalid extends RuntimeException {}
    public static class Conflict extends RuntimeException {}
    public static class Denied extends RuntimeException {}
    public static final Set<String> QUEUES = Set.of("FINANCE","TECHNICAL");
    public static final Set<String> KINDS = Set.of("ORDER","ORDER_NO","USER","RECOVERY","CUSTOMER",
            "SUBSCRIPTION","INVOICE","CHECKOUT","PAYMENT","CHARGE","REFUND","DISPUTE","EVENT","TICKET");
    public static final Set<String> SOURCES = Set.of("SUPPORT","RECEIPT","CONTRACT","ENTITLEMENT","OTHER");
    public static final Set<String> REASONS = Set.of("CUSTOMER","SUPPORT","STRIPE","APPROVAL");

    /** Queue membership permits reads only. Review and assignment never imply handling rights. */
    public static Set<String> allowed(Row row, String actor, Set<String> roles) {
        boolean handler = roles.contains(row.queue());
        boolean owner = handler && actor.equals(row.owner());
        boolean helper = handler && actor.equals(row.helper());
        boolean manager = roles.contains("ASSIGN");
        var actions = new java.util.LinkedHashSet<String>();
        if (row.stage().equals("CLOSED")) {
            if (manager || owner) actions.add("REOPEN");
            return actions;
        }
        if (manager && !row.stage().equals("REVIEW")) actions.add("ASSIGN");
        if (row.stage().equals("OPEN") && handler) actions.add("CLAIM");
        if (owner || helper) {
            actions.add("NOTE");
            actions.add("EVIDENCE");
        }
        if (row.stage().equals("ACTIVE") && owner) {
            actions.addAll(List.of("TRANSFER","COLLABORATE","FOLLOW","WAIT"));
            actions.add(row.waitingFor()==null ? "SUBMIT" : "RESUME");
        }
        if (row.stage().equals("REVIEW") && roles.contains("REVIEW")
                && !actor.equals(row.owner()) && !actor.equals(row.helper())) {
            actions.add("RETURN");
            actions.add("APPROVE");
        }
        return actions;
    }

    public static void require(boolean condition) { if (!condition) throw new Invalid(); }
    public static boolean present(String s) { return s != null && !s.isBlank(); }

    public static void validateNote(String note) {
        require(present(note) && note.length() <= 600 && !note.contains("@")
                && !note.matches("(?is).*(https?://|bearer\\s|sk_(test|live)_|[0-9]{13,}).*"));
    }

    public static void validateEvidence(String kind,String reference,String source) {
        require(present(kind) && KINDS.contains(kind) && present(source) && SOURCES.contains(source));
        require(present(reference) && reference.matches("[A-Za-z0-9_.:-]{1,128}"));
        if (kind.equals("ORDER") || kind.equals("RECOVERY")) require(reference.matches("[1-9][0-9]{0,17}"));
    }

    public static void deadline(Long at) {
        require(at != null && at > 0 && at <= 253402300799L);
    }

    public static void checkId(String id) {
        require(present(id) && id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"));
    }

    public static String mask(String value) {
        return value.length() <= 5 ? "••••" : "••••" + value.substring(value.length()-4);
    }
}
