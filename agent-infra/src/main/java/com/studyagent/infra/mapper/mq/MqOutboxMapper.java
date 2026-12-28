package com.studyagent.infra.mapper.mq;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.studyagent.infra.entity.mq.MqOutboxEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * MQ 事务发件箱 Mapper 接口
 */
@Mapper
public interface MqOutboxMapper extends BaseMapper<MqOutboxEntity> {
    @Update("UPDATE mq_outbox SET status=2, lease_until=NULL, error_message='Cancelled before publish' "
            + "WHERE id=#{id} AND status IN (0,3) AND delivery_uncertain=0")
    int revokeUnpublished(@Param("id") Long id);
}
