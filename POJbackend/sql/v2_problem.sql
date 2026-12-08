USE poj;

CREATE TABLE problem (
                         id BIGINT NOT NULL AUTO_INCREMENT,
                         title VARCHAR(120) NOT NULL,
                         statement TEXT NOT NULL,
                         input_description TEXT NOT NULL,
                         output_description TEXT NOT NULL,
                         time_limit_ms INT NOT NULL,
                         memory_limit_mb INT NOT NULL,
                         status VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
                         created_by BIGINT NOT NULL,
                         created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                         updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                         PRIMARY KEY (id),
                         KEY idx_problem_status_id (status, id),
                         KEY idx_problem_created_by (created_by),
                         CONSTRAINT fk_problem_created_by FOREIGN KEY (created_by) REFERENCES `user` (id),
                         CONSTRAINT chk_problem_status CHECK (status IN ('DRAFT', 'PUBLISHED')),
                         CONSTRAINT chk_problem_time_limit CHECK (time_limit_ms BETWEEN 100 AND 10000),
                         CONSTRAINT chk_problem_memory_limit CHECK (memory_limit_mb BETWEEN 16 AND 1024)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE problem_test_case (
                                   id BIGINT NOT NULL AUTO_INCREMENT,
                                   problem_id BIGINT NOT NULL,
                                   case_no INT NOT NULL,
                                   is_sample TINYINT NOT NULL,
                                   input_data MEDIUMTEXT NOT NULL,
                                   expected_output MEDIUMTEXT NOT NULL,
                                   PRIMARY KEY (id),
                                   UNIQUE KEY uk_problem_case_no (problem_id, case_no),
                                   CONSTRAINT fk_test_case_problem FOREIGN KEY (problem_id) REFERENCES problem (id),
                                   CONSTRAINT chk_test_case_no CHECK (case_no > 0),
                                   CONSTRAINT chk_test_case_sample CHECK (is_sample IN (0, 1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
