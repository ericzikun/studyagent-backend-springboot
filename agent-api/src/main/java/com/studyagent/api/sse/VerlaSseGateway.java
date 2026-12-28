package com.studyagent.api.sse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.api.config.VerlaSseProperties;
import com.studyagent.common.exception.RateLimitExceededException;
import com.studyagent.service.application.verla.VerlaFrontendPayloadSanitizer;
import com.studyagent.service.application.verla.sse.VerlaSseEventPayload;
import com.studyagent.service.domain.verla.VerlaEventInbox;
import com.studyagent.service.domain.verla.repo.VerlaEventInboxRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Verla SSE 网关（PR-16）
 * <p>
 * 详见 docs/verla-Java侧MVP技术方案.md §13 / docs/V2/SSE多Tab连接瓶颈分析与修复方案.md
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VerlaSseGateway {

    private static final int REPLAY_BATCH = 200;

    private final VerlaEventInboxRepository inboxRepository;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final VerlaSseProperties sseProperties;
    private final VerlaSseLeases leases;
    private final VerlaSseRedis redis;

    private final Map<Long, CopyOnWriteArrayList<EmitterRegistration>> emitters = new ConcurrentHashMap<>();
    private final Map<Long, CompletableFuture<Long>> restoring = new ConcurrentHashMap<>();
    private final AtomicLong registrationsTotal = new AtomicLong();
    private final AtomicLong idleClosedTotal = new AtomicLong();
    private final AtomicLong userLimitRejectedTotal = new AtomicLong();

    // A blocked write must not keep a dead connection counted forever.
    private static final long MAX_WRITE_NANOS = java.time.Duration.ofSeconds(60).toNanos();

    // Private to this gateway so Boot still configures the shared @Scheduled executor.
    private final ThreadPoolTaskScheduler heartbeatScheduler = new ThreadPoolTaskScheduler();

    private final ThreadPoolTaskScheduler leaseScheduler = new ThreadPoolTaskScheduler();

    @PostConstruct
    void start() {
        registerGauge();
        heartbeatScheduler.setThreadNamePrefix("verla-sse-heartbeat-");
        heartbeatScheduler.setAwaitTerminationSeconds(5);
        heartbeatScheduler.initialize();
        var interval = java.time.Duration.ofMillis(sseProperties.getHeartbeatIntervalMs());
        leaseScheduler.setThreadNamePrefix("verla-sse-lease-");
        leaseScheduler.setAwaitTerminationSeconds(5);
        leaseScheduler.initialize();
        leaseScheduler.scheduleWithFixedDelay(this::renewLeases, interval);
        heartbeatScheduler.scheduleWithFixedDelay(this::heartbeat, interval);
    }

    void registerGauge() {
        meterRegistry.gauge("verla.sse.connections.total", Tags.empty(), this,
                g -> g.emitters.values().stream().mapToInt(List::size).sum());
        meterRegistry.gauge("verla.sse.conversations.total", Tags.empty(), this,
                g -> g.emitters.size());
        meterRegistry.gauge("verla.sse.registrations.total", Tags.empty(), registrationsTotal,
                AtomicLong::get);
        meterRegistry.gauge("verla.sse.idle_closed.total", Tags.empty(), idleClosedTotal,
                AtomicLong::get);
        meterRegistry.gauge("verla.sse.user_limit_rejected.total", Tags.empty(), userLimitRejectedTotal,
                AtomicLong::get);
    }

    @PreDestroy
    void closeAll() {
        leaseScheduler.shutdown();
        heartbeatScheduler.shutdown();
        emitters.forEach((cid, list) -> {
            for (EmitterRegistration reg : list) {
                completeQuietly(reg.emitter);
                remove(cid, reg);
            }
        });
    }

    /**
     * 注册一个新的 SseEmitter；补发该 conv 中 delivery_seq &gt; lastEventId（或 lastEventId 缺失时从 0）的已 PROCESSED 事件。
     */
    public SseEmitter register(Long conversationId, Long lastEventId, String clerkUserId) {
        String lease = leases.open(clerkUserId, conversationId);
        if (lease == null) {
            userLimitRejectedTotal.incrementAndGet();
            throw new RateLimitExceededException("verla-sse-subscribe");
        }

        long now = System.currentTimeMillis();
        SseEmitter em = new SseEmitter(sseProperties.getEmitterTimeoutMs());
        long replayAfter = (lastEventId != null && lastEventId > 0) ? lastEventId : 0L;
        EmitterRegistration reg = new EmitterRegistration(em, clerkUserId, now, replayAfter, lease);
        emitters.compute(conversationId, (id, current) -> {
            var list = current == null ? new CopyOnWriteArrayList<EmitterRegistration>() : current;
            list.add(reg);
            return list;
        });
        registrationsTotal.incrementAndGet();

        em.onCompletion(() -> remove(conversationId, reg));
        em.onTimeout(() -> {
            log.debug("[Verla/sse] emitter timeout cid={} user={}", conversationId, clerkUserId);
            remove(conversationId, reg);
        });
        em.onError(t -> remove(conversationId, reg));

        try {
            em.send(SseEmitter.event().name("ready").data("ok"));
        } catch (Exception e) {
            log.warn("[Verla/sse] initial ready frame failed cid={}: {}", conversationId, e.getMessage());
            remove(conversationId, reg);
            return em;
        }

        try {
            Long latest = restoreProgress(conversationId);
            if (latest == null) {
                // A new conversation has no inbox event yet. Keep the emitter
                // open so the first command event can be delivered live.
                // There is nothing to replay, so it can leave replay mode now.
                synchronized (reg.deliveryLock) {
                    reg.replaying = false;
                }
                return em;
            }
            deliver(conversationId, List.of(reg), latest, replayAfter == 0L);
            // While replay was in progress, only the largest live hint was needed.
            synchronized (reg.deliveryLock) {
                reg.replaying = false;
            }
            onProgress(conversationId, reg.pendingThrough);
        } catch (Exception e) {
            log.warn("[Verla/sse] replay failed cid={} after={}", conversationId, replayAfter, e);
            completeQuietly(em);
            remove(conversationId, reg);
        }
        return em;
    }

    private Long restoreProgress(Long cid) {
        var mine = new CompletableFuture<Long>();
        var active = restoring.putIfAbsent(cid, mine);
        if (active != null) return active.join();
        try {
            Long latest = inboxRepository.latestDelivery(cid);
            if (latest != null) redis.advance(cid, latest, false);
            mine.complete(latest);
            return latest;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            restoring.remove(cid, mine);
        }
    }

    void onProgress(Long cid, long through) {
        var list = emitters.get(cid);
        log.debug("[Verla/sse/diag] progress received cid={} through={} emitters={}",
                cid, through, list == null ? 0 : list.size());
        if (list == null || through <= 0) return;
        // Serialize reads per conversation. Later hints recheck cursors after entering.
        synchronized (list) {
            var behind = new ArrayList<EmitterRegistration>();
            for (var reg : list) {
                synchronized (reg.deliveryLock) {
                    log.debug("[Verla/sse/diag] emitter state cid={} through={} lastSent={} closed={} replaying={}",
                            cid, through, reg.lastSentEventId, reg.closed.get(), reg.replaying);
                    if (reg.closed.get() || reg.lastSentEventId >= through) continue;
                    if (reg.replaying) {
                        reg.pendingThrough = Math.max(reg.pendingThrough, through);
                    } else {
                        behind.add(reg);
                    }
                }
            }
            if (!behind.isEmpty()) deliver(cid, behind, through, false);
        }
    }

    // Never wait for deliveryLock, servlet I/O or replay queries on this thread.
    void renewLeases() {
        emitters.forEach((cid, list) -> {
            for (EmitterRegistration reg : list) {
                if (reg.closed.get()) continue;
                long started = reg.writeStartedNanos;
                boolean stalled = started != 0 && System.nanoTime() - started >= MAX_WRITE_NANOS;
                try {
                    if (!stalled && leases.renew(reg.clerkUserId, cid, reg.lease)) continue;
                } catch (RuntimeException ex) {
                    log.warn("SSE lease renewal failed cid={}", cid, ex);
                }
                remove(cid, reg);
                // complete() can wait for an in-flight write. Keep it off the lease thread.
                heartbeatScheduler.execute(() -> completeQuietly(reg.emitter));
            }
        });
    }

    public void heartbeat() {
        if (emitters.isEmpty()) {
            return;
        }
        emitters.forEach((cid, list) -> {
            for (EmitterRegistration reg : list) {
                try {
                    sendHeartbeat(reg);
                } catch (Exception e) {
                    completeQuietly(reg.emitter);
                    remove(cid, reg);
                }
            }
        });
        var ids = List.copyOf(emitters.keySet());
        if (ids.isEmpty()) return;
        List<String> values;
        try {
            values = redis.latest(ids);
        } catch (RuntimeException e) {
            meterRegistry.counter("verla.sse.heartbeat.errors").increment();
            log.warn("[Verla/sse] progress check failed", e);
            return;
        }
        if (values == null || values.size() != ids.size()) return;
        for (int i = 0; i < ids.size(); i++) {
            Long cid = ids.get(i);
            if (!emitters.containsKey(cid)) continue;
            try {
                String value = values.get(i);
                Long latest = value == null ? restoreProgress(cid) : Long.valueOf(value);
                if (latest != null) onProgress(cid, latest);
            } catch (RuntimeException e) {
                meterRegistry.counter("verla.sse.heartbeat.errors").increment();
                log.warn("[Verla/sse] catch-up failed cid={}", cid, e);
            }
        }
    }

    /** 关闭长时间无业务事件的 SSE 连接，释放 Tomcat 连接与内存。 */
    @Scheduled(fixedDelayString = "${verla.sse.idle-sweep-interval-ms:60000}")
    public void sweepIdleConnections() {
        long idleTimeoutMs = sseProperties.getIdleTimeoutMs();
        if (idleTimeoutMs <= 0L || emitters.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        emitters.forEach((cid, list) -> {
            for (EmitterRegistration reg : list) {
                if (now - reg.lastBusinessWriteAtMs >= idleTimeoutMs) {
                    log.info("[Verla/sse] idle close cid={} user={} idleMs={}",
                            cid, reg.clerkUserId, now - reg.lastBusinessWriteAtMs);
                    idleClosedTotal.incrementAndGet();
                    completeQuietly(reg.emitter);
                    remove(cid, reg);
                }
            }
        });
    }

    private void deliver(Long cid, List<EmitterRegistration> targets, long through, boolean fullCatchUp) {
        long cursor = targets.stream().mapToLong(reg -> reg.lastSentEventId).min().orElseThrow();
        while (cursor < through) {
            var page = inboxRepository.findReplayByConversation(cid, cursor, REPLAY_BATCH);
            log.debug("[Verla/sse/diag] replay query cid={} after={} through={} rows={}",
                    cid, cursor, through, page.size());
            if (page.isEmpty()) return;
            for (var row : page) {
                // Live readers can consume the rest of a committed page in one query.
                if (fullCatchUp && row.getDeliverySeq() > through) return;
                cursor = row.getDeliverySeq();
                var frame = fullCatchUp && shouldOmitPlanIntentReplay(row.getEventType()) ? null : toReplayPayload(row);
                log.debug("[Verla/sse/diag] replay row cid={} deliverySeq={} status={} type={} frame={}",
                        cid, row.getDeliverySeq(), row.getStatus(), row.getEventType(), frame == null ? "omitted" : "ready");
                for (var reg : targets) {
                    synchronized (reg.deliveryLock) {
                        if (reg.closed.get() || reg.lastSentEventId >= cursor) continue;
                        if (frame == null) {
                            reg.lastSentEventId = cursor;
                        } else if (sendOrdered(reg, frame, cid)) {
                            reg.touchBusinessWrite();
                        }
                    }
                }
            }
            if (page.size() < REPLAY_BATCH || targets.stream().allMatch(reg -> reg.closed.get())) return;
        }
    }

    private static boolean shouldOmitPlanIntentReplay(String eventType) {
        if (eventType == null) {
            return false;
        }
        return "PLAN_INTENT_STREAM_CHUNK".equals(eventType)
                || "PLAN_INTENT_RESOLVED".equals(eventType);
    }

    /** Caller must hold {@link EmitterRegistration#deliveryLock}. */
    private boolean sendOrdered(EmitterRegistration reg, VerlaSseEventPayload payload, Long conversationId) {
        Long eventId = payload.getId();
        if (eventId == null || eventId <= reg.lastSentEventId) {
            return true;
        }
        try {
            write(reg, SseEmitter.event()
                    .id(String.valueOf(eventId))
                    .name("verla")
                    .data(VerlaSseEventVO.from(payload), MediaType.APPLICATION_JSON));
            reg.lastSentEventId = eventId;
            log.debug("[Verla/sse/diag] send success cid={} id={} type={}",
                    conversationId, eventId, payload.getType());
            return true;
        } catch (IOException ioe) {
            log.debug("[Verla/sse] send io fail (likely disconnected) cid={} id={}: {}",
                    conversationId, payload.getId(), ioe.getMessage());
            remove(conversationId, reg);
            return false;
        } catch (Exception e) {
            log.warn("[Verla/sse] send unexpected fail cid={} id={}: {}",
                    conversationId, payload.getId(), e.getMessage());
            remove(conversationId, reg);
            return false;
        }
    }

    private void sendHeartbeat(EmitterRegistration reg) throws IOException {
        synchronized (reg.deliveryLock) {
            if (!reg.closed.get()) write(reg, SseEmitter.event().name("ping").data("h"));
        }
    }

    // Both event and ping writes already hold this connection's deliveryLock.
    private void write(EmitterRegistration reg, SseEmitter.SseEventBuilder frame) throws IOException {
        reg.writeStartedNanos = System.nanoTime();
        try {
            reg.emitter.send(frame);
        } finally {
            reg.writeStartedNanos = 0;
        }
    }

    private VerlaSseEventPayload toReplayPayload(VerlaEventInbox row) {
        Map<String, Object> payloadMap = null;
        try {
            if (row.getPayloadJson() != null && !row.getPayloadJson().isBlank()) {
                var root = objectMapper.readTree(row.getPayloadJson());
                var data = root.path("payload");
                if (row.getEventType().endsWith("ARTIFACT_UPDATED")
                        && ("assignment_code_file".equals(data.path("kind").asText())
                        || "assignment_code_file".equals(root.path("kind").asText()))) return null;
                if (data.isObject()) {
                    payloadMap = objectMapper.convertValue(data, new com.fasterxml.jackson.core.type.TypeReference<>() {});
                    if (row.getDeliveryProgress() != null) {
                        payloadMap.put("progress", objectMapper.readTree(row.getDeliveryProgress()));
                    }
                    if ("ASSIGNMENT_CLARIFY_FORM_READY".equals(row.getEventType())) {
                        payloadMap.putIfAbsent("formId", "form-" + row.getSessionId());
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot decode delivery " + row.getId(), e);
        }
        return VerlaSseEventPayload.builder()
                .id(row.getDeliverySeq())
                .type(row.getEventType())
                .conversationId(row.getConversationId())
                .turnId(row.getTurnId())
                .sessionId(row.getSessionId())
                .stepId(row.getStepId())
                .stepSeq(row.getStepSeq())
                .payload(VerlaFrontendPayloadSanitizer.sanitize(row.getEventType(), payloadMap))
                .build();
    }

    private void remove(Long conversationId, EmitterRegistration reg) {
        if (!reg.closed.compareAndSet(false, true)) {
            return;
        }
        emitters.computeIfPresent(conversationId, (id, list) -> {
            list.remove(reg);
            return list.isEmpty() ? null : list;
        });
        try {
            leases.close(reg.clerkUserId, conversationId, reg.lease);
        } catch (RuntimeException ex) {
            log.warn("SSE lease cleanup deferred to expiry cid={}", conversationId);
        }
    }

    private static void completeQuietly(SseEmitter em) {
        try {
            em.complete();
        } catch (Exception ignored) {
            // ignored
        }
    }

    private static final class EmitterRegistration {
        private final String lease;
        private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        private final SseEmitter emitter;
        private final String clerkUserId;
        private final Object deliveryLock = new Object();
        private long pendingThrough;
        private boolean replaying = true;
        private long lastSentEventId;
        private volatile long writeStartedNanos;
        private volatile long lastBusinessWriteAtMs;

        private EmitterRegistration(
                SseEmitter emitter,
                String clerkUserId,
                long registeredAtMs,
                long replayAfterEventId, String lease) {
            this.lease = lease;
            this.emitter = emitter;
            this.clerkUserId = clerkUserId;
            this.lastSentEventId = replayAfterEventId;
            this.lastBusinessWriteAtMs = registeredAtMs;
        }

        private void touchBusinessWrite() {
            lastBusinessWriteAtMs = System.currentTimeMillis();
        }
    }
}
