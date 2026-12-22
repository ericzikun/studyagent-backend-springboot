package com.studyagent.service.application.verla.clone;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

@Service
@Slf4j
public class KnowledgeImageTool implements DisposableBean {
    public record Proposal(String topic, List<String> points, boolean complex, boolean visual,
                           boolean confusion, boolean summary, boolean svgEnough) {
        int score() {
            return (complex ? 30 : 0) + (points.size() >= 4 ? 20 : 0) + (visual ? 20 : 0)
                    + (confusion ? 20 : 0) + (summary ? 25 : 0) - (svgEnough ? 40 : 0);
        }
    }
    public record Image(String id, String topic, String status, String url, long createdAt, boolean automatic,
                        KnowledgeDiagram diagram) {
        public Image(String id, String topic, String status, String url, long createdAt, boolean automatic) {
            this(id, topic, status, url, createdAt, automatic, null);
        }
    }
    record Entry(Image image, List<String> points, String source) {
        boolean pending() { return "pending".equals(image.status()); }
        boolean failed() { return "failed".equals(image.status()); }
        Entry preview(KnowledgeDiagram diagram) {
            return new Entry(new Image(image.id(), image.topic(), "pending", null,
                    image.createdAt(), image.automatic(), diagram), points, source);
        }
        Entry finish(String url, KnowledgeDiagram diagram) {
            return new Entry(new Image(image.id(), image.topic(), url == null ? "failed" : "ready",
                    url, image.createdAt(), image.automatic(), url == null ? null : diagram), points, source);
        }
    }
    public record State(boolean automatic, List<Entry> items, Proposal suggestion) {
        static State empty() { return new State(true, List.of(), null); }
        int count(boolean automatic) {
            return (int) items.stream().filter(i -> !i.failed() && i.image.automatic() == automatic).count();
        }
        State expire(long now) {
            if (items.stream().noneMatch(i -> i.pending() && now - i.image.createdAt() >= 240_000)) return this;
            return new State(automatic, items.stream().map(i -> i.pending() && now - i.image.createdAt() >= 240_000
                    ? i.finish(null, null) : i).toList(), suggestion);
        }
    }
    public record View(boolean available, boolean automatic, List<Image> items, String suggestion, int remaining) {}

    private final VideoTutorCloneAgentService agent;
    private final KnowledgeImageProvider provider;
    private final KnowledgeImageStore store;
    private final Set<String> users;
    private final int limit;
    private final ExecutorService workers = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8), r -> {
                Thread t = new Thread(r, "knowledge-image");
                t.setDaemon(true);
                return t;
            });

    public KnowledgeImageTool(KnowledgeImageProvider provider, KnowledgeImageStore store, VideoTutorCloneAgentService agent,
            @Value("${verla.video-tutor.knowledge.users:default}") String users,
            @Value("${verla.video-tutor.knowledge.auto-limit:2}") int limit) {
        this.agent = agent;
        this.provider = provider;
        this.store = store;
        if ("default".equals(users)) users = provider.defaultUsers();
        this.users = new HashSet<>(Arrays.asList(users.strip().split("\\s*,\\s*")));
        this.limit = Math.max(0, Math.min(3, limit));
    }

    private boolean enabled(String user) {
        return user != null && !user.isBlank() && provider.available() && (users.contains("*") || users.contains(user));
    }

    public record Listener(boolean first, List<KnowledgeDiagram> diagrams, Consumer<Proposal> submitter) {
        public Listener(boolean first, Consumer<Proposal> submitter) { this(first, List.of(), submitter); }
        public boolean canGenerate() { return submitter != null; }
        public void accept(Proposal proposal) { if (canGenerate()) submitter.accept(proposal); }
    }

    public Listener listener(Long cid, String user, String language) {
        try {
            if (user == null || user.isBlank()) return null;
            State state = store.read(cid).expire(System.currentTimeMillis());
            var diagrams = state.items.stream().map(Entry::image).filter(i -> "ready".equals(i.status))
                    .map(Image::diagram).filter(Objects::nonNull).limit(6).toList();
            if (!enabled(user) || limit == 0 || !state.automatic() || state.items.stream().anyMatch(Entry::pending))
                return diagrams.isEmpty() ? null : new Listener(false, diagrams, null);
            boolean first = state.items.stream().allMatch(Entry::failed);
            return new Listener(first, diagrams, proposal -> {
                if (proposal == null || proposal.points() == null) return;
                var points = proposal.points().stream().filter(Objects::nonNull).map(String::strip)
                        .filter(s -> !s.isBlank() && s.length() <= 180).distinct().limit(8).toList();
                String topic = trim(proposal.topic(), 80);
                if (topic.isEmpty() || points.size() < 3) return;
                var clean = new Proposal(topic, points, proposal.complex(), proposal.visual(),
                        proposal.confusion(), proposal.summary(), proposal.svgEnough());
                submit(cid, Trigger.MODEL, clean, language, null, null);
            });
        } catch (RuntimeException e) {
            log.warn("knowledge image unavailable cid={}", cid);
            return null;
        }
    }

    public View read(Long cid, String user) {
        State state = store.read(cid);
        if (state.expire(System.currentTimeMillis()) != state)
            state = store.change(cid, s -> s.expire(System.currentTimeMillis()));
        return view(state, user);
    }

    private View view(State state, String user) {
        return new View(enabled(user), state.automatic(), state.items.stream().map(Entry::image)
                .map(i -> i.url == null ? i : new Image(i.id, i.topic, i.status,
                        provider.sign(i.url), i.createdAt, i.automatic, i.diagram)).toList(),
                state.suggestion == null ? null : state.suggestion.topic(), 3 - state.count(false));
    }

    public record Original(byte[] bytes, String mime) {}

    /** Only resolve stored object keys for completed images of this lesson. */
    public Optional<Original> original(Long cid, String id) {
        for (Entry entry : store.read(cid).items()) {
            Image item = entry.image();
            if (!item.id().equals(id) || !"ready".equals(item.status()) || item.url() == null) continue;
            String prefix = "studyagent/video_tutor/knowledge/" + id + ".";
            if (!item.url().startsWith(prefix)) continue;
            String mime = switch (item.url().substring(prefix.length())) {
                case "png" -> "image/png";
                case "jpg", "jpeg" -> "image/jpeg";
                case "webp" -> "image/webp";
                default -> null;
            };
            if (mime == null) continue;
            byte[] bytes = provider.original(item.url());
            if (bytes != null && bytes.length > 0) return Optional.of(new Original(bytes, mime));
        }
        return Optional.empty();
    }

    public View toggle(Long cid, String user, boolean on) {
        if (!enabled(user)) return read(cid, user);
        return view(store.change(cid, s -> new State(on, s.items, on ? s.suggestion : null)), user);
    }

    public View manual(Long cid, String user, String language, String title, List<Map<String, Object>> messages) {
        if (!enabled(user)) return read(cid, user);
        var notes = new StringBuilder();
        for (int i = messages.size() - 1; i >= 0 && notes.length() < 3200; i--) {
            var m = messages.get(i);
            if ("assistant".equals(m.get("role")) && m.get("text") instanceof String text)
                notes.insert(0, trim(text, 3200 - notes.length()) + "\n");
        }
        if (notes.toString().isBlank()) return read(cid, user);
        return view(submit(cid, Trigger.MANUAL, null, language, trim(title, 80), notes.toString()), user);
    }

    private static String trim(String s, int max) {
        return s == null ? "" : s.substring(0, Math.min(s.length(), max)).strip();
    }

    private static String normalized(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\s]+", "");
    }

    private enum Trigger { MODEL, MANUAL, FIRST_MISSING }

    /** Called only after a completed lesson turn with an enabled first-image listener. */
    public void ensureFirst(Long cid, String language, String title, List<Map<String, Object>> messages) {
        if (limit == 0) return;
        var turns = new ArrayDeque<String>();
        for (int i = messages.size() - 1; i >= 0 && turns.size() < 2; i--) {
            var message = messages.get(i);
            if ("assistant".equals(message.get("role")) && !Boolean.TRUE.equals(message.get("interrupted"))
                    && !Boolean.TRUE.equals(message.get("incomplete"))
                    && message.get("text") instanceof String text && !text.isBlank()) {
                turns.addFirst(trim(text, 1600));
            }
        }
        if (turns.size() < 2) return;
        try {
            submit(cid, Trigger.FIRST_MISSING, null, language, trim(title, 80), String.join("\n", turns));
        } catch (RuntimeException e) {
            log.warn("knowledge fallback unavailable cid={} type={}", cid, e.getClass().getSimpleName());
        }
    }

    private State submit(Long cid, Trigger trigger, Proposal proposal, String language, String title, String notes) {
        boolean auto = trigger != Trigger.MANUAL;
        String id = UUID.randomUUID().toString();
        String digest = auto ? null : UUID.nameUUIDFromBytes(notes.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        State reserved = store.change(cid, old -> {
            long now = System.currentTimeMillis();
            State s = old.expire(now);
            if (s.items.stream().anyMatch(Entry::pending) || (auto && !s.automatic)) return s;
            var previous = s.items.stream().filter(i -> !i.failed()).toList();
            if (trigger == Trigger.FIRST_MISSING) {
                // A model proposal or manual request may have reserved the first image during this turn.
                if (!previous.isEmpty()) return s;
            } else if (trigger == Trigger.MODEL) {
                if (previous.stream().anyMatch(i -> normalized(i.image.topic()).equals(normalized(proposal.topic()))))
                    return s;
                var seen = new HashSet<String>();
                previous.forEach(i -> i.points.forEach(p -> seen.add(normalized(p))));
                long fresh = proposal.points.stream().map(KnowledgeImageTool::normalized).distinct()
                        .filter(p -> !seen.contains(p)).count();
                if (fresh < 3) return s;
                // Recheck under the store lock in case another turn or a manual image won the slot.
                boolean firstModule = previous.isEmpty() && proposal.complex && proposal.visual;
                if (!firstModule) {
                    boolean recent = previous.stream().anyMatch(i -> now - i.image.createdAt() < 120_000);
                    int score = proposal.score() - (recent ? 30 : 0);
                    if (score < 40) return new State(true, s.items, null);
                    if (recent || score < 60 || s.count(true) >= limit)
                        return new State(true, s.items, proposal);
                }
            } else if (s.count(false) >= 3 || previous.stream().anyMatch(i -> digest.equals(i.source))) return s;
            var plan = auto ? proposal : s.suggestion;
            var image = new Image(id, plan == null ? title : plan.topic, "pending", null, now, auto);
            var entries = new ArrayList<Entry>();
            entries.add(new Entry(image, plan == null ? List.of() : plan.points, digest));
            entries.addAll(previous);
            return new State(s.automatic, entries, null);
        });
        reserved.items.stream().filter(i -> id.equals(i.image.id())).findFirst().ifPresent(job -> {
            if (trigger == Trigger.FIRST_MISSING) log.info("knowledge first image fallback cid={}", cid);
            try {
                workers.execute(() -> {
                    String key = null;
                    KnowledgeDiagram diagram = null;
                    try {
                        String content = job.points.isEmpty() ? notes : String.join("\n", job.points);
                        String lang = language != null && language.matches("[a-zA-Z]{2,3}(-[a-zA-Z0-9]{2,8}){0,2}")
                                ? language : "zh-CN";
                        long age = System.currentTimeMillis() - job.image.createdAt();
                        if (age < 45_000) diagram = agent.planKnowledge(job.image.topic(), content, lang);
                        // Leave 180s for rendering plus a margin for upload before the reservation expires.
                        if (diagram != null && System.currentTimeMillis() - job.image.createdAt() < 45_000
                                && publishPreview(cid, id, diagram)) {
                            long renderStart = System.currentTimeMillis();
                            key = provider.generate(id, diagram, content, lang);
                            log.info("knowledge timing cid={} queueMs={} planMs={} renderAndUploadMs={}",
                                    cid, age, renderStart - job.image.createdAt() - age, System.currentTimeMillis() - renderStart);
                        }
                    } catch (Exception e) {
                        log.warn("knowledge image failed cid={} type={}", cid, e.getClass().getSimpleName());
                    }
                    complete(cid, id, key, diagram);
                });
            } catch (RejectedExecutionException e) {
                complete(cid, id, null, null);
            }
        });
        return reserved;
    }

    // Publish only to the matching reservation. Never hold the lesson lock across network calls.
    private boolean publishPreview(Long cid, String id, KnowledgeDiagram diagram) {
        State result = store.change(cid, old -> {
            State s = old.expire(System.currentTimeMillis());
            if (s.items.stream().noneMatch(i -> i.pending() && id.equals(i.image.id()))) return s;
            return new State(s.automatic, s.items.stream().map(i ->
                    id.equals(i.image.id()) ? i.preview(diagram) : i).toList(), s.suggestion);
        });
        return result.items.stream().anyMatch(i -> i.pending() && id.equals(i.image.id()));
    }

    private void complete(Long cid, String id, String key, KnowledgeDiagram diagram) {
        store.change(cid, old -> {
            State s = old.expire(System.currentTimeMillis());
            if (s.items.stream().noneMatch(i -> i.pending() && id.equals(i.image.id()))) return s;
            return new State(s.automatic, s.items.stream().map(i ->
                    id.equals(i.image.id()) ? i.finish(key, diagram) : i).toList(), s.suggestion);
        });
    }

    @Override public void destroy() { workers.shutdownNow(); }
}
