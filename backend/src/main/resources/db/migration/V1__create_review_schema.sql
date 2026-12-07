CREATE TABLE payment_transactions (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    reference VARCHAR(100) NOT NULL UNIQUE,
    sender_account VARCHAR(100) NOT NULL,
    recipient_account VARCHAR(100) NOT NULL,
    amount_xaf BIGINT NOT NULL CHECK (amount_xaf > 0),
    occurred_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX ix_transactions_sender_time
    ON payment_transactions (sender_account, occurred_at);

CREATE TABLE review_cases (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    sender_account VARCHAR(100) NOT NULL,
    rule_code VARCHAR(50) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'OPEN',
    opened_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_transfer_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE review_case_evidence (
    case_id BIGINT NOT NULL REFERENCES review_cases (id),
    transaction_id BIGINT NOT NULL REFERENCES payment_transactions (id),
    PRIMARY KEY (case_id, transaction_id)
);
