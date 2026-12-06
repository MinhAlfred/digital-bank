# Double-entry ledger — Week 3, Step 1

This document defines the accounting contract for the ledger owned by `core-banking-service`. Step 1 established these decisions. [Step 2](ledger-schema.md) adds the schema, opening migration and database safeguards. [Step 3](ledger-schema.md#step-3--internal-posting-service) implements normal posting and cached balance updates through an internal service. Public transfer APIs and the reversal service remain future work.

## Current implementation and compatibility

- [V1](../core-banking-service/src/main/resources/db/migration/V1__accounts.sql) defines accounts, currencies and account status history; [V2](../core-banking-service/src/main/resources/db/migration/V2__account_number_seq.sql) adds account numbering. [V3](../core-banking-service/src/main/resources/db/migration/V3__ledger_schema.sql) adds accounting classification and the journal, ledger-entry and idempotency tables; [V4](../core-banking-service/src/main/resources/db/migration/V4__ledger_opening_balances.sql) initializes opening balances.
- `account_type` (`CUSTOMER`, `SYSTEM`) describes ownership. `product_type` (`CHECKING`, `SAVINGS`) describes the product. Neither defines debit/credit behavior.
- `accounts.balance` is a signed `BIGINT` in minor units. Customer balances cannot be negative; system balances may be negative under the existing database constraint.
- The [account API](account-api.md) returns `balanceMinor` as an exact integer string with currency and `minorUnit`. Preserve this contract and the meaning of all existing balances.
- Newly opened customer accounts start at zero. Account status history records lifecycle events; it is not a financial journal.

## Accounting perspective and classification

Keep the books from the bank's perspective. A customer's deposit is money the bank owes the customer, so it is a liability. Cash held by the bank is an asset.

Introduce a separate accounting classification in the schema step. Derive the normal side from that classification; do not allow a second, independently configurable normal side to contradict it.

| Accounting class | Normal side | Debit effect on stored balance | Credit effect on stored balance | Initial use |
|---|---|---|---|---|
| `ASSET` | `DEBIT` | Increase | Decrease | System cash |
| `LIABILITY` | `CREDIT` | Decrease | Increase | Customer CHECKING and SAVINGS deposits |
| `EQUITY` | `CREDIT` | Decrease | Increase | Opening-balance offset account |

Both customer products use `LIABILITY`. The seeded `SYS-CASH-VND` account uses `ASSET`. Opening-balance offset accounts are `SYSTEM` accounts classified as `EQUITY`, one per currency when needed.

Any other existing system account must receive an explicitly reviewed classification before ledger cutover. Do not infer its accounting class from `SYSTEM` or its name. Future revenue, expense and contra-account support needs its own design; it is outside this stage.

Classification and currency must be fixed before the first posting and remain immutable afterward. Reclassifying an account with history requires a new account and appropriate journal entries, not changing the interpretation of old entries.

## Amounts, currencies and balance calculation

Every entry has a strictly positive amount and exactly one side: `DEBIT` or `CREDIT`. The side expresses direction; negative amounts and zero-value entries are invalid.

New ledger monetary values use `BigDecimal` in major currency units with an explicit currency. Store amounts as `NUMERIC` with explicit checks for the range and scale of a positive `NUMERIC(23,4)`: 19 integer digits and up to four fractional digits. Using checks instead of a `(23,4)` type modifier prevents PostgreSQL from silently rounding input before validation. Actual permitted fractional precision comes from `currencies.minor_unit`, not the storage scale alone.

| Currency | Minor-unit scale | Conversion factor | Example |
|---|---|---|---|
| VND | 0 | 1 | `100000` VND = `100000` minor units |
| USD | 2 | 100 | `12.34` USD = `1234` minor units |

For scale `s`, `amountMinor = amountMajor × 10^s`. Validate exact representability before persistence using the currency scale and `RoundingMode.UNNECESSARY`. For example, `0.01` VND and `0.001` USD are rejected; extra trailing zeros do not change a valid value. Never rely on PostgreSQL column coercion to round an amount. Use no floating-point arithmetic.

Calculate deltas and totals with exact arithmetic. Check storage precision and the signed 64-bit range when converting to the existing balance representation; reject overflow instead of wrapping, truncating or rounding. Existing currency scales cannot change while balances or journal history depend on them without a separately designed conversion migration.

An account's positive balance means a balance on its normal side. Therefore, after opening entries are established:

```text
ASSET balanceMinor = sum(debit amounts in minor units) - sum(credit amounts in minor units)
LIABILITY/EQUITY balanceMinor = sum(credit amounts in minor units) - sum(debit amounts in minor units)
```

The immutable journal is the financial source of truth. `accounts.balance` becomes a cached balance maintained atomically with postings and checked by reconciliation. Never add the opening snapshot again when rebuilding balances: it is already represented by opening entries.

Summing all stored account balances is not a balancing test because those balances use different normal sides. Compare total debits with total credits per currency instead.

## Journal invariants and atomicity

A journal transaction represents one accounting event; a database transaction is the local commit boundary that makes that event atomic.

Every committed journal must satisfy all of the following:

1. It contains at least two entries, involving at least two distinct accounts, with both debit and credit sides present. A simple transfer has exactly two entries; future multi-leg events can have more.
2. All referenced accounts exist. The journal currency matches every participating account's currency. Cross-currency journals and FX conversion are outside this stage.
3. Every amount is positive and valid for the currency. The sum of debit amounts equals the sum of credit amounts exactly.
4. Normal postings and reversals require ACTIVE accounts. FROZEN and CLOSED accounts cannot participate. Existing read permissions remain as documented in [account rules](account-rules.md).
5. Every resulting customer balance is nonnegative. System accounts retain signed balances for compatibility; that allowance does not authorize a caller to post to them.
6. The journal header, all entries, all affected cached balances and the successful idempotency result commit together, or none commit. A failed operation leaves no partial journal or balance change.
7. A committed journal is complete and immutable. No draft or partially posted journal is committed by this stage's posting engine.

The implementation must serialize concurrent changes to participating accounts, use a consistent lock order and validate balances after acquiring the locks. Enforce journal completeness and balancing at database commit as well as in application validation. Successful insertion of the first entry is not a successful posting.

Core owns all of these tables. Remote identity/customer checks finish before the local posting transaction; HTTP and broker publication do not run inside it. Future external side effects require a separate delivery design.

## Worked examples

Amounts in these examples are VND major units, which also equal VND minor units. They describe accounting events, not new public APIs.

### Transfer 100,000 VND from A to B

A and B are customer liability accounts. Assume A starts at 150,000 and B at 20,000.

| Account | Class | Side | Amount | Balance change | Resulting balance |
|---|---|---|---|---|---|
| A | LIABILITY | DEBIT | 100,000 | -100,000 | 50,000 |
| B | LIABILITY | CREDIT | 100,000 | +100,000 | 120,000 |

Total debit = total credit = 100,000 VND. An error after either entry rolls back the entire journal and both balance changes. A customer transfer to the same account is rejected rather than recording a meaningless debit/credit pair.

### Cash deposit of 100,000 VND into A

| Account | Class | Side | Amount | Balance change |
|---|---|---|---|---|
| System cash | ASSET | DEBIT | 100,000 | +100,000 |
| A | LIABILITY | CREDIT | 100,000 | +100,000 |

The bank's cash asset and obligation to A both increase. Both cached balances increase while the journal still balances. This example explains the convention; it does not authorize arbitrary account funding or create a deposit endpoint.

## Existing balances and opening entries

Do not assume deployed balances are zero and do not fabricate historical transfers. The migration/cutover step must inventory all accounts by currency and classification, record a controlled snapshot, and create auditable `OPENING_BALANCE` journals representing that snapshot.

- Pause balance-changing writes during the snapshot and cutover. Include existing FROZEN and CLOSED accounts; opening entries represent their existing balances rather than a new customer operation. This controlled initialization is the sole exception here to the ACTIVE-account posting rule.
- For a positive snapshot balance, post on the account's normal side. For a negative system balance, post the absolute amount on the opposite side. Zero balances require no entries.
- Offset the difference between opening debits and credits against the currency's opening equity account. Credit equity when other opening debits exceed credits; debit equity when other opening credits exceed debits. No offset entry is needed if they already balance.
- An opening equity balance is a migration offset, not a verified statement of the bank's actual capital. Investigate and document its provenance; never label it as a cash deposit.
- For example, A with a pre-existing 150,000 VND balance and no other nonzero balances gets a 150,000 credit to A and a 150,000 debit to opening equity. A remains at 150,000; opening equity has a signed balance of -150,000.
- Create opening entries without applying their deltas a second time to the existing cached balances. Compute the new equity balance consistently. Verify every account's journal-derived balance equals its stored balance and opening debits equal opening credits per currency before enabling normal posting.
- Record the cutoff and a unique initialization identity so rerunning initialization cannot duplicate entries. Unsupported amounts, missing classifications or reconciliation failures block cutover; do not silently reset balances.

On a fresh database with only zero balances, no opening journal is needed. After cutover, funding and adjustments must use balanced journals; direct balance edits are prohibited.

## Immutability and reversal policy

Posted journal headers and entries cannot be updated, deleted or extended with additional entries, including through normal application database access. Use database protections and restricted permissions as well as application behavior. Privileged database administration remains outside this guarantee.

A correction creates a separate `REVERSAL` journal:

- Reference the original journal and retain an audit reason, trusted actor identity and UTC recording time.
- Copy every original account and amount, swap `DEBIT` with `CREDIT`, and retain the original currency. This exactly negates the original account deltas.
- Support full reversal only in this stage. Each original normal journal can have at most one committed reversal, enforced under concurrency. Opening journals and reversals themselves cannot be reversed through this operation.
- Keep the original journal and entries unchanged. Derive its reversed state from the linked reversal rather than overwriting its financial history.
- Apply the same eligibility, balance, atomicity and idempotency rules as normal posting. Reject a reversal that would make a customer balance negative or involve a FROZEN/CLOSED account. Do not silently overdraft or bypass a freeze; operational remediation needs a separately authorized workflow.

Reversing the transfer example debits B by 100,000 and credits A by 100,000. If no intervening activity occurred, A returns to 150,000 and B to 20,000. With intervening activity, the reversal applies the opposite deltas to current balances rather than restoring stale snapshots. If B has spent the funds and cannot cover the debit, reversal fails atomically.

## Retry and authorization contract

Every replayable posting and reversal requires an idempotency key scoped to a trusted caller and operation. The fingerprint covers the canonical financial request, including currency, accounts, sides, exact normalized amounts and the original journal reference for reversal. Exclude transport details such as tokens; the detailed canonical format belongs to the posting implementation.

The same scoped key and equivalent request returns the original successful result without posting again. Reusing it for different contents conflicts. A database uniqueness rule and transactional coordination must ensure concurrent duplicates produce one journal. A failed local transaction rolls back its idempotency record too; a retry can attempt the operation again. A timeout after commit is resolved by retrying with the same key. Do not expire successful keys in this stage and accidentally permit replay.

Authorization remains mandatory, including on retries. Customer ownership comes from validated identity and a trusted customer mapping; account IDs and request headers are not proof of authority. Future transfer orchestration must authorize the source account. Posting to system accounts and performing reversals require explicit trusted operation permissions. An internal Java service interface does not itself grant those permissions.

## Implementation handoff and acceptance

The next steps add forward migrations, domain/repository mappings, the internal posting service, database safeguards and behavioral tests. Public transfer/deposit endpoints, FX, partial reversals, fees and Kafka delivery are outside this document's implementation scope.

Before calling the ledger implemented, demonstrate on PostgreSQL that:

- The examples and exact VND/USD conversions produce the documented balance effects.
- Empty, one-sided, unbalanced, cross-currency and ineligible-account journals are rejected.
- A failure after the first entry leaves no journal, entries, cached balance changes or successful idempotency record.
- Concurrent spending cannot overdraw a customer; concurrent retries and reversals cannot double-post.
- Modification, deletion and late insertion into a posted journal are rejected.
- Reversal preserves the original history and applies opposite deltas or fails completely.
- Opening initialization is repeat-safe and every cached balance reconciles to journal history.

The schema tests in [Step 2](ledger-schema.md) establish the database guarantees. [Step 3](ledger-schema.md#step-3--internal-posting-service) adds posting-service authorization, available-funds checks, atomic balance updates and concurrent spending/retry tests. Reversal orchestration and its balance/authorization checks remain for the reversal-service step.
