package com.studyagent.infra.mq;

import com.studyagent.service.application.verla.VerlaTurnOrchestrator;
import com.studyagent.service.domain.mq.MqOutbox;
import com.studyagent.service.domain.mq.MqOutboxRepository;
import com.studyagent.service.domain.verla.dispatch.AssignmentRunDispatchGate;
import com.studyagent.service.domain.verla.dispatch.CapabilityRunDispatchGate;
import com.studyagent.service.domain.verla.state.SessionStatus;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Each method commits separately, including when invoked by an AFTER_COMMIT listener. */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
public class OutboxDispatchTransactions {
    private final JdbcTemplate db;
    private final MqOutboxRepository repository;
    private final AssignmentRunDispatchGate assignment;
    private final CapabilityRunDispatchGate capabilities;
    private final VerlaTurnOrchestrator orchestrator;
    private final ApplicationEventPublisher events;

    private static final String DUE = " retry_count < max_retries AND ((status=0 AND "
            + "(next_retry_at IS NULL OR next_retry_at<=NOW(6))) OR (status=3 AND lease_until<=NOW(6))) ";
    private static final String OWNED = " WHERE id=? AND status=3 AND worker_id=? AND lease_until>NOW(6)";
    private static final String ORDER = " ORDER BY created_at,id LIMIT ?";
    private static final String EXISTING = " EXISTS (SELECT 1 FROM verla_dispatch_occupancy x WHERE x.session_id=o.session_id)";
    private static final Map<String, String> POOLS = Map.of(
            "cmd.assignment.run", "assignment", "cmd.agent.control.retry", "assignment",
            "cmd.detection.run", "detection", "cmd.humanizer.run", "humanizer");

    public enum Admission { SKIP, DEFERRED, FIRST, UNCERTAIN }
    public record Exhausted(long id, String action, Long sessionId, boolean uncertain, boolean occupied) {}

    @PostConstruct
    void configure() {
        checkLimit("assignment", assignment.maxConcurrency());
        checkLimit("detection", capabilities.maxConcurrency("cmd.detection.run"));
        checkLimit("humanizer", capabilities.maxConcurrency("cmd.humanizer.run"));
    }

    private void checkLimit(String pool, int configured) {
        db.update("INSERT INTO verla_dispatch_pool(pool_code,max_concurrency) VALUES(?,?) "
                + "ON DUPLICATE KEY UPDATE pool_code=pool_code", pool, configured);
        if (db.queryForObject("SELECT max_concurrency FROM verla_dispatch_pool WHERE pool_code=?",
                Integer.class, pool) != configured) {
            throw new IllegalStateException("Dispatch limit differs from database for " + pool);
        }
    }

    public List<Long> candidates(int limit) {
        // Apply the quota before LIMIT, so a blocked prefix cannot hide other pools or retries.
        var ids = new ArrayList<>(db.queryForList("SELECT id FROM mq_outbox o WHERE " + DUE
                + " AND (session_id IS NULL OR action NOT IN ('cmd.assignment.run','cmd.agent.control.retry',"
                + "'cmd.detection.run','cmd.humanizer.run') OR " + EXISTING + ")" + ORDER, Long.class, limit));
        db.query("SELECT p.pool_code,p.max_concurrency,COUNT(x.session_id) used_count FROM verla_dispatch_pool p "
                + "LEFT JOIN verla_dispatch_occupancy x ON x.pool_code=p.pool_code GROUP BY p.pool_code,p.max_concurrency",
                rs -> {
                    int max = rs.getInt(2);
                    int remaining = max == 0 ? limit : Math.min(limit, max - rs.getInt(3));
                    if (remaining > 0) {
                        String actions = switch (rs.getString(1)) {
                            case "assignment" -> "('cmd.assignment.run','cmd.agent.control.retry')";
                            case "detection" -> "('cmd.detection.run')";
                            case "humanizer" -> "('cmd.humanizer.run')";
                            default -> throw new IllegalStateException("Unknown dispatch pool");
                        };
                        ids.addAll(db.queryForList("SELECT id FROM mq_outbox o WHERE " + DUE
                                + " AND session_id IS NOT NULL AND action IN " + actions
                                + " AND NOT " + EXISTING + ORDER, Long.class, remaining));
                    }
                });
        return ids;
    }

    public MqOutbox claim(long id, long seconds) {
        String owner = UUID.randomUUID().toString();
        int rows = db.update("UPDATE mq_outbox SET status=3, worker_id=?, lease_until=TIMESTAMPADD(SECOND,?,NOW()), "
                + "last_claimed_at=NOW() WHERE id=? AND " + DUE, owner, seconds, id);
        return rows == 1 ? repository.findById(id) : null;
    }

    private String lockSession(Long sessionId) {
        var rows = db.queryForList("SELECT status FROM verla_sessions WHERE id=? FOR UPDATE", String.class, sessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private boolean occupied(Long sessionId) {
        return db.queryForObject("SELECT COUNT(*) FROM verla_dispatch_occupancy WHERE session_id=?",
                Integer.class, sessionId) == 1;
    }

    public Admission admit(MqOutbox m) {
        String pool = m.isVerla() ? POOLS.get(m.getAction()) : null;
        int max = pool == null ? 0 : db.queryForObject(
                "SELECT max_concurrency FROM verla_dispatch_pool WHERE pool_code=? FOR UPDATE", Integer.class, pool);
        boolean execution = pool != null || isCancellable(m);
        String status = execution ? lockSession(m.getSessionId()) : null;
        var flags = db.queryForList("SELECT delivery_uncertain FROM mq_outbox" + OWNED + " FOR UPDATE",
                Integer.class, m.getId(), m.getWorkerId());
        if (flags.isEmpty()) return Admission.SKIP;
        if (execution && (status == null || SessionStatus.valueOf(status).isTerminal() || "CANCELLING".equals(status))) {
            db.update("UPDATE mq_outbox SET status=2,lease_until=NULL,error_message='Execution no longer eligible'"
                    + OWNED, m.getId(), m.getWorkerId());
            return Admission.SKIP;
        }
        if (pool != null) {
            var held = db.queryForList("SELECT pool_code FROM verla_dispatch_occupancy WHERE session_id=?",
                    String.class, m.getSessionId());
            if (!held.isEmpty() && !pool.equals(held.get(0))) throw new IllegalStateException("Dispatch pool mismatch");
            if (held.isEmpty() && max > 0) {
                // READ COMMITTED + exclusive pool lock serializes additions. Concurrent releases only free capacity.
                if (db.queryForObject("SELECT COUNT(*) FROM verla_dispatch_occupancy WHERE pool_code=?",
                        Integer.class, pool) >= max) {
                    int changed = db.update("UPDATE mq_outbox SET status=0,worker_id=NULL,lease_until=NULL" + OWNED,
                            m.getId(), m.getWorkerId());
                    return changed == 1 ? Admission.DEFERRED : Admission.SKIP;
                }
                db.update("INSERT INTO verla_dispatch_occupancy(session_id,pool_code) VALUES(?,?)", m.getSessionId(), pool);
            }
        }
        // Until we have evidence to the contrary, even a JVM crash may mean delivery.
        if (flags.get(0) == 0 && db.update("UPDATE mq_outbox SET delivery_uncertain=1" + OWNED, m.getId(), m.getWorkerId()) != 1) {
            throw new IllegalStateException("Lost dispatch lease before publish");
        }
        return flags.get(0) == 0 ? Admission.FIRST : Admission.UNCERTAIN;
    }

    private boolean isCancellable(MqOutbox m) {
        return m.isVerla() && switch (m.getAction()) {
            case "cmd.note.generate", "cmd.simulation.generate", "cmd.assignment.chat",
                    "cmd.assignment.chat.control.retry" -> true;
            default -> false;
        };
    }

    public boolean sent(MqOutbox m) {
        return db.update("UPDATE mq_outbox SET status=1,lease_until=NULL,next_retry_at=NULL,"
                + "delivery_uncertain=0,error_message=NULL" + OWNED, m.getId(), m.getWorkerId()) == 1;
    }

    public void failed(MqOutbox m, String reason, boolean uncertain) {
        boolean exhausted = m.getRetryCount() + 1 >= m.getMaxRetries();
        boolean execution = m.isVerla() && (POOLS.containsKey(m.getAction()) || isCancellable(m));
        String status = execution ? lockSession(m.getSessionId()) : null;
        int delay = 10 * (int) Math.pow(3, m.getRetryCount());
        boolean stopping = execution && (status == null || SessionStatus.valueOf(status).isTerminal()
                || "CANCELLING".equals(status));
        int changed = db.update("UPDATE mq_outbox SET retry_count=retry_count+1,worker_id=NULL,lease_until=NULL,"
                + "error_message=LEFT(?,500),delivery_uncertain=?,status=?,next_retry_at=TIMESTAMPADD(SECOND,?,NOW())"
                + OWNED, reason, uncertain, exhausted || stopping ? 2 : 0, delay, m.getId(), m.getWorkerId());
        if (changed != 1) return;
        if (!uncertain && ("CANCELLING".equals(status) || (exhausted && "DISPATCHING".equals(status)))) {
            orchestrator.onUndeliveredCommand(m);
        }
        if (exhausted) {
            events.publishEvent(new Exhausted(m.getId(), m.getAction(), m.getSessionId(), uncertain,
                    execution && occupied(m.getSessionId())));
        }
    }
}
