package com.staruth.banking.review;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import org.springframework.web.bind.annotation.PathVariable;

@RestController
@RequestMapping("/api")
public class ReviewController {

    private static final String RULE_CODE = "RAPID_TRANSFER_BURST";
    private static final int TRANSFER_THRESHOLD = 5;
    private static final int WINDOW_SECONDS = 60;

    private final JdbcTemplate jdbc;

    public ReviewController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostMapping("/transactions")
    @Transactional
    public ResponseEntity<SubmissionResult> submit(@Valid @RequestBody Transfer transfer) {
        // Serialize submissions for the same sender until this transaction commits.
        jdbc.queryForList(
                "SELECT pg_advisory_xact_lock(hashtext(?))",
                transfer.senderAccount());

        List<Long> insertedIds = jdbc.queryForList("""
                INSERT INTO payment_transactions
                    (reference, sender_account, recipient_account, amount_xaf, occurred_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (reference) DO NOTHING
                RETURNING id
                """, Long.class, transfer.reference(), transfer.senderAccount(),
                transfer.recipientAccount(), transfer.amountXaf(), transfer.occurredAt());

        if (insertedIds.isEmpty()) {
            Long existingId = jdbc.queryForObject("""
                    SELECT id
                    FROM payment_transactions
                    WHERE reference = ?
                    """, Long.class, transfer.reference());

            boolean sameTransfer = Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (
                        SELECT 1 FROM payment_transactions
                        WHERE id = ? AND sender_account = ? AND recipient_account = ?
                          AND amount_xaf = ? AND occurred_at = ?
                    )
                    """, Boolean.class, existingId, transfer.senderAccount(),
                    transfer.recipientAccount(), transfer.amountXaf(), transfer.occurredAt()));

            if (!sameTransfer) {
                throw new ResponseStatusException(
                        HttpStatus.CONFLICT, "Reference already belongs to a different transfer");
            }

            return ResponseEntity.ok(new SubmissionResult(existingId, true));
        }

        long transactionId = insertedIds.getFirst();
        OffsetDateTime occurredAt = transfer.occurredAt();
        boolean arrivedOutOfOrder = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM payment_transactions
                    WHERE sender_account = ? AND occurred_at > ?
                )
                """, Boolean.class, transfer.senderAccount(), occurredAt));

        if (arrivedOutOfOrder) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Submit new transfers in time order for each sender");
        }

        updateBurstCase(transfer.senderAccount(), occurredAt, transactionId);

        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new SubmissionResult(transactionId, false));
    }

    private void updateBurstCase(String sender, OffsetDateTime occurredAt, long transactionId) {
        OffsetDateTime windowStart = occurredAt.minusSeconds(WINDOW_SECONDS);

        List<Long> recentIds = jdbc.queryForList("""
                SELECT id FROM payment_transactions
                WHERE sender_account = ? AND occurred_at BETWEEN ? AND ?
                ORDER BY occurred_at, id
                """, Long.class, sender, windowStart, occurredAt);

        if (recentIds.size() < TRANSFER_THRESHOLD) {
            return;
        }

        List<Long> openCaseIds = jdbc.queryForList("""
                SELECT id FROM review_cases
                WHERE sender_account = ? AND rule_code = ? AND status = 'OPEN'
                  AND last_transfer_at BETWEEN ? AND ?
                ORDER BY last_transfer_at DESC, id DESC
                LIMIT 1
                """, Long.class, sender, RULE_CODE, windowStart, occurredAt);

        if (openCaseIds.isEmpty()) {
            Long caseId = jdbc.queryForObject("""
                    INSERT INTO review_cases (sender_account, rule_code, last_transfer_at)
                    VALUES (?, ?, ?)
                    RETURNING id
                    """, Long.class, sender, RULE_CODE, occurredAt);

            for (Long evidenceId : recentIds) {
                addEvidence(caseId, evidenceId);
            }
            return;
        }

        long caseId = openCaseIds.getFirst();
        addEvidence(caseId, transactionId);
        jdbc.update("UPDATE review_cases SET last_transfer_at = ? WHERE id = ?",
                occurredAt, caseId);
    }

    private void addEvidence(long caseId, long transactionId) {
        jdbc.update("""
                INSERT INTO review_case_evidence (case_id, transaction_id)
                VALUES (?, ?)
                """, caseId, transactionId);
    }

    @GetMapping("/review-cases")
    public List<Map<String, Object>> listCases() {
        return jdbc.queryForList("""
                SELECT c.id, c.sender_account, c.rule_code, c.status, c.opened_at,
                       COUNT(e.transaction_id) AS evidence_count,
                       COALESCE(SUM(t.amount_xaf), 0) AS total_amount_xaf
                FROM review_cases c
                LEFT JOIN review_case_evidence e ON e.case_id = c.id
                LEFT JOIN payment_transactions t ON t.id = e.transaction_id
                GROUP BY c.id
                ORDER BY c.opened_at DESC, c.id DESC
                """);
    }

@GetMapping("/review-cases/{id}")
@Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
public Map<String, Object> getCase(@PathVariable("id") long id) {
    var cases = jdbc.queryForList("""
            SELECT id, sender_account, rule_code, status, opened_at, last_transfer_at,
                   decided_by, decision_reason, decided_at,
                   supervisor_decided_by, supervisor_decision_reason, supervisor_decided_at
            FROM review_cases
            WHERE id = ?
            """, id);

    if (cases.isEmpty()) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Review case not found");
    }

    var evidence = jdbc.queryForList("""
            SELECT t.id, t.reference, t.sender_account, t.recipient_account,
                   t.amount_xaf, t.occurred_at
            FROM review_case_evidence e
            JOIN payment_transactions t ON t.id = e.transaction_id
            WHERE e.case_id = ?
            ORDER BY t.occurred_at, t.id
            """, id);

    return Map.of("reviewCase", cases.getFirst(), "evidence", evidence);
}

    public record Transfer(
            @NotBlank @Size(max = 100) String reference,
            @NotBlank @Size(max = 100) String senderAccount,
            @NotBlank @Size(max = 100) String recipientAccount,
            @NotNull @Positive Long amountXaf,
            @NotNull OffsetDateTime occurredAt) {}

    public record SubmissionResult(long transactionId, boolean duplicate) {}

    @PostMapping("/review-cases/{id}/decision")
    @Transactional
    public ResponseEntity<Map<String, Object>> recordDecision(
            @PathVariable("id") long id,
            @Valid @RequestBody ReviewDecision decision) {

        var senders = jdbc.queryForList("""
                SELECT sender_account FROM review_cases WHERE id = ?
                """, String.class, id);

        if (senders.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Review case not found");
        }

        jdbc.queryForList(
                "SELECT pg_advisory_xact_lock(hashtext(?))",
                senders.getFirst());

        boolean workflowManaged = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM review_workflow_starts WHERE case_id = ?)
                """, Boolean.class, id));

        if (workflowManaged) {
            if (decision.outcome() != ReviewOutcome.CLOSED) {
                throw new ResponseStatusException(
                        HttpStatus.CONFLICT, "Workflow-linked analyst decisions currently support CLOSED");
            }

            int queued = jdbc.update("""
                    INSERT INTO review_analyst_decisions (case_id, analyst, reason)
                    SELECT id, ?, ? FROM review_cases WHERE id = ? AND status = 'OPEN'
                    ON CONFLICT (case_id) DO NOTHING
                    """, decision.analyst().trim(), decision.reason().trim(), id);

            if (queued == 0) {
                throw new ResponseStatusException(
                        HttpStatus.CONFLICT, "The case is no longer open or already has a decision request");
            }

            return ResponseEntity.accepted().body(Map.of("id", id, "status", "PENDING"));
        }

        var updated = jdbc.queryForList("""
                UPDATE review_cases
                SET status = ?, decided_by = ?, decision_reason = ?,
                    decided_at = clock_timestamp()
                WHERE id = ? AND status = 'OPEN'
                RETURNING id, status, decided_by, decision_reason, decided_at
                """, decision.outcome().name(), decision.analyst().trim(),
                decision.reason().trim(), id);

        if (updated.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Only open cases can receive a decision");
        }

        return ResponseEntity.ok(updated.getFirst());
    }

    @PostMapping("/review-cases/{id}/supervisor-decision")
    @Transactional
    public ResponseEntity<Map<String, Object>> recordSupervisorDecision(
            @PathVariable("id") long id,
            @Valid @RequestBody SupervisorDecision decision) {
        var senders = jdbc.queryForList(
                "SELECT sender_account FROM review_cases WHERE id = ?", String.class, id);

        if (senders.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Review case not found");
        }

        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtext(?))", senders.getFirst());

        int queued = jdbc.update("""
                INSERT INTO review_supervisor_decisions (case_id, supervisor, reason)
                SELECT c.id, ?, ?
                FROM review_cases c
                JOIN review_workflow_starts s ON s.case_id = c.id
                WHERE c.id = ? AND c.status = 'ESCALATED'
                  AND c.decided_by = 'Camunda workflow'
                  AND s.process_instance_key IS NOT NULL
                ON CONFLICT (case_id) DO NOTHING
                """, decision.supervisor().trim(), decision.reason().trim(), id);

        if (queued == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Case must have a workflow deadline escalation and no existing supervisor decision");
        }

        return ResponseEntity.accepted().body(Map.of("id", id, "status", "PENDING"));
    }

    public record SupervisorDecision(
            @NotBlank @Size(max = 100) String supervisor,
            @NotBlank @Size(max = 1000) String reason) {}

    public enum ReviewOutcome {
        CLOSED,
        ESCALATED
    }

    public record ReviewDecision(
            @NotNull ReviewOutcome outcome,
            @NotBlank @Size(max = 100) String analyst,
            @NotBlank @Size(max = 1000) String reason) {}
}