package com.studyagent.service.application.verla.clone;

import com.google.gson.Gson;
import com.studyagent.service.domain.verla.VerlaArtifact;
import com.studyagent.service.domain.verla.repo.VerlaArtifactRepository;
import com.studyagent.service.domain.verla.repo.VerlaConversationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.function.UnaryOperator;

/** Use a separate artifact so turn checkpoint rewrites never drop a ready image. */
@Component
@RequiredArgsConstructor
public class KnowledgeImageStore {
    private final VerlaConversationRepository conversations;
    private final VerlaArtifactRepository artifacts;
    private static final Gson JSON = new Gson();

    private static String uid(Long cid) { return "clone_knowledge_" + cid; }

    KnowledgeImageTool.State read(Long cid) {
        return parse(artifacts.findByUid(uid(cid)));
    }

    private KnowledgeImageTool.State parse(VerlaArtifact row) {
        return row == null ? KnowledgeImageTool.State.empty()
                : JSON.fromJson(row.getBodyOrRef(), KnowledgeImageTool.State.class);
    }

    @Transactional
    public KnowledgeImageTool.State change(Long cid, UnaryOperator<KnowledgeImageTool.State> update) {
        if (conversations.findByIdForUpdate(cid) == null) throw new IllegalStateException("lesson missing");
        var existing = artifacts.findByUid(uid(cid));
        var before = parse(existing);
        var after = update.apply(before);
        if (after == before) return before;
        var row = new VerlaArtifact();
        row.setArtifactUid(uid(cid));
        row.setConversationId(cid);
        row.setTurnId(0L);
        row.setSessionId(0L);
        row.setKind("video_tutor_knowledge");
        row.setMime("application/json");
        row.setStatus("READY");
        row.setUpdatedAt(LocalDateTime.now());
        row.setVersion(existing == null || existing.getVersion() == null ? 1 : existing.getVersion() + 1);
        String body = JSON.toJson(after);
        row.setBodyOrRef(body);
        row.setSizeBytes((long) body.getBytes(StandardCharsets.UTF_8).length);
        artifacts.upsertByUid(row);
        return after;
    }
}
