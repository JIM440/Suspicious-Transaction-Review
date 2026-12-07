CREATE TABLE review_analyst_decisions (
    case_id BIGINT PRIMARY KEY REFERENCES review_cases(id),
    analyst VARCHAR(100) NOT NULL,
    reason VARCHAR(1000) NOT NULL,
    submitted_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
