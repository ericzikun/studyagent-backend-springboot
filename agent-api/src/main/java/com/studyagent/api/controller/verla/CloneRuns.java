package com.studyagent.api.controller.verla;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CancellationException;

/** Serialize state transitions per lesson without holding locks during network or model calls. */
final class CloneRuns {
    private final Map<Long, Run> current = new ConcurrentHashMap<>();
    private final Object[] locks = new Object[128];

    CloneRuns() { Arrays.setAll(locks, i -> new Object()); }
    Object lock(Long cid) { return locks[Math.floorMod(cid.hashCode(),locks.length)]; }
    Run get(Long cid) { return current.get(cid); }
    Run begin(Long cid, String id) {
        Run run = new Run(id);
        return current.putIfAbsent(cid,run) == null ? run : null;
    }
    void end(Long cid, Run run) { current.remove(cid,run); }

    static final class Run {
        final String id;
        private final List<Map<String,Object>> commands = new ArrayList<>();
        private volatile boolean cancelled;
        private Thread worker;
        Run(String id) { this.id = id; }
        synchronized void start() {
            if (cancelled) throw new CancellationException();
            worker = Thread.currentThread();
        }
        synchronized void finish() { worker = null; }
        synchronized List<Map<String,Object>> stop() {
            cancelled = true;
            if (worker != null) worker.interrupt();
            return List.copyOf(commands);
        }
        synchronized Map<String,Object> record(Map<String,Object> line) {
            if (cancelled) throw new CancellationException();
            if (id == null || !line.containsKey("commandName")) return line;
            var tagged = new LinkedHashMap<>(line);
            tagged.put("turnId",id);
            tagged.put("seq",commands.size());
            commands.add(tagged);
            return tagged;
        }
        synchronized List<Map<String,Object>> snapshot() { return List.copyOf(commands); }
    }
}
