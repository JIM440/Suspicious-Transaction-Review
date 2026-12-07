package com.staruth.banking.review;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class ReviewWorkflowDispatcher {

    private static final Logger log =
            LoggerFactory.getLogger(ReviewWorkflowDispatcher.class);

    private final JdbcTemplate jdbc;
    private final RestClient camunda;
    private final TransactionTemplate transactions;

    public ReviewWorkflowDispatcher(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            @Value("${review.camunda.base-url:http://127.0.0.1:8088/v2}") String baseUrl) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        var httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        var requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(10));
        this.camunda = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .build();
    }

    @Scheduled(initialDelay = 3000, fixedDelay = 5000)
    public void dispatchNext() {
        var claimed = jdbc.queryForList("""
                WITH next_request AS (
                    SELECT s.case_id
                    FROM review_workflow_starts s
                    JOIN review_cases c ON c.id = s.case_id
                    WHERE s.dispatch_started_at IS NULL
                      AND s.dispatched_at IS NULL
                      AND c.status = 'OPEN'
                    ORDER BY s.requested_at, s.case_id
                    LIMIT 1
                    FOR UPDATE OF s SKIP LOCKED
                )
                UPDATE review_workflow_starts s
                SET dispatch_started_at = clock_timestamp()
                FROM next_request
                WHERE s.case_id = next_request.case_id
                RETURNING s.case_id
                """, Long.class);

        if (claimed.isEmpty()) {
            return;
        }

        long caseId = claimed.getFirst();
        String businessId = "transaction-review-" + caseId;

        try {
            var response = camunda.post()
                    .uri("/process-instances")
                    .body(Map.of(
                            "processDefinitionId", "suspicious-transaction-review",
                            "businessId", businessId,
                            "variables", Map.of("caseId", caseId)))
                    .retrieve()
                    .body(ProcessStart.class);

            if (response == null || response.processInstanceKey() == null) {
                throw new IllegalStateException("Camunda returned no process instance key");
            }

            long instanceKey = Long.parseLong(response.processInstanceKey());
            int updated = jdbc.update("""
                    UPDATE review_workflow_starts
                    SET process_instance_key = ?, dispatched_at = clock_timestamp()
                    WHERE case_id = ? AND dispatched_at IS NULL
                    """, instanceKey, caseId);

            if (updated != 1) {
                throw new IllegalStateException("Could not save the process instance key");
            }

            log.info("Started review workflow for case {} with instance {}", caseId, instanceKey);
        } catch (RuntimeException exception) {
            log.error("Workflow start for case {} needs reconciliation. Search Camunda for business ID {}.",
                    caseId, businessId, exception);
        }
    }

    @Scheduled(initialDelay = 5000, fixedDelay = 5000)
    public void syncOverdueCases() {
        var openCases = jdbc.query("""
                SELECT c.id, c.sender_account, s.process_instance_key
                FROM review_cases c
                JOIN review_workflow_starts s ON s.case_id = c.id
                WHERE c.status = 'OPEN' AND s.dispatched_at IS NOT NULL
                ORDER BY c.id
                """, (row, index) -> new WorkflowCase(
                        row.getLong("id"),
                        row.getString("sender_account"),
                        row.getLong("process_instance_key")));

        for (var reviewCase : openCases) {
            try {
                var result = camunda.post()
                        .uri("/user-tasks/search")
                        .body(Map.of("filter", Map.of(
                                "processInstanceKey", Long.toString(reviewCase.instanceKey()),
                                "elementId", "supervisor_review")))
                        .retrieve()
                        .body(UserTaskSearch.class);

                if (result == null || result.items() == null || result.items().isEmpty()) {
                    continue;
                }

                transactions.executeWithoutResult(transaction -> {
                    jdbc.queryForList(
                            "SELECT pg_advisory_xact_lock(hashtext(?))",
                            reviewCase.senderAccount());

                    int updated = jdbc.update("""
                            UPDATE review_cases
                            SET status = 'ESCALATED',
                                decided_by = 'Camunda workflow',
                                decision_reason = 'The analyst review deadline expired. The case was routed to a supervisor.',
                                decided_at = clock_timestamp()
                            WHERE id = ? AND status = 'OPEN'
                            """, reviewCase.id());

                    if (updated == 1) {
                        log.info("Recorded deadline escalation for case {}", reviewCase.id());
                    }
                });
            } catch (RuntimeException exception) {
                log.warn("Could not synchronize the workflow for case {}",
                        reviewCase.id(), exception);
            }
        }
    }

    @Scheduled(initialDelay = 4000, fixedDelay = 3000)
    public void applyReviewDecisions() {
        var pending = jdbc.query("""
                SELECT c.id, d.analyst AS reviewer, d.reason, c.sender_account,
                       s.process_instance_key, 'analyst_review' AS element_id
                FROM review_analyst_decisions d
                JOIN review_cases c ON c.id = d.case_id
                JOIN review_workflow_starts s ON s.case_id = c.id
                WHERE c.status = 'OPEN' AND s.process_instance_key IS NOT NULL
                UNION ALL
                SELECT c.id, d.supervisor, d.reason, c.sender_account,
                       s.process_instance_key, 'supervisor_review'
                FROM review_supervisor_decisions d
                JOIN review_cases c ON c.id = d.case_id
                JOIN review_workflow_starts s ON s.case_id = c.id
                WHERE c.status = 'ESCALATED' AND s.process_instance_key IS NOT NULL
                ORDER BY id
                """, (row, index) -> new PendingDecision(
                        row.getLong("id"), row.getString("reviewer"),
                        row.getString("reason"), row.getString("sender_account"),
                        row.getLong("process_instance_key"), row.getString("element_id")));

        for (var decision : pending) {
            try {
                var result = camunda.post()
                        .uri("/user-tasks/search")
                        .body(Map.of("filter", Map.of(
                                "processInstanceKey", Long.toString(decision.instanceKey()),
                                "elementId", decision.elementId())))
                        .retrieve()
                        .body(UserTaskSearch.class);

                if (result == null || result.items() == null) {
                    continue;
                }

                var task = result.items().stream()
                        .filter(item -> decision.elementId().equals(item.elementId()))
                        .findFirst()
                        .orElse(null);
                if (task == null) {
                    continue;
                }

                if ("CREATED".equals(task.state())) {
                    camunda.post()
                            .uri("/user-tasks/{key}/completion", task.userTaskKey())
                            .body(Map.of("variables", Map.of(
                                    "outcome", "CLOSED",
                                    "reviewer", decision.reviewer(),
                                    "reason", decision.reason())))
                            .retrieve()
                            .toBodilessEntity();
                } else if ("COMPLETED".equals(task.state())) {
                    saveCompletedDecision(decision);
                }
            } catch (RuntimeException exception) {
                log.warn("Could not apply decision for case {}", decision.caseId(), exception);
            }
        }
    }

    private void saveCompletedDecision(PendingDecision decision) {
        transactions.executeWithoutResult(transaction -> {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtext(?))",
                    decision.senderAccount());

            String update = "supervisor_review".equals(decision.elementId()) ? """
                    UPDATE review_cases
                    SET status = 'CLOSED', supervisor_decided_by = ?,
                        supervisor_decision_reason = ?, supervisor_decided_at = clock_timestamp()
                    WHERE id = ? AND status = 'ESCALATED' AND decided_by = 'Camunda workflow'
                    """ : """
                    UPDATE review_cases
                    SET status = 'CLOSED', decided_by = ?, decision_reason = ?,
                        decided_at = clock_timestamp()
                    WHERE id = ? AND status = 'OPEN'
                    """;

            jdbc.update(update, decision.reviewer(), decision.reason(), decision.caseId());
        });
    }

    private record PendingDecision(long caseId, String reviewer, String reason,
            String senderAccount, long instanceKey, String elementId) {}

    private record WorkflowCase(long id, String senderAccount, long instanceKey) {}

    public record UserTaskSearch(List<UserTask> items) {}

    public record UserTask(String elementId, String state, String userTaskKey) {}

    public record ProcessStart(String processInstanceKey) {}
}
