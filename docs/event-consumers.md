# Event Consumers, Fraud Detection, Notification and Analytics — Week 6

This document describes the independent Kafka consumer groups and event reliability configuration across `core-banking-service`, `notification-service`, `fraud-detection-service`, and `analytics-service`.

## Topics and retention

`core-banking-service` owns and explicitly declares its published topics via `KafkaTopicConfiguration` (`app.kafka.topics`):

| Topic | Event Type | Producer | Default Partitions / Replicas | Default Retention |
|---|---|---|---|---|
| `core-banking.money-transferred.v1` | `MoneyTransferred` | `core-banking-service` (outbox, atomic with ledger commit) | 3 / 3 | `7d` (`retention.ms`) |
| `core-banking.transfer-failed.v1` | `TransferFailed` | `core-banking-service` (best-effort outbox append after ledger rollback; excludes `IDEMPOTENCY_CONFLICT`) | 3 / 3 | `7d` (`retention.ms`) |
| `core-banking.money-deposited.v1` | `MoneyDeposited` | `core-banking-service` | 3 / 3 | `7d` (`retention.ms`) |
| `core-banking.account-frozen.v1` | `AccountFrozen` | `core-banking-service` | 3 / 3 | `7d` (`retention.ms`) |
| `core-banking.transaction-reversed.v1` | `TransactionReversed` | `core-banking-service` | 3 / 3 | `7d` (`retention.ms`) |

## Independent consumer groups

Each consumer owns its own PostgreSQL database, Flyway migration, `inbox_events` deduplication table, Kafka consumer group, and Dead Letter Topic (DLT):

| Service | Consumer Group | Subscribed Topics | DLT Suffix | Local Tables |
|---|---|---|---|---|
| `notification-service` | `notification-service-group` | `core-banking.money-transferred.v1` | `.notification.dlt` | `inbox_events`, `notifications` |
| `fraud-detection-service` | `fraud-detection-service-group` | `core-banking.money-transferred.v1` | `.fraud.dlt` | `inbox_events`, `transfer_observations`, `fraud_alerts` |
| `analytics-service` | `analytics-service-group` | `core-banking.money-transferred.v1`, `core-banking.transfer-failed.v1` | `.analytics.dlt` | `inbox_events`, `transfer_metrics_hourly`, `transfer_failure_reasons_hourly` |

All three consumers configure:
- `auto-offset-reset: earliest` (a new group never skips retained events).
- `enable-auto-commit: false` and `listener.ack-mode: record` (offsets commit per record after the local DB transaction commits).
- `DefaultErrorHandler` with `ExponentialBackOffWithMaxRetries` (`maxRetries=3`, `initialBackoff=500ms`, `multiplier=2.0`, `maxBackoff=10s`) and `DeadLetterPublishingRecoverer` routing exhausted/poison-pill records (`IllegalArgumentException`, `JacksonException`) to the service's own DLT.

## Fraud detection rules (`fraud-detection-service`)

Configured under `app.fraud` (`FraudDetectionProperties`), evaluated transactionally with `inbox_events` deduplication:
1. **`HIGH_AMOUNT`** (`HIGH`): transfer amount meets or exceeds currency threshold (`50,000,000 VND` / `2,000 USD`).
2. **`HIGH_VELOCITY`** (`MEDIUM`): customer performs at least `5` transfers within a `5m` sliding window anchored to `occurredAt`.
3. **`MANY_RECIPIENTS`** (`HIGH`): customer transfers to at least `4` distinct external recipient accounts (excluding own-account transfers) within a `15m` sliding window anchored to `occurredAt`.

Alerts are stored in `fraud_alerts` (unique per `(event_id, rule_code)`). Automatic account freezing is out of scope for this stage.

## Analytics aggregation (`analytics-service`)

- Aggregates `MoneyTransferred` (`success_count`, exact `BigDecimal` `total_amount`) and `TransferFailed` (`failure_count`, plus per-`error_code` counts in `transfer_failure_reasons_hourly`) into hourly UTC buckets keyed on event `occurredAt`.
- `AnalyticsService.getSummary(fromInclusive, toExclusive, currency)` computes exact `errorRate = failureCount / (successCount + failureCount)` (`BigDecimal`, scale 4, `RoundingMode.HALF_UP`).
- Stopping `analytics-service` has zero effect on `core-banking-service` transfers or other consumer groups; when restarted, `analytics-service-group` resumes from its last committed offset and catches up on all retained events without double-counting.

## Verification

With JDK 25 and Docker Engine running:

```powershell
# Core Banking
Set-Location core-banking-service; .\mvnw.cmd test

# Notification
Set-Location ..\notification-service
.\mvnw.cmd "-Dtest=NotificationInboxPersistenceTest,CoreBankingEventListenerTest,KafkaConsumerConfigurationTest,OpenApiDocumentationTest" test

# Fraud Detection
Set-Location ..\fraud-detection-service
.\mvnw.cmd "-Dtest=FraudDetectionPersistenceTest,CoreBankingEventListenerTest,OpenApiDocumentationTest" test

# Analytics (includes real Testcontainers Kafka stop/resume + retention + DLT)
Set-Location ..\analytics-service
.\mvnw.cmd "-Dtest=AnalyticsPersistenceTest,AnalyticsKafkaResilienceTest,CoreBankingEventListenerTest,OpenApiDocumentationTest" test
```
