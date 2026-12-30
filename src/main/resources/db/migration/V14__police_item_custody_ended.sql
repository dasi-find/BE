-- FALSE means that no end has been confirmed, including items imported before V14.
ALTER TABLE police_item
    ADD COLUMN custody_ended BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT ck_police_item_custody_ended CHECK (custody_ended IN (0, 1));
