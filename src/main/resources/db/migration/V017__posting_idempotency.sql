ALTER TABLE publications
    ADD COLUMN create_idempotency_key uuid,
    ADD COLUMN create_revision integer;
