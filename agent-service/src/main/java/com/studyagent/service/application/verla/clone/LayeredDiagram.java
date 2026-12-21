package com.studyagent.service.application.verla.clone;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Compile short dependency paths to layers. Repeated labels refer to one node.
 * No guessed edges: unsupported cycles or overly dense inputs go to the illustrator. */
final class LayeredDiagram {
    private LayeredDiagram() {}
    private record Edge(String from, String to) {}
    private record Node(int x, int y, int width, int height, List<String> lines) {}
    private static final int WIDTH = 440;

    static String render(String paths) {
        if (paths.length() > 640) return "";
        Map<String,Integer> levels = new LinkedHashMap<>();
        Set<Edge> edges = new LinkedHashSet<>();
        for (String path : paths.split("[;；]", -1)) {
            String[] chain = path.split("→|->", -1);
            if (chain.length < 2) return "";
            String last = null;
            for (String word : chain) {
                String id = word.strip();
                if (id.isEmpty() || id.codePointCount(0, id.length()) > 16
                        || id.codePoints().anyMatch(Character::isISOControl)) return "";
                levels.putIfAbsent(id, 0);
                if (last != null) edges.add(new Edge(last, id));
                last = id;
            }
        }
        if (levels.size() > 12 || edges.size() > 14) return "";
        for (int pass = 0; pass < levels.size(); pass++) {
            boolean changed = false;
            for (Edge e : edges) {
                int next = levels.get(e.from) + 1;
                if (next > levels.get(e.to)) {
                    levels.put(e.to, next);
                    changed = true;
                }
            }
            if (!changed) break;
            if (pass == levels.size() - 1) return "";
        }
        int depth = levels.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        if (depth > 5) return "";
        // A link skipping a layer needs a separate lane. Reserve one per such edge.
        long skips = edges.stream().filter(e -> levels.get(e.to) > levels.get(e.from) + 1).count();
        if (skips > 2) return "";
        int margin = 16 + (int) skips * 15;
        Map<String,Node> nodes = new LinkedHashMap<>();
        int top = 18;
        for (int level = 0; level <= depth; level++) {
            List<String> row = new ArrayList<>();
            for (var entry : levels.entrySet()) if (entry.getValue() == level) row.add(entry.getKey());
            int count = row.size();
            if (count == 0 || count > 3) return "";
            int width = Math.min(276, (WIDTH - 2 * margin - (count - 1) * 18) / count);
            int left = (WIDTH - width * count - (count - 1) * 18) / 2;
            List<List<String>> lines = row.stream().map(s -> CloneDiagramRenderer.wrap(s, (width - 22) / 17)).toList();
            int rows = lines.stream().mapToInt(List::size).max().orElse(1);
            if (rows > 3) return "";
            int height = Math.max(52, 22 * rows + 20);
            for (int i = 0; i < count; i++)
                nodes.put(row.get(i), new Node(left + i * (width + 18), top, width, height, lines.get(i)));
            top += height + 54;
        }
        int height = top - 36;
        StringBuilder svg = new StringBuilder("""
            <svg xmlns="http://www.w3.org/2000/svg" data-name="lesson-flow" data-layout="layers"
             viewBox="0 0 440 %d" width="440" height="%d" font-family="system-ui,sans-serif" font-size="17" text-anchor="middle">
            <defs><marker id="tip" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="5" markerHeight="5" orient="auto">
            <path d="M1 1L9 5L1 9" fill="none" stroke="#416960" stroke-width="1.8"/></marker></defs>
            <g stroke="#416960" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" fill="none">
            """.formatted(height, height));
        int lane = 0;
        for (Edge edge : edges) {
            Node a = nodes.get(edge.from), b = nodes.get(edge.to);
            List<Edge> out = edges.stream().filter(e -> e.from.equals(edge.from))
                    .sorted(java.util.Comparator.comparingInt(e -> nodes.get(e.to).x)).toList();
            List<Edge> in = edges.stream().filter(e -> e.to.equals(edge.to))
                    .sorted(java.util.Comparator.comparingInt(e -> nodes.get(e.from).x)).toList();
            int x = a.x + a.width * (1 + out.indexOf(edge)) / (1 + out.size());
            int y = a.y + a.height + 4;
            int u = b.x + b.width * (1 + in.indexOf(edge)) / (1 + in.size());
            int v = b.y - 6;
            svg.append("<path marker-end=\"url(#tip)\" d=\"M").append(x).append(' ').append(y);
            if (levels.get(edge.to) > levels.get(edge.from) + 1) {
                int rail = WIDTH - 13 - lane++ * 15;
                svg.append(" V").append(y + 14).append(" H").append(rail).append(" V").append(v - 14)
                        .append(" H").append(u).append(" V").append(v);
            } else {
                svg.append(" C%d %d %d %d %d %d".formatted(x,y+24,u,v-24,u,v));
            }
            svg.append("\"/>");
        }
        svg.append("</g>");
        for (var entry : nodes.entrySet()) {
            Node n = entry.getValue();
            int level = levels.get(entry.getKey());
            String bg = level == 0 ? "#DCEFE7" : level == depth ? "#F7EACE" : "#F1F3EE";
            svg.append("<g><rect x=\"%d\" y=\"%d\" width=\"%d\" height=\"%d\" rx=\"11\" fill=\"%s\" stroke=\"#B5C9BF\"/>"
                    .formatted(n.x,n.y,n.width,n.height,bg));
            int y = n.y + n.height / 2 + 6 - 11 * (n.lines.size()-1);
            for (String line : n.lines) {
                svg.append("<text x=\"%d\" y=\"%d\" fill=\"#182F36\">%s</text>"
                        .formatted(n.x + n.width/2,y,CloneDiagramRenderer.esc(line)));
                y += 22;
            }
            svg.append("</g>");
        }
        return svg.append("</svg>").toString();
    }
}
