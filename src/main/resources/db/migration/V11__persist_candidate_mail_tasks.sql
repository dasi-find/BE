CREATE TABLE candidate_mail_task (
    id BIGINT NOT NULL AUTO_INCREMENT,
    search_card_id BIGINT NOT NULL,
    analysis_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_candidate_mail_card FOREIGN KEY (search_card_id) REFERENCES search_card (id) ON DELETE CASCADE,
    CONSTRAINT ck_candidate_mail_status CHECK (status IN ('PENDING', 'SENDING', 'SENT', 'SKIPPED', 'FAILED', 'UNCERTAIN')),
    INDEX idx_candidate_mail_pending (status, id),
    INDEX idx_candidate_mail_stale (status, updated_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE candidate_mail_entry (
    task_id BIGINT NOT NULL,
    notification_id BIGINT NOT NULL,
    candidate_id BIGINT NOT NULL,
    police_item_version BIGINT NOT NULL,
    PRIMARY KEY (task_id, notification_id),
    CONSTRAINT uk_candidate_mail_notice UNIQUE (notification_id),
    CONSTRAINT fk_candidate_mail_task FOREIGN KEY (task_id) REFERENCES candidate_mail_task (id) ON DELETE CASCADE,
    CONSTRAINT fk_candidate_mail_notification FOREIGN KEY (notification_id) REFERENCES notification (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
