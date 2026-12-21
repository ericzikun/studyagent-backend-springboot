package com.studyagent.service.application.verla.clone;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** The teaching plan shared by the renderer and future turns. Relation endpoints are one-based. */
public record KnowledgeDiagram(String type, String title, List<String> nodes, List<Relation> relations, String focus) {
    public record Relation(int from, int to, String label) {}

    private static final Set<String> TYPES = Set.of("process", "architecture", "mechanism", "comparison",
            "hierarchy", "cause_effect", "cycle", "anatomy", "math", "concept_map");

    boolean valid() {
        if (type == null || !TYPES.contains(type) || !shortText(title, 64) || !shortText(focus, 160)
                || nodes == null || nodes.size() < 2 || nodes.size() > 6
                || nodes.stream().anyMatch(n -> !shortText(n, 64))
                || new HashSet<>(nodes).size() != nodes.size()
                || relations == null || relations.isEmpty() || relations.size() > 8) return false;
        var used = new HashSet<Integer>();
        for (var edge : relations) {
            if (edge == null || edge.from == edge.to || !shortText(edge.label, 80)
                    || edge.from < 1 || edge.from > nodes.size() || edge.to < 1 || edge.to > nodes.size()) return false;
            used.add(edge.from);
            used.add(edge.to);
        }
        return used.size() == nodes.size();
    }

    private static boolean shortText(String text, int max) {
        return text != null && !text.isBlank() && text.length() <= max;
    }
}
