USE poj;

ALTER TABLE submission
    ADD COLUMN judge_claim_token CHAR(36)
        CHARACTER SET ascii COLLATE ascii_bin NULL
        AFTER judge_finished_at;
