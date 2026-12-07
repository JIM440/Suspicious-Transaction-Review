ALTER TABLE review_cases
    ADD COLUMN supervisor_decided_by VARCHAR(100),
    ADD COLUMN supervisor_decision_reason VARCHAR(1000),
    ADD COLUMN supervisor_decided_at TIMESTAMPTZ;

CREATE TABLE review_supervisor_decisions (
    case_id BIGINT PRIMARY KEY REFERENCES review_cases(id),
    supervisor VARCHAR(100) NOT NULL,
    reason VARCHAR(1000) NOT NULL,
    submitted_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
