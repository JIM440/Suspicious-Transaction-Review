# Suspicious Transaction Review

A Spring Boot, PostgreSQL, and Camunda 8 project that groups flagged mobile-money transfers into review cases, tracks the evidence, and routes overdue cases to a supervisor. The walkthrough uses fictional account holders and staff with amounts in XAF.

## Start locally

Prerequisites are Java 21, Docker Compose, and a running Camunda 8.9 gateway at `http://127.0.0.1:8088/v2`. The walkthrough assumes the local gateway is configured for unauthenticated requests.

From the repository root, start PostgreSQL and deploy the workflow.

```powershell
docker compose up -d --wait
Invoke-RestMethod 'http://127.0.0.1:8088/v2/topology' -TimeoutSec 10
$bpmn = (Resolve-Path '.\workflow\suspicious-transaction-review.bpmn').Path
curl.exe --fail-with-body -F "resources=@$bpmn" 'http://127.0.0.1:8088/v2/deployments'
Set-Location .\backend
.\mvnw.cmd spring-boot:run
```

Spring Boot starts on port `8085` and Flyway applies the database migrations. Keep the backend running and use a second PowerShell terminal for API requests.

## Review workflow

```mermaid
flowchart TD
    A[Transfer burst flagged] --> B[Case and start request saved]
    B --> C[Camunda analyst task]
    C -->|Decision accepted before deadline| D[Analyst closes case]
    C -->|Two-minute deadline expires| E[Supervisor task]
    E --> F[Supervisor closes case]
    F --> G[Escalation and closure visible in case detail]
```

## Recruiter walkthrough

1. Explain the detection rule. Five outgoing transfers within 60 seconds open a case. The case retains the linked transfers as evidence, and replaying the same transaction reference does not create another transfer.
2. Show the on-time path. In the verified run, Carine Njoya closed case 4 after matching five transfer receipts to supplier invoices. The API accepted the decision for processing, Camunda completed the analyst task, and PostgreSQL recorded the closure.
3. Show the overdue path. For case 3, Camunda canceled the analyst task, created a supervisor task, and the API showed the escalation. Marcel Fomum closed the case after second-level review. The case detail retained both the escalation and his final decision.
4. Explain the reliability choice. PostgreSQL stores workflow start requests and analyst or supervisor decisions before Spring Boot sends them to Camunda. Ambiguous workflow starts require reconciliation using the Camunda business ID before retrying.

### Inspect the verified local cases

The IDs below refer to the original verification database. A fresh database produces its own case IDs.

```powershell
$api = 'http://localhost:8085/api'
Invoke-RestMethod "$api/review-cases/4" | ConvertTo-Json -Depth 8
Invoke-RestMethod "$api/review-cases/3" | ConvertTo-Json -Depth 8
```

### Show how to reproduce both paths

- Submit five transfers to `POST /api/transactions` from a fresh sender, with unique references and timestamps 10 seconds apart. Find the case through `GET /api/review-cases`, then inspect its evidence through `GET /api/review-cases/{id}`.
- For the on-time path, submit `outcome: CLOSED`, `analyst: Carine Njoya`, and a reason to `POST /api/review-cases/{id}/decision` before the two-minute deadline. Expect `202 Accepted`, followed by `CLOSED` in case detail.
- For the overdue path, use a different sender and wait for `ESCALATED` to appear. Submit a supervisor name and reason to `POST /api/review-cases/{id}/supervisor-decision`. Expect `202 Accepted`, followed by `CLOSED` with the escalation and supervisor decision both visible.

## CV bullet

- Built a suspicious-transaction review backend with Java 21, Spring Boot, PostgreSQL, and Camunda 8, implementing transfer deduplication, evidence-linked cases, deadline escalation, and auditable analyst and supervisor decisions.

## Project scope

The API accepts reviewer names in request bodies for local testing. Reviewer authentication and role enforcement remain outside this implementation. Submit linked decisions through the review API so the worker can correctly attribute Camunda task completion.