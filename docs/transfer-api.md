# Transfer API and Concurrency Control — Week 4

This document describes the customer-facing money transfer API (`POST /api/transfers`) owned by `core-banking-service` and routed through `gateway-service`. It builds on the [double-entry ledger](ledger-schema.md) without introducing new tables or Flyway migrations.

## Endpoint and routing

- **Direct (Core)**: `POST /api/transfers` on port `4000`
- **Via Gateway**: `POST /api/transfers` on port `3000` (configured in `gateway-service/src/main/resources/gateway-routes.yml` with `AuthFilter` `authenticationRequired: true`, 2s connect timeout, 35s response timeout)

### Required headers

| Header | Contract |
|---|---|
| `Authorization` | `Bearer <access-token>` validated independently by Gateway and Core |
| `Idempotency-Key` | Nonblank, at most 128 characters; exact value scoped to `customer:<customerId>` and `POSTING` |

### Request body

```json
{
  "fromAccountId": "20000000-0000-0000-0000-000000000001",
  "toAccountId": "20000000-0000-0000-0000-000000000002",
  "amount": "100000",
  "currency": "VND",
  "description": "Invoice #42"
}
```

- `amount`: strictly positive major-unit decimal (`BigDecimal`, accepted as JSON string or number), less than `10^19`, exact precision for the currency (`0` decimals for `VND`, up to `2` for `USD`; trailing zeros accepted).
- `currency`: three uppercase ASCII letters supported by Core (`VND`, `USD`).
- `description`: nonblank, at most 500 characters; persisted as `transactions.reason` and included in the idempotency fingerprint.
- Unknown or server-owned fields are rejected with `400 MALFORMED_REQUEST`. Missing or invalid fields/headers return `400 VALIDATION_ERROR` with an `errors` list and no `rejectedValue`.

### Response (`201 Created`, `Cache-Control: no-store`)

```json
{
  "id": "30000000-0000-0000-0000-000000000001",
  "fromAccountId": "20000000-0000-0000-0000-000000000001",
  "toAccountId": "20000000-0000-0000-0000-000000000002",
  "amount": "100000",
  "currency": "VND",
  "description": "Invoice #42",
  "status": "COMPLETED",
  "createdAt": "2026-11-24T03:00:00Z"
}
```

Equivalent retries with the same `Idempotency-Key` and canonical payload return the exact same `201 Created` response without debiting again.

## Processing flow and invariants

1. **Boundary and input validation**: rejects ambient DB transactions, missing/invalid `Idempotency-Key`, invalid fields/amounts, and self-transfers (`fromAccountId == toAccountId` → `400 SAME_ACCOUNT_TRANSFER`).
2. **Remote customer resolution (outside DB transaction)**: resolves `CustomerInfo` via `CustomerGateway.findCurrentCustomer(bearerToken)` and requires an `ACTIVE` customer (`409 CUSTOMER_NOT_ELIGIBLE` otherwise).
3. **Single local `READ COMMITTED` transaction** (`LedgerPostingEngine`, bounded by `app.ledger.lock-timeout` and `app.ledger.transaction-timeout`):
   - Acquires `pg_advisory_xact_lock` on `(customer:<customerId>, POSTING, Idempotency-Key)` and looks up `idempotency_records`.
   - On existing receipt: returns the committed journal if the SHA-256 fingerprint matches, or throws `409 IDEMPOTENCY_CONFLICT` if the payload differs.
   - Locks `currencies` (`FOR SHARE`) and verifies currency support and exact scale (`400 UNSUPPORTED_CURRENCY` / `400 INVALID_TRANSFER_AMOUNT`).
   - Locks both accounts in canonical UUID order (`ORDER BY id FOR UPDATE`) to prevent deadlocks on opposite-direction transfers.
   - Enforces ownership and customer account type before checking currency/status/balance: non-owned source, missing accounts, and `SYSTEM` accounts all return `404 ACCOUNT_NOT_FOUND`.
   - Verifies both accounts match the request currency (`409 LEDGER_CURRENCY_MISMATCH`) and are `ACTIVE` (`409 LEDGER_ACCOUNT_NOT_ACTIVE`).
   - Calculates exact `BigDecimal` deltas and final minor-unit balances; rejects negative customer balances (`409 INSUFFICIENT_FUNDS`) and signed `BIGINT` overflow (`409 LEDGER_BALANCE_OVERFLOW`).
   - Atomically inserts 1 `transactions` header, updates both `accounts.balance` / `version` / `updated_at`, inserts 2 `ledger_entries` (`DEBIT` source, `CREDIT` destination), and inserts 1 `idempotency_records` row via `ledger_persist_posting`.
4. **Commit**: PostgreSQL deferred triggers verify double-entry balance and completeness before commit; any failure rolls back all writes including the idempotency record so clients can safely retry.

## Verification

With JDK 25 and Docker Engine running:

```powershell
Set-Location core-banking-service
.\mvnw.cmd test

Set-Location ..\gateway-service
.\mvnw.cmd test
```

Verified test suites:
- `core-banking-service`: **356 tests, 0 failures, 0 errors, 0 skipped**, including `TransferControllerTest` (39), `TransferServiceImplTest` (9), `TransferPersistenceTest` (13), `TransferConcurrencyTest` (5), and updated `OpenApiDocumentationTest` (10), alongside all existing ledger and account tests.
- `gateway-service`: **54 tests, 0 failures, 0 errors, 0 skipped**, including `/api/transfers` routing, authentication enforcement, and `Idempotency-Key` header forwarding in `BankRoutesTest`.
