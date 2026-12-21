package com.studyagent.infra.mapper.verla;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.studyagent.infra.entity.verla.VerlaEventCursorEntity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

public interface VerlaEventCursorMapper extends BaseMapper<VerlaEventCursorEntity> {

    // Acquire the row via upsert. Locking a missing key first can deadlock inserts in the same gap.
    @Update("INSERT INTO verla_event_cursor "
            + "(session_id, conversation_id, turn_id, next_expected_seq, last_processed_seq, updated_at) "
            + "VALUES (#{sessionId}, #{cid}, #{tid}, 1, 0, NOW()) "
            + "ON DUPLICATE KEY UPDATE session_id = session_id")
    void ensureCursor(@Param("sessionId") Long sessionId, @Param("cid") Long conversationId, @Param("tid") Long turnId);

    @Select("SELECT * FROM verla_event_cursor WHERE session_id = #{sessionId} FOR UPDATE")
    VerlaEventCursorEntity selectForUpdate(@Param("sessionId") Long sessionId);

    @Update("UPDATE verla_event_cursor SET next_expected_seq = #{nextExpected}, "
            + "last_processed_seq = #{lastProcessed}, updated_at = #{ts} "
            + "WHERE session_id = #{sessionId}")
    int advance(@Param("sessionId") Long sessionId,
                @Param("nextExpected") Long nextExpected,
                @Param("lastProcessed") Long lastProcessed,
                @Param("ts") LocalDateTime ts);
}
