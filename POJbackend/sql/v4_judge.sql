USE poj;

-- 领取、完成和超时恢复都用数据库时钟记录判题时间，精度为毫秒。
-- 旧提交和未领取的提交允许没有这两个时间点。
ALTER TABLE submission
    ADD COLUMN judge_started_at DATETIME(3) NULL,
    ADD COLUMN judge_finished_at DATETIME(3) NULL,
    -- Worker 按 PENDING 状态和递增 ID 找出下一条候选记录。
    ADD KEY idx_submission_status_id (status, id),
    -- 按 RUNNING 状态和开始时间找出异常中断遗留的任务。
    ADD KEY idx_submission_status_started_at (status, judge_started_at);
