# Double-entry ledger — Week 3, Step 2

Step 2 implements the schema and controlled opening-balance migration in `core-banking-service`, following the [accounting rules](ledger-accounting-rules.md). It adds no HTTP endpoints or Java posting service. V1/V2 and existing balance/API units remain unchanged.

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

These safeguards do not yet calculate/update cached balances, enforce available funds for a proposed debit, or authorize a caller. Those responsibilities belong to the next posting-service step, within the same local database transaction. Direct SQL examples in schema tests exercise constraints and are not a production posting API.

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

Normal application balance changes still await the posting engine. Do not enable transfers or replace balance checks with assumptions about this schema.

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
