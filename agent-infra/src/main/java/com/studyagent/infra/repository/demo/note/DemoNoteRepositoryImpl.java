package com.studyagent.infra.repository.demo.note;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.studyagent.infra.entity.demo.note.DemoNoteConversationEntity;
import com.studyagent.infra.entity.demo.note.DemoNoteMessageEntity;
import com.studyagent.infra.mapper.demo.note.DemoNoteConversationMapper;
import com.studyagent.infra.mapper.demo.note.DemoNoteMessageMapper;
import com.studyagent.service.domain.demo.note.NoteConversation;
import com.studyagent.service.domain.demo.note.NoteMessage;
import com.studyagent.service.domain.demo.note.repo.DemoNoteRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/** 笔记 demo 仓库实现：MP 实体 <-> 领域对象互转。 */
@Repository
@RequiredArgsConstructor
public class DemoNoteRepositoryImpl implements DemoNoteRepository {

    private final DemoNoteConversationMapper convMapper;
    private final DemoNoteMessageMapper msgMapper;

    @Override
    public NoteConversation saveConversation(NoteConversation c, Change change) {
        if (change == Change.CREATE) {
            DemoNoteConversationEntity row = toEntity(c);
            convMapper.insert(row);
            c.setId(row.getId());
            return c;
        }
        if (change == Change.FIRST_TURN) {
            // A new source deliberately replaces the previous note and its generated resources.
            convMapper.updateById(toEntity(c));
            return c;
        }
        var update = new LambdaUpdateWrapper<DemoNoteConversationEntity>()
                .eq(DemoNoteConversationEntity::getId, c.getId())
                .set(DemoNoteConversationEntity::getUpdatedAt, LocalDateTime.now());
        switch (change) {
            case LINK -> update
                    .set(DemoNoteConversationEntity::getVerlaConversationId, c.getVerlaConversationId());
            case STATUS -> update
                    .set(DemoNoteConversationEntity::getStatus, c.getStatus());
            case PROPOSAL -> update
                    .set(DemoNoteConversationEntity::getPendingProposalJson, c.getPendingProposalJson());
            case ACCEPT -> update
                    .set(DemoNoteConversationEntity::getNoteMd, c.getNoteMd())
                    .set(DemoNoteConversationEntity::getNoteVersion, c.getNoteVersion())
                    .set(DemoNoteConversationEntity::getPendingProposalJson, c.getPendingProposalJson())
                    .set(DemoNoteConversationEntity::getStatus, c.getStatus());
            case TITLE -> update
                    .set(DemoNoteConversationEntity::getTitle, c.getTitle());
            case NOTE -> update
                    .set(DemoNoteConversationEntity::getNoteMd, c.getNoteMd())
                    .set(DemoNoteConversationEntity::getNoteVersion, c.getNoteVersion())
                    .set(DemoNoteConversationEntity::getStatus, c.getStatus());
            case GUIDE -> update
                    .set(DemoNoteConversationEntity::getStudyGuideMd, c.getStudyGuideMd());
            case EXTRAS -> update
                    .set(DemoNoteConversationEntity::getStudyGuideMd, c.getStudyGuideMd())
                    .set(DemoNoteConversationEntity::getMindmapJson, c.getMindmapJson())
                    .set(DemoNoteConversationEntity::getBlogMd, c.getBlogMd())
                    .set(DemoNoteConversationEntity::getBlogAudioSourceHash, c.getBlogAudioSourceHash())
                    .set(DemoNoteConversationEntity::getBlogAudioJson, c.getBlogAudioJson())
                    .set(DemoNoteConversationEntity::getBlogAudioStatus, c.getBlogAudioStatus())
                    .set(DemoNoteConversationEntity::getQuizJson, c.getQuizJson())
                    .set(DemoNoteConversationEntity::getQuizAttemptJson, c.getQuizAttemptJson())
                    .set(DemoNoteConversationEntity::getInfographicUrl, c.getInfographicUrl())
                    .set(DemoNoteConversationEntity::getInfographicStatus, c.getInfographicStatus());
            case QUIZ -> update
                    .set(DemoNoteConversationEntity::getQuizJson, c.getQuizJson());
            case ATTEMPT -> update
                    .set(DemoNoteConversationEntity::getQuizAttemptJson, c.getQuizAttemptJson());
            case INFOGRAPHIC -> update
                    .set(DemoNoteConversationEntity::getInfographicUrl, c.getInfographicUrl())
                    .set(DemoNoteConversationEntity::getInfographicStatus, c.getInfographicStatus());
            case INFOGRAPHIC_STATUS -> update
                    .set(DemoNoteConversationEntity::getInfographicStatus, c.getInfographicStatus());
            case AUDIO -> update
                    .set(DemoNoteConversationEntity::getBlogAudioStatus, c.getBlogAudioStatus())
                    .set(DemoNoteConversationEntity::getBlogAudioJson, c.getBlogAudioJson());
            case FINISH -> update
                    .set(DemoNoteConversationEntity::getInfographicStatus, c.getInfographicStatus())
                    .set(DemoNoteConversationEntity::getStatus, c.getStatus());
            default -> throw new IllegalArgumentException("Unexpected Note update " + change);
        }
        convMapper.update(null, update);
        return c;
    }

    // Read the latest row before merging questions, checking the attempt or changing the note version.
    private LambdaQueryWrapper<DemoNoteConversationEntity> conversationQuery() {
        var query = new LambdaQueryWrapper<DemoNoteConversationEntity>();
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            query.last("FOR UPDATE");
        }
        return query;
    }

    @Override
    public NoteMessage appendMessage(NoteMessage message) {
        DemoNoteMessageEntity e = toEntity(message);
        Integer nextSeq = nextSeq(message.getConversationId());
        e.setSeq(nextSeq);
        e.setCreatedAt(LocalDateTime.now());
        msgMapper.insert(e);
        message.setId(e.getId());
        message.setSeq(nextSeq);
        message.setCreatedAt(e.getCreatedAt());
        return message;
    }

    @Override
    public List<NoteMessage> listRecentMessages(Long conversationId, int limit) {
        List<DemoNoteMessageEntity> rows = msgMapper.selectList(
                new LambdaQueryWrapper<DemoNoteMessageEntity>()
                        .eq(DemoNoteMessageEntity::getConversationId, conversationId)
                        .orderByDesc(DemoNoteMessageEntity::getSeq)
                        .last("LIMIT " + Math.max(limit, 1)));
        // 查询取的是最近 N 条（新→旧）；返回前翻成旧→新，调用方的字节预算从尾部往前裁才成立
        List<NoteMessage> messages = new ArrayList<>(rows.size());
        for (DemoNoteMessageEntity row : rows) {
            messages.add(toDomain(row));
        }
        Collections.reverse(messages);
        return messages;
    }

    @Override
    public void deleteMessages(Long conversationId) {
        msgMapper.delete(new LambdaQueryWrapper<DemoNoteMessageEntity>()
                .eq(DemoNoteMessageEntity::getConversationId, conversationId));
    }

    /** 会话内下一个 seq（当前最大值 +1）；无消息时从 1 开始。 */
    private Integer nextSeq(Long conversationId) {
        DemoNoteMessageEntity last = msgMapper.selectOne(
                new LambdaQueryWrapper<DemoNoteMessageEntity>()
                        .eq(DemoNoteMessageEntity::getConversationId, conversationId)
                        .orderByDesc(DemoNoteMessageEntity::getSeq)
                        .last("LIMIT 1"));
        return last == null || last.getSeq() == null ? 1 : last.getSeq() + 1;
    }

    @Override
    public Optional<NoteConversation> getOwnedConversation(String clerkUserId, Long conversationId) {
        DemoNoteConversationEntity e = convMapper.selectOne(conversationQuery()
                .eq(DemoNoteConversationEntity::getId, conversationId)
                .eq(DemoNoteConversationEntity::getClerkUserId, clerkUserId));
        return Optional.ofNullable(e).map(this::toDomain);
    }

    @Override
    public Optional<NoteConversation> findById(Long conversationId) {
        if (conversationId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(convMapper.selectOne(conversationQuery().eq(DemoNoteConversationEntity::getId, conversationId))).map(this::toDomain);
    }

    @Override
    public Optional<NoteConversation> findByVerlaConversationId(Long verlaConversationId) {
        if (verlaConversationId == null) {
            return Optional.empty();
        }
        DemoNoteConversationEntity e = convMapper.selectOne(conversationQuery()
                .eq(DemoNoteConversationEntity::getVerlaConversationId, verlaConversationId));
        return Optional.ofNullable(e).map(this::toDomain);
    }

    @Override
    public int failStaleBlogAudio(LocalDateTime cutoff) {
        return convMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<DemoNoteConversationEntity>()
                .eq(DemoNoteConversationEntity::getBlogAudioStatus, "PROCESSING")
                .lt(DemoNoteConversationEntity::getUpdatedAt, cutoff)
                .set(DemoNoteConversationEntity::getBlogAudioStatus, "FAILED")
                .set(DemoNoteConversationEntity::getBlogAudioJson, null));
    }

    @Override
    public List<Long> findConversationIdsWithLocalBlogAudio() {
        return convMapper.selectList(new LambdaQueryWrapper<DemoNoteConversationEntity>()
                        .select(DemoNoteConversationEntity::getId)
                        .like(DemoNoteConversationEntity::getBlogAudioJson, "/v1/"))
                .stream()
                .map(DemoNoteConversationEntity::getId)
                .collect(Collectors.toList());
    }

    @Override
    public Optional<NoteConversation> findLatestDraft(String clerkUserId) {
        DemoNoteConversationEntity e = convMapper.selectOne(new LambdaQueryWrapper<DemoNoteConversationEntity>()
                .eq(DemoNoteConversationEntity::getClerkUserId, clerkUserId)
                .eq(DemoNoteConversationEntity::getStatus, "draft")
                .orderByDesc(DemoNoteConversationEntity::getId)
                .last("LIMIT 1"));
        return Optional.ofNullable(e).map(this::toDomain);
    }

    @Override
    public List<NoteConversation> listProcessedConversations(String clerkUserId, int limit) {
        return convMapper.selectList(new LambdaQueryWrapper<DemoNoteConversationEntity>()
                        .eq(DemoNoteConversationEntity::getClerkUserId, clerkUserId)
                        .ne(DemoNoteConversationEntity::getStatus, "draft")
                        .orderByDesc(DemoNoteConversationEntity::getUpdatedAt)
                        .last("LIMIT " + limit))
                .stream().map(this::toDomain).collect(Collectors.toList());
    }

    private DemoNoteConversationEntity toEntity(NoteConversation c) {
        DemoNoteConversationEntity e = new DemoNoteConversationEntity();
        e.setId(c.getId());
        e.setClerkUserId(c.getClerkUserId());
        e.setVerlaConversationId(c.getVerlaConversationId());
        e.setTitle(c.getTitle());
        e.setSourceType(c.getSourceType());
        e.setAttachmentObjectId(c.getAttachmentObjectId());
        e.setAttachmentFilename(c.getAttachmentFilename());
        e.setYoutubeUrl(c.getYoutubeUrl());
        e.setInputText(c.getInputText());
        e.setCourseName(c.getCourseName());
        e.setLearningGoal(c.getLearningGoal());
        e.setExamReferencesJson(c.getExamReferencesJson());
        e.setOutputLanguage(c.getOutputLanguage());
        e.setNoteMd(c.getNoteMd());
        e.setNoteVersion(c.getNoteVersion());
        e.setPendingProposalJson(c.getPendingProposalJson());
        e.setMindmapJson(c.getMindmapJson());
        e.setBlogMd(c.getBlogMd());
        e.setStudyGuideMd(c.getStudyGuideMd());
        e.setQuizJson(c.getQuizJson());
        e.setQuizAttemptJson(c.getQuizAttemptJson());
        e.setInfographicUrl(c.getInfographicUrl());
        e.setInfographicStatus(c.getInfographicStatus());
        e.setInfographicStyle(c.getInfographicStyle());
        e.setFeatures(c.getFeatures());
        e.setBlogAudioStatus(c.getBlogAudioStatus());
        e.setBlogAudioJson(c.getBlogAudioJson());
        e.setBlogAudioSourceHash(c.getBlogAudioSourceHash());
        e.setStatus(c.getStatus());
        e.setCreatedAt(c.getCreatedAt());
        e.setUpdatedAt(c.getUpdatedAt());
        return e;
    }

    private DemoNoteMessageEntity toEntity(NoteMessage m) {
        DemoNoteMessageEntity e = new DemoNoteMessageEntity();
        e.setId(m.getId());
        e.setConversationId(m.getConversationId());
        e.setRole(m.getRole());
        e.setMsgType(m.getMsgType());
        e.setContentMd(m.getContentMd());
        e.setSeq(m.getSeq());
        e.setCreatedAt(m.getCreatedAt());
        return e;
    }

    private NoteMessage toDomain(DemoNoteMessageEntity e) {
        NoteMessage m = new NoteMessage();
        m.setId(e.getId());
        m.setConversationId(e.getConversationId());
        m.setRole(e.getRole());
        m.setMsgType(e.getMsgType());
        m.setContentMd(e.getContentMd());
        m.setSeq(e.getSeq());
        m.setCreatedAt(e.getCreatedAt());
        return m;
    }

    private NoteConversation toDomain(DemoNoteConversationEntity e) {
        NoteConversation c = new NoteConversation();
        c.setId(e.getId());
        c.setClerkUserId(e.getClerkUserId());
        c.setVerlaConversationId(e.getVerlaConversationId());
        c.setTitle(e.getTitle());
        c.setSourceType(e.getSourceType());
        c.setAttachmentObjectId(e.getAttachmentObjectId());
        c.setAttachmentFilename(e.getAttachmentFilename());
        c.setYoutubeUrl(e.getYoutubeUrl());
        c.setInputText(e.getInputText());
        c.setCourseName(e.getCourseName());
        c.setLearningGoal(e.getLearningGoal());
        c.setExamReferencesJson(e.getExamReferencesJson());
        c.setOutputLanguage(e.getOutputLanguage());
        c.setNoteMd(e.getNoteMd());
        c.setNoteVersion(e.getNoteVersion());
        c.setPendingProposalJson(e.getPendingProposalJson());
        c.setMindmapJson(e.getMindmapJson());
        c.setBlogMd(e.getBlogMd());
        c.setStudyGuideMd(e.getStudyGuideMd());
        c.setQuizJson(e.getQuizJson());
        c.setQuizAttemptJson(e.getQuizAttemptJson());
        c.setInfographicUrl(e.getInfographicUrl());
        c.setInfographicStatus(e.getInfographicStatus());
        c.setInfographicStyle(e.getInfographicStyle());
        c.setFeatures(e.getFeatures());
        c.setBlogAudioStatus(e.getBlogAudioStatus());
        c.setBlogAudioJson(e.getBlogAudioJson());
        c.setBlogAudioSourceHash(e.getBlogAudioSourceHash());
        c.setStatus(e.getStatus());
        c.setCreatedAt(e.getCreatedAt());
        c.setUpdatedAt(e.getUpdatedAt());
        return c;
    }
}
