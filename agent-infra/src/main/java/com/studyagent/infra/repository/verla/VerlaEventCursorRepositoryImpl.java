package com.studyagent.infra.repository.verla;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.studyagent.infra.entity.verla.VerlaEventCursorEntity;
import com.studyagent.infra.mapper.verla.VerlaEventCursorMapper;
import com.studyagent.service.domain.verla.VerlaEventCursor;
import com.studyagent.service.domain.verla.repo.VerlaEventCursorRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;

@Repository
public class VerlaEventCursorRepositoryImpl
        extends ServiceImpl<VerlaEventCursorMapper, VerlaEventCursorEntity>
        implements VerlaEventCursorRepository {

    @Override
    public VerlaEventCursor lockOrInit(Long sessionId, Long conversationId, Long turnId) {
        baseMapper.ensureCursor(sessionId, conversationId, turnId);
        return toDomain(baseMapper.selectForUpdate(sessionId));
    }

    @Override
    public VerlaEventCursor findById(Long sessionId) {
        return toDomain(this.getById(sessionId));
    }

    @Override
    public int advance(Long sessionId, Long newNextExpected, Long newLastProcessed) {
        return this.baseMapper.advance(sessionId, newNextExpected, newLastProcessed, LocalDateTime.now());
    }

    private VerlaEventCursor toDomain(VerlaEventCursorEntity e) {
        if (e == null) {
            return null;
        }
        return VerlaEventCursor.builder()
                .sessionId(e.getSessionId())
                .conversationId(e.getConversationId())
                .turnId(e.getTurnId())
                .nextExpectedSeq(e.getNextExpectedSeq())
                .lastProcessedSeq(e.getLastProcessedSeq())
                .updatedAt(e.getUpdatedAt())
                .build();
    }
}
