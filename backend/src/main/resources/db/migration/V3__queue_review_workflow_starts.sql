CREATE TABLE review_workflow_starts (
    case_id BIGINT PRIMARY KEY REFERENCES review_cases(id),
    requested_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    process_instance_key BIGINT UNIQUE,
    dispatched_at TIMESTAMPTZ,
    CHECK ((process_instance_key IS NULL) = (dispatched_at IS NULL))
);

CREATE FUNCTION queue_review_workflow_start()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    INSERT INTO review_workflow_starts (case_id) VALUES (NEW.id);
    RETURN NEW;
END;
$$;

CREATE TRIGGER review_case_opened
AFTER INSERT ON review_cases
FOR EACH ROW
WHEN (NEW.status = 'OPEN')
EXECUTE FUNCTION queue_review_workflow_start();
