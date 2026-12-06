# Double-entry ledger — Week 3, Step 2

Step 2 implements the schema and controlled opening-balance migration in `core-banking-service`, following the [accounting rules](ledger-accounting-rules.md). It adds no HTTP endpoints or Java posting service. V1/V2 and existing balance/API units remain unchanged.

[Step 3](#step-3--internal-posting-service) below adds the internal posting service using these tables, with no further schema migration.

## Schema

| Table | New contract |
|---|---|
| `accounts` | Required `accounting_class`: ASSET, LIABILITY or EQUITY; customer accounts must be liabilities |
| `transactions` | Immutable journal header, currency, trusted actor reference, reason, UTC timestamp and optional original journal reference |
| `ledger_entries` | Immutable positive major-unit amount, side, currency, account and journal; line numbers unique within the journal |
| `idempotency_records` | Successful journal reference, SHA-256 fingerprint and primary key `(caller_id, operation, idempotency_key)` |

`POSTING`, `REVERSAL` and migration-only `OPENING_BALANCE` are journal types. Only POSTING and REVERSAL have idempotency records. Each has exactly one successful record, with a unique journal reference; its caller and operation must match the journal's actor and type. The record is written in the journal's database transaction and cannot later be replaced or removed. Future service code must canonicalize/fingerprint requests and return the stored result on equivalent retries; uniqueness alone does not implement replay handling.

Customer INSERTs default to LIABILITY through a database trigger so existing account creation remains compatible. After V4, new system INSERTs must explicitly specify their accounting class. Existing customer accounts become liabilities; the known seeded `SYS-CASH-VND` becomes an asset. V3 leaves unknown legacy system classes unset; V4 stops with an explicit classification error rather than assigning a guessed default and makes the column NOT NULL only after all accounts are classified.

There is no independently mutable normal-side field: ASSET is debit-normal, LIABILITY/EQUITY credit-normal. Foreign keys enforce matching account/journal/entry currencies. Journal/account history indexes support future reads; unique indexes enforce one full reversal per original journal and one opening journal per currency.

## Database safeguards

- Deferred constraint triggers require at least two entries on distinct accounts and exact debit/credit equality at commit. Header checks catch empty journals; entry checks also catch later additions after an explicit `SET CONSTRAINTS` check.
- Non-opening journals require an idempotency result in the same commit. Uniqueness and foreign keys are immediate.
- The database stamps a journal with `pg_current_xact_id()` in an `xid8` column. Entries and idempotency results can only be inserted in that same database transaction. A supplied transaction identifier is overwritten. This is internal persistence metadata, not a public API identifier.
- Updates, deletes and truncation of all three journal tables are rejected. Entries cannot be appended to a committed journal. Database administrators who can change triggers/DDL remain outside this guarantee; production runtime roles must not have those privileges.
- Entries require ACTIVE accounts except during controlled opening initialization. Account row locks serialize eligibility checks against status/classification changes. The future posting service must acquire all participating account locks in a consistent order before validation and updates.
- Full reversals must reference a previously committed normal journal in the same currency and exactly match every original entry with its side swapped. Opening journals and reversals cannot themselves be reversed through this operation.
- Accounting classification, currency and ownership cannot change for accounts with journal history. Currency scale cannot change while accounts depend on it.

Amounts use `NUMERIC` with explicit checks: strictly positive, less than `10^19`, and equal to their value truncated to four fractional digits. A trigger also checks the currency's actual scale. This deliberately replaces the initially proposed `NUMERIC(23,4)` type modifier so extra precision is rejected rather than rounded away. NaN and infinities fail the range checks. VND allows no fractional dong; USD allows exact cents. Extra trailing zeros are accepted.

These database safeguards do not themselves calculate/update cached balances, enforce available funds for a proposed debit, or authorize a caller. The Step 3 posting service performs those checks and writes within the same local database transaction. Direct SQL examples in schema tests exercise constraints and are not a production posting API.

## Migration and cutover

[V3](../core-banking-service/src/main/resources/db/migration/V3__ledger_schema.sql) adds classification, tables, indexes and safeguards. [V4](../core-banking-service/src/main/resources/db/migration/V4__ledger_opening_balances.sql) writes opening journals for nonzero balances and then permanently closes normal access to new opening journals.

For an existing environment:

1. Stop applications and other balance-changing writers. Back up and inventory balances and system-account classifications before running Flyway. This migration uses exclusive table locks and is intended for the project's controlled cutover, not an online rolling deployment.
2. Review any system account other than the known seeded cash account. If one exists, add an explicitly reviewed forward migration between V3 and V4 (for example, an unused `V3_1__classify_legacy_system_accounts.sql`) that sets `accounting_class` for the identified accounts. This also provides a repair path if V4 first stops on missing classifications. Do not edit V1/V2/V3 or guess the class.
3. Run the service's normal Flyway migration process with JDK 25. V4 reads the locked account snapshot, including FROZEN/CLOSED accounts, and writes one opening journal per nonzero currency. Original account balances are preserved without applying their opening deltas twice.
4. When opening debits and credits differ, create `SYS-OPEN-<currency>` as a SYSTEM/EQUITY account and give it the balancing signed balance. No equity account is created when the existing snapshot already balances. A naming collision or BIGINT offset overflow aborts V4 for investigation.
5. Verify journal-derived balances match every cached account balance and each opening journal balances. V4 checks reconciliation before commit; a failure rolls back V4's journals and equity accounts. Flyway history makes a completed rerun a no-op. On a zero-balance database, V4 creates no opening journals.
6. Keep the system stopped if migration fails. V3 and V4 are individually transactional: a V4 failure can leave V3 applied but no opening history. Resolve the data issue and rerun through the controlled migration process before enabling future ledger posting.

Opening journals record `migration:V4`, the cutover reason and database transaction time. An opening equity offset preserves legacy balances; it does not establish actual bank capital or invent a historical cash deposit. The detailed frozen/closed exception and debit/credit mapping are in the accounting rules.

Normal application balance changes must use the posting service below. Public customer-facing transfers still need their own authenticated orchestration and ownership contract.

## Verification

From `core-banking-service`, with Docker Engine and JDK 25 available:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-25'
.\mvnw.cmd -q test "-Dtest=LedgerSchemaTest,LedgerMigrationTest,AccountSchemaTest,AccountApiPersistenceTest"
```

`LedgerSchemaTest` exercises actual commits and rollbacks, balancing/completeness, precision/currency checks, ACTIVE eligibility, immutable history, append rejection, idempotency uniqueness, exact reversals and metadata protection on PostgreSQL 15. Each committed fixture uses unique identifiers; immutable history is not deleted between test methods.

`LedgerMigrationTest` creates isolated schemas in the test container, migrates each to V2, inserts legacy fixtures and upgrades through V3/V4. It covers fresh databases, multiple currencies, frozen/closed accounts, signed BIGINT boundaries, balanced snapshots, repeat runs, unknown-system rejection and rollback on offset overflow. Only these isolated test schemas are dropped after testing.

`AccountSchemaTest` and `AccountApiPersistenceTest` verify the existing account schema and API persistence behavior still work. Their system-account fixtures now explicitly specify the accounting class.

Verification on 2026-11-19: the full service suite (`.\mvnw.cmd -q test`) passed with JDK 25 and PostgreSQL 15 Testcontainers: **242 tests, 0 failures, 0 errors, 0 skipped**, including **48 new ledger tests**. Local documentation links and `git diff --check` also passed. No live application database was migrated by this verification.

## Step 3 — Internal posting service

`LedgerService.post(PostLedgerRequest)` now posts normal journals and updates cached account balances. Its implementation uses Spring's `TransactionTemplate` with the existing JPA transaction manager and the same DataSource. A dedicated JDBC repository explicitly appends journal rows and updates account snapshots; it does not introduce mutable JPA journal entities or another transaction manager. MapStruct maps the immutable journal representation to response records.

The method returns only after commit, including the deferred database checks. Call it outside an existing database transaction. An ambient transaction is rejected before posting so a caller cannot receive an apparently successful result that has not committed, or mix JDBC balance writes with stale managed account entities. Future transfer orchestration should complete remote identity/eligibility checks before invoking this local service.

### Authorization and request contract

The service requires an authenticated `JwtAuthenticationToken` from Core's validated security context with authority `SCOPE_ledger.post` (OAuth scope `ledger.post`). The JWT subject supplies the actor and idempotency caller identity; an overridden authentication name, owner ID or request header cannot supply that identity.

This scope grants a trusted internal operation permission to post on behalf of account owners, including system accounts. The identity provider must restrict it to explicitly authorized service clients. Existing authenticated customer tokens are not automatically granted this scope. A future customer transfer API must resolve the customer from validated identity and enforce source-account ownership; possession of an account UUID is insufficient. No transfer/deposit HTTP endpoint is added here.

| Request field | Contract |
|---|---|
| `idempotencyKey` | Nonblank, at most 128 characters; exact value is scoped to actor and POSTING |
| `currency` | Three uppercase ASCII letters supported by Core; all accounts must match |
| `reason` | Nonblank, at most 500 characters; part of the immutable audit record and request fingerprint |
| `entries` | 2–100 entries on at least two distinct accounts, positive major-unit amounts and DEBIT/CREDIT sides, exact debit/credit equality |

Service/domain validation enforces the contract even without an HTTP controller. Entries use the currency scale from Core's metadata. Trailing zeros are accepted; fractional minor units, unsupported precision and values outside the ledger amount range are rejected. Compute signed account deltas with BigDecimal, aggregate repeated account lines, then convert only each final balance to BIGINT exactly. No intermediate long arithmetic can wrap.

### Posting and concurrency

Each call authenticates and validates request shape before starting the local transaction. Inside it:

1. Apply the configured transaction-local PostgreSQL lock timeout. Acquire a transaction-scoped advisory lock derived from actor, POSTING and key. This coordinates equivalent or conflicting retries across application instances. A hash collision can only serialize unrelated keys; actual receipt lookup and uniqueness still use the full scoped key.
2. Look up the successful receipt. The same canonical financial request returns its original immutable result. Different contents under the same scoped key return `IDEMPOTENCY_CONFLICT`. Authorization is checked on every retry. A completed replay does not require the accounts to remain ACTIVE or funded because it posts nothing new.
3. For new work, read/lock currency metadata and validate currency precision. Sort distinct account UUIDs by their canonical string representation and lock each with `FOR UPDATE` in that order. All posting operations use this order regardless of debit/credit direction.
4. Check each locked account's currency and ACTIVE status, calculate its final balance using its normal side, reject negative customer balances and reject signed BIGINT overflow. System accounts retain the existing signed-balance behavior.
5. Append the header, update each account once, append every entry and insert the successful receipt. Account updates increment `version` and set `updated_at` using the injected Clock, so stale JPA updates cannot silently overwrite a newer ledger balance. All financial writes roll back together on any failure, including a failure at commit.

The SHA-256 fingerprint is versioned as `ledger-posting-v1`. It hashes length-prefixed UTF-8 fields: version, currency, exact reason, line count and lines sorted by account UUID, side and numeric amount. Amounts have trailing zeros removed and use plain decimal notation. Input line order does not matter; duplicate lines remain distinct. Splitting one line into multiple lines, changing reason, side, amount or accounts changes the request. Tokens and transport headers are excluded.

There is no automatic retry of a failed database operation inside the transaction. A caller can retry using the same key after a lock timeout or uncertain response. Failed transactions leave no successful receipt; a timeout after commit resolves to the committed journal on retry. Successful keys do not expire.

### Configuration and errors

Validated `app.ledger` properties have safe defaults without modifying the existing YAML files:

| Property | Default | Validation |
|---|---|---|
| `lock-timeout` | `5s` | Whole seconds, at least 1s and no greater than transaction timeout |
| `transaction-timeout` | `15s` | Whole seconds, at most 120s and no less than lock timeout |

Use `APP_LEDGER_LOCK_TIMEOUT` and `APP_LEDGER_TRANSACTION_TIMEOUT` for environment overrides. Advisory/account lock waits are bounded by the database lock timeout, and JDBC statements participate in Spring's transaction deadline. Native lock/database exceptions retain the existing technical error handling.

New business errors use the existing `BusinessException`/ProblemDetail handling: `INVALID_LEDGER_POSTING`, `UNBALANCED_LEDGER_POSTING`, `LEDGER_CURRENCY_MISMATCH`, `LEDGER_ACCOUNT_NOT_ACTIVE`, `INSUFFICIENT_FUNDS`, `LEDGER_BALANCE_OVERFLOW` and `IDEMPOTENCY_CONFLICT`. Their explicit identifiers are unique additions to `ErrorCode`; existing codes and API representations are unchanged.

### Posting verification and remaining scope

With JDK 25 and Docker running, from `core-banking-service`:

```powershell
.\mvnw.cmd -q test "-Dtest=LedgerPostingPersistenceTest,LedgerPostingConcurrencyTest,LedgerAccountingTest,LedgerPropertiesTest,LedgerPostingAuthorizationTest,ErrorCodeTest"
.\mvnw.cmd -q test
```

The PostgreSQL tests create accounts at zero and fund them through actual balanced postings. They verify the 100,000 VND A-to-B example, USD cents, system normal sides, multi-leg journals, exact overflow boundaries, immutable response data, trusted actor identity, rejected customer permissions, replay/conflicts and reconciliation. Fault injection after the first entry and an actual database constraint failure at final receipt exercise rollback of prior writes. Separate threads/connections exercise concurrent spending, duplicate/conflicting requests, opposite directions and lock timeout followed by retry.

Verification on 2026-11-23: compilation and the full service suite passed with JDK 25 and PostgreSQL 15 Testcontainers: **289 tests, 0 failures, 0 errors, 0 skipped**, including **47 new tests** for this step. The focused selection above passed all 48 tests (including the existing error-code check). Local documentation links and whitespace checks passed. The first database attempt was blocked by a stopped Docker Engine; after starting it, both focused and full runs completed successfully. No application database was migrated.

This step implements the idempotency handling required by the schema alongside normal posting. Full reversal service operations, customer transfer APIs, remote customer orchestration, FX, and Kafka/outbox delivery remain outside this step. Database reversal constraints from Step 2 remain in place.
