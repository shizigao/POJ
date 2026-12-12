package com.persimmon.pojbackend.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.persimmon.pojbackend.entity.Submission;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 提交表的 MyBatis 访问接口，提供常规增删查改和判题状态更新。
 * 领取、完成和恢复时间由 MySQL 记录，编译执行期间无需保持数据库事务。
 */
@Mapper
public interface SubmissionMapper extends BaseMapper<Submission> {

//    /**
//     * 查找 ID 最小的待判题提交，供 Worker 下一步尝试领取。
//     * 无参数。例如有 ID 为 12 和 15 的两条 PENDING 提交，返回 12。
//     *
//     * @return 候选提交 ID，队列为空时为 null
//     */
//    @Select("""
//            SELECT id FROM submission
//            WHERE status = 'PENDING'
//            ORDER BY id
//            LIMIT 1
//            """)
//    Long nextPendingId();
//
//    /**
//     * 仅在提交仍为 PENDING 时原子地改为 RUNNING，并记录开始时间。
//     * 例如 {@code claim(12)} 首次领取成功返回 1，随后再次领取同一条返回 0。
//     *
//     * @param id 候选提交 ID
//     * @return 受影响的行数，1 表示领取成功，0 表示记录不存在或状态已改变
//     */
//    @Update("""
//            UPDATE submission
//            SET status = 'RUNNING', judge_started_at = CURRENT_TIMESTAMP(3)
//            WHERE id = #{id} AND status = 'PENDING'
//            """)
//    int claim(@Param("id") long id);
//
//    /**
//     * 写入仍为 RUNNING 的提交的判题终态和结束时间。
//     * 例如 {@code finish(12, "WA")} 更新一条正在判题的记录后返回 1。
//     *
//     * @param id 已领取的提交 ID
//     * @param status 判题结果枚举的名称，如 AC 或 WA
//     * @return 受影响的行数，1 表示写回成功，0 表示记录不存在或已离开 RUNNING
//     */
//    @Update("""
//            UPDATE submission
//            SET status = #{status}, judge_finished_at = CURRENT_TIMESTAMP(3)
//            WHERE id = #{id} AND status = 'RUNNING'
//            """)
//    int finish(@Param("id") long id, @Param("status") String status);

    /**
     * 把开始判题已超过 20 分钟且仍为 RUNNING 的提交结算为 SYSTEM_ERROR。
     * 该阈值针对整份任务，用于收尾异常退出遗留的记录。
     * 无参数。例如有且仅有一条 25 分钟前领取的 RUNNING 提交时，将它结算后返回 1。
     *
     * @return 本次结算的提交数
     */
    @Update("""
        UPDATE submission
        SET status = 'SYSTEM_ERROR',
            judge_finished_at = CURRENT_TIMESTAMP(3),
            judge_claim_token = NULL
        WHERE status = 'RUNNING'
          AND judge_started_at < CURRENT_TIMESTAMP(3) - INTERVAL 20 MINUTE
        """)
    int recoverExpired();



    @Select("""
        SELECT id
        FROM submission
        WHERE status = 'PENDING'
        ORDER BY id
        LIMIT 1
        FOR UPDATE SKIP LOCKED
        """)
    Long nextPendingIdForUpdate();

    @Update("""
        UPDATE submission
        SET status = 'RUNNING',
            judge_started_at = CURRENT_TIMESTAMP(3),
            judge_finished_at = NULL,
            judge_claim_token = #{claimToken}
        WHERE id = #{id} AND status = 'PENDING'
        """)
    int claimForWorker(@Param("id") long id, @Param("claimToken") String claimToken);

    @Update("""
        UPDATE submission
        SET status = #{status}, judge_finished_at = CURRENT_TIMESTAMP(3)
        WHERE id = #{id}
          AND status = 'RUNNING'
          AND judge_claim_token = #{claimToken}
          AND judge_started_at >= CURRENT_TIMESTAMP(3) - INTERVAL 20 MINUTE
        """)
    int finishWorkerClaim(@Param("id") long id,
                          @Param("claimToken") String claimToken,
                          @Param("status") String status);

}
