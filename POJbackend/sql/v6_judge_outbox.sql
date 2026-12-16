USE poj;

CREATE TABLE IF NOT EXISTS judge_outbox (
                                            submission_id BIGINT NOT NULL,
                                            state VARCHAR(12) NOT NULL DEFAULT 'PENDING',
                                            attempts INT NOT NULL DEFAULT 0,
                                            next_attempt_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                                            lease_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
                                            last_error VARCHAR(120) NULL,
                                            created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                                            sent_at DATETIME(3) NULL,
                                            PRIMARY KEY (submission_id),
                                            KEY idx_judge_outbox_due (state, next_attempt_at, submission_id),
                                            CONSTRAINT fk_judge_outbox_submission
                                                FOREIGN KEY (submission_id) REFERENCES submission(id)
) ENGINE=InnoDB;

-- 一次性补齐旧版尚未判题的提交。已有记录保持原状态，可重复执行。
INSERT INTO judge_outbox (submission_id)
SELECT s.id
FROM submission s
         LEFT JOIN judge_outbox o ON o.submission_id = s.id
WHERE s.status = 'PENDING' AND o.submission_id IS NULL
ON DUPLICATE KEY UPDATE attempts = judge_outbox.attempts;
