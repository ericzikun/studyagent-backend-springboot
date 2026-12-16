package com.studyagent.api.service.ops;

import com.studyagent.api.config.OpsAlertProperties;
import com.studyagent.api.service.robot.RobotNotifyRouteKind;
import com.studyagent.api.service.robot.RobotNotifyService;
import com.studyagent.service.application.verla.notification.OpsTaskFailureEvent;
import com.studyagent.service.domain.demo.note.NoteConversation;
import com.studyagent.service.domain.demo.note.repo.DemoNoteRepository;
import com.studyagent.service.domain.verla.VerlaConversation;
import com.studyagent.service.domain.verla.VerlaSession;
import com.studyagent.service.domain.verla.repo.VerlaConversationRepository;
import com.studyagent.service.domain.verla.repo.VerlaSessionRepository;
import com.studyagent.service.domain.verla.state.SessionStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 将已确认的失败事件组装成 OPS 告警并发送。
 *
 * <p>本服务运行在独立的 {@code opsAlertExecutor} 上；任何异常只记录日志，
 * 绝不向事件管道抛出。</p>
 */
@Slf4j
@Service
public class OpsAlertService {

    private final VerlaSessionRepository sessionRepository;
    private final VerlaConversationRepository conversationRepository;
    private final RobotNotifyService robotNotifyService;
    private final OpsAlertProperties properties;
    private final OpsAlertClassifier classifier;
    private final OpsAlertFormatter formatter;
    private final OpsAlertRateLimiter rateLimiter;
    private final DemoNoteRepository noteRepository;

    public OpsAlertService(
            VerlaSessionRepository sessionRepository,
            VerlaConversationRepository conversationRepository,
            RobotNotifyService robotNotifyService,
            OpsAlertProperties properties,
            OpsAlertClassifier classifier,
            OpsAlertFormatter formatter,
            OpsAlertRateLimiter rateLimiter) {
        this(sessionRepository, conversationRepository, robotNotifyService, properties,
                classifier, formatter, rateLimiter, null);
    }

    @Autowired
    public OpsAlertService(
            VerlaSessionRepository sessionRepository,
            VerlaConversationRepository conversationRepository,
            RobotNotifyService robotNotifyService,
            OpsAlertProperties properties,
            OpsAlertClassifier classifier,
            OpsAlertFormatter formatter,
            OpsAlertRateLimiter rateLimiter,
            @Autowired(required = false) DemoNoteRepository noteRepository) {
        this.sessionRepository = sessionRepository;
        this.conversationRepository = conversationRepository;
        this.robotNotifyService = robotNotifyService;
        this.properties = properties;
        this.classifier = classifier;
        this.formatter = formatter;
        this.rateLimiter = rateLimiter;
        this.noteRepository = noteRepository;
    }

    public void handle(OpsTaskFailureEvent event) {
        try {
            if (!properties.isEnabled() || event == null || event.sessionId() == null) {
                return;
            }

            VerlaSession session = sessionRepository.findById(event.sessionId());
            if (session == null || !SessionStatus.FAILED.name().equals(session.getStatus())) {
                // 迟到/重复/已取消的事件：只认最终 FAILED 的 session
                return;
            }

            boolean isExamPrep = isExamPrepSession(session);
            OpsAlertKind kind = classifier.classify(event.eventType(), session, isExamPrep);
            if (kind == null) {
                return;
            }
            if (kind.preRun() && !properties.isIncludePreRun()) {
                return;
            }
            if (kind.capability() && !properties.isIncludeCapability()) {
                return;
            }

            if (!rateLimiter.tryAcquire()) {
                log.warn("[ops-alert] rate limited sessionId={} type={} limit={}/min",
                        session.getId(), event.eventType(), properties.getMaxPerMinute());
                return;
            }

            VerlaConversation conversation = session.getConversationId() == null
                    ? null
                    : conversationRepository.findById(session.getConversationId());
            String title = formatter.buildTitle(kind, session, properties.getEnv(), isExamPrep);
            String content = formatter.buildContent(
                    kind, session, conversation, event.payload(), event.eventType(), isExamPrep);

            if (properties.isDryRun()) {
                log.info("[ops-alert] dry-run sessionId={} type={} title={}",
                        session.getId(), event.eventType(), title);
                return;
            }

            String alertEventId = kind.alertType() + ":" + session.getId();
            robotNotifyService.dispatch(
                    RobotNotifyRouteKind.OPS,
                    alertEventId,
                    kind.scene(),
                    kind.severity(),
                    title,
                    content,
                    metadata(kind, session, event));
        } catch (Exception e) {
            log.warn("[ops-alert] handle failed sessionId={} type={}: {}",
                    event == null ? null : event.sessionId(),
                    event == null ? null : event.eventType(),
                    e.getMessage());
        }
    }

    private Map<String, Object> metadata(OpsAlertKind kind, VerlaSession session, OpsTaskFailureEvent event) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("kind", kind.alertType());
        meta.put("stage", kind.label());
        meta.put("env", properties.getEnv());
        meta.put("session_id", session.getId());
        if (session.getConversationId() != null) {
            meta.put("conversation_id", session.getConversationId());
        }
        if (session.getTurnId() != null) {
            meta.put("turn_id", session.getTurnId());
        }
        meta.put("event_type", event.eventType());
        return meta;
    }

    private boolean isExamPrepSession(VerlaSession session) {
        if (noteRepository == null || session == null || session.getConversationId() == null) {
            return false;
        }
        String kind = session.getKind() == null ? "" : session.getKind().toUpperCase(Locale.ROOT);
        if (!"NOTE".equals(kind)) {
            return false;
        }
        NoteConversation noteConv = noteRepository.findByVerlaConversationId(session.getConversationId()).orElse(null);
        return noteConv != null
                && noteConv.getFeatures() != null
                && noteConv.getFeatures().toLowerCase(Locale.ROOT).contains("exam_prep");
    }
}
