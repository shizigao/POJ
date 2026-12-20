USE poj;
CREATE INDEX idx_submission_status_user_problem
    ON submission(status, user_id, problem_id);
