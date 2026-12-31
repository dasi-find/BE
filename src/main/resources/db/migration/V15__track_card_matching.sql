-- No history is available for completed tasks removed before this migration.
ALTER TABLE search_card
    ADD COLUMN initial_match_state VARCHAR(16) NULL,
    ADD COLUMN refresh_match_state VARCHAR(16) NULL,
    ADD CONSTRAINT ck_initial_match_state CHECK (initial_match_state IN ('QUEUED', 'RUNNING', 'FAILED', 'COMPLETED')),
    ADD CONSTRAINT ck_refresh_match_state CHECK (refresh_match_state IN ('QUEUED', 'RUNNING', 'FAILED', 'COMPLETED'));

UPDATE search_card c
SET initial_match_state = 'QUEUED'
WHERE EXISTS (SELECT 1 FROM matching_task t WHERE t.search_card_id = c.id AND t.analysis_id = c.analysis_id);
