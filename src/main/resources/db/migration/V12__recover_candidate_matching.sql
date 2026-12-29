CREATE TABLE matching_task (
    id BIGINT NOT NULL AUTO_INCREMENT,
    search_card_id BIGINT NULL,
    analysis_id BIGINT NULL,
    scan_since DATETIME(6) NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_matching_task_card FOREIGN KEY (search_card_id) REFERENCES search_card (id) ON DELETE CASCADE,
    CONSTRAINT ck_matching_task_input CHECK (
        (search_card_id IS NOT NULL AND analysis_id IS NOT NULL AND scan_since IS NULL)
        OR (search_card_id IS NULL AND analysis_id IS NULL AND scan_since IS NOT NULL)
    ),
    INDEX idx_matching_task_scan (scan_since, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Old assessments must not emit new alerts on upgrade.
ALTER TABLE candidate ADD COLUMN match_notice_pending BOOLEAN NOT NULL DEFAULT FALSE;
