package com.persimmon.pojbackend.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface JudgeOutboxMapper {
    @Insert("INSERT INTO judge_outbox (submission_id) VALUES (#{id})")
    int enqueue(@Param("id") long id);

    // 读一个候选 ID。两个 Core 同时读到相同 ID 是允许的。
    @Select("""
            SELECT submission_id FROM judge_outbox
            WHERE state IN ('PENDING', 'SENDING')
              AND next_attempt_at <= CURRENT_TIMESTAMP(3)
            ORDER BY next_attempt_at, submission_id
            LIMIT 1
            """)
    Long nextDueId();

    // 再次检查到期条件。成功更新一行的发送者才拥有本轮租约。
    @Update("""
            UPDATE judge_outbox
            SET state = 'SENDING', attempts = attempts + 1,
                lease_token = #{token},
                next_attempt_at = TIMESTAMPADD(SECOND, 30, CURRENT_TIMESTAMP(3))
            WHERE submission_id = #{id}
              AND state IN ('PENDING', 'SENDING')
              AND next_attempt_at <= CURRENT_TIMESTAMP(3)
            """)
    int acquire(@Param("id") long id, @Param("token") String token);

    @Update("""
            UPDATE judge_outbox
            SET state = 'SENT', sent_at = CURRENT_TIMESTAMP(3),
                lease_token = NULL, last_error = NULL
            WHERE submission_id = #{id} AND state = 'SENDING' AND lease_token = #{token}
            """)
    int markSent(@Param("id") long id, @Param("token") String token);

    // 第 1、2、3 次失败分别等 2、4、8 秒，最高 60 秒。时间统一由 MySQL 计算。
    @Update("""
            UPDATE judge_outbox
            SET state = 'PENDING', lease_token = NULL, last_error = #{reason},
                next_attempt_at = TIMESTAMPADD(SECOND,
                    CAST(LEAST(60, POW(2, LEAST(attempts, 6))) AS SIGNED),
                    CURRENT_TIMESTAMP(3))
            WHERE submission_id = #{id} AND state = 'SENDING' AND lease_token = #{token}
            """)
    int retryLater(@Param("id") long id, @Param("token") String token,
                   @Param("reason") String reason);
}
