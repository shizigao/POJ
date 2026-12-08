USE poj;

CREATE TABLE submission (
                            id BIGINT NOT NULL AUTO_INCREMENT,
                            problem_id BIGINT NOT NULL,
                            user_id BIGINT NOT NULL,
                            language VARCHAR(16) NOT NULL,
                            source_code MEDIUMTEXT NOT NULL,
                            status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
                            created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                            PRIMARY KEY (id),
                            KEY idx_submission_user_id_id (user_id, id),
                            KEY idx_submission_problem_id (problem_id),
                            CONSTRAINT fk_submission_user FOREIGN KEY (user_id) REFERENCES `user` (id),
                            CONSTRAINT fk_submission_problem FOREIGN KEY (problem_id) REFERENCES problem (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
