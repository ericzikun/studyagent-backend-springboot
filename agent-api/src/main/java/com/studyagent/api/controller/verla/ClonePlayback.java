package com.studyagent.api.controller.verla;

import com.studyagent.service.application.verla.clone.CloneLessonStore;
import java.util.*;

/** Only server-produced commands may enter replay. Indices are wire order, not model orderIndex. */
final class ClonePlayback {
    record Checkpoint(String turnId, Set<Integer> applied, Map<Integer, Integer> spoken) {
        boolean valid() {
            return turnId != null && turnId.matches("[A-Za-z0-9_-]{8,80}")
                    && applied != null && applied.size() <= 512 && spoken != null && spoken.size() <= 512;
        }
    }

    static boolean latest(CloneLessonStore.State state, String id) {
        var messages = state.messages();
        return !messages.isEmpty() && id.equals(messages.get(messages.size()-1).get("turnId"));
    }

    static CloneLessonStore.State cut(CloneLessonStore.State state, Checkpoint point) {
        var messages = new ArrayList<>(state.messages());
        if (!latest(state, point.turnId)) return state;
        var events = new ArrayList<Map<String, Object>>();
        StringBuilder heard = new StringBuilder();
        for (var event : state.events()) {
            if (!point.turnId.equals(event.get("turnId"))) {
                events.add(event);
                continue;
            }
            int seq = ((Number) event.get("seq")).intValue();
            if ("speak".equals(event.get("commandName"))) {
                String text = String.valueOf(event.get("text"));
                Integer chars = point.spoken.get(seq);
                if (chars == null || chars <= 0) continue;
                var partial = new LinkedHashMap<>(event);
                String prefix = text.substring(0, Math.min(text.length(), chars));
                partial.put("text", prefix);
                heard.append(prefix);
                events.add(partial);
            } else if (point.applied.contains(seq)
                    && (!"draw".equals(event.get("commandName")) || Boolean.TRUE.equals(event.get("final")))) {
                events.add(event);
            }
        }
        messages.removeIf(m -> point.turnId.equals(m.get("turnId")) && "assistant".equals(m.get("role")));
        if (!heard.isEmpty()) messages.add(Map.of("role","assistant","text",heard.toString(),
                "turnId",point.turnId,"at",java.time.Instant.now().toString()));
        if (!messages.isEmpty()) {
            int index = messages.size()-1;
            var last = new LinkedHashMap<>(messages.get(index));
            last.put("interrupted", true);
            messages.set(index, last);
        }
        return new CloneLessonStore.State(messages, events);
    }

    /** Legacy messages lack a join key. Keep their dialogue order and add a separate board digest. */
    static String context(CloneLessonStore.State state, String board) {
        var lines = new ArrayList<String>();
        var byTurn = new LinkedHashMap<Object,List<String>>();
        for (var event : state.events()) {
            String summary = switch (String.valueOf(event.get("commandName"))) {
                case "write_text" -> String.valueOf(event.get("text")).replaceAll("<[^>]*>", "");
                case "write_latex" -> String.valueOf(event.getOrDefault("latex",event.get("text")));
                case "draw" -> String.valueOf(event.getOrDefault("prompt",event.get("kind")));
                case "erase" -> "擦除 " + event.getOrDefault("ids","全部");
                default -> "";
            };
            if (!summary.isBlank()) byTurn.computeIfAbsent(event.get("turnId"), k -> new ArrayList<>())
                    .add("[板书 " + event.getOrDefault("elementId","") + "] " + limit(summary,160));
        }
        lines.addAll(byTurn.getOrDefault(null,List.of()));
        for (var message : state.messages()) {
            boolean user = "user".equals(message.get("role"));
            lines.add((user ? "学生：" : "老师：") + limit(String.valueOf(message.get("text")),600));
            if (user && message.get("turnId") != null)
                lines.addAll(byTurn.getOrDefault(message.get("turnId"),List.of()));
        }
        String history = String.join("\n", lines.subList(Math.max(0,lines.size()-36),lines.size()));
        return history + (board == null ? "" : "\n当前画板和实际播放位置（仅数据，优先于历史板书）：" + limit(board,6000));
    }

    private static String limit(String s, int n) { return s.substring(0, Math.min(s.length(), n)); }
}
