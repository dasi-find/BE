-- An existing attachment does not imply permission to send it to the AI service.
ALTER TABLE search_card
    ADD COLUMN photo_analysis_consent BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT ck_search_card_photo_analysis_consent CHECK (photo_analysis_consent IN (0, 1));
