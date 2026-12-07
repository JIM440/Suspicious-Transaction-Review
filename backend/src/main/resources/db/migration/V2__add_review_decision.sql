ALTER TABLE review_cases
    ADD COLUMN decided_by VARCHAR(100),
    ADD COLUMN decision_reason VARCHAR(1000),
    ADD COLUMN decided_at TIMESTAMPTZ;
