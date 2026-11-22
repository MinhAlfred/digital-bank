package thitkho.corebankingservice;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import thitkho.corebankingservice.config.JpaAuditingConfiguration;
import thitkho.corebankingservice.support.PostgresTestConfiguration;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=validate", "spring.jpa.open-in-view=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({JpaAuditingConfiguration.class, PostgresTestConfiguration.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LedgerSchemaTest {
    @Autowired private DataSource dataSource;
    @Autowired private PlatformTransactionManager platformTransactionManager;
    private JdbcTemplate jdbcTemplate;
    private TransactionTemplate transactionTemplate;
    private UUID debitAccount;
    private UUID creditAccount;
    private final String actorId = "ledger-schema-test";

    @BeforeEach
    void setUp() {
        jdbcTemplate = new JdbcTemplate(dataSource);
        transactionTemplate = new TransactionTemplate(platformTransactionManager);
        debitAccount = account("VND", "ACTIVE");
        creditAccount = account("VND", "ACTIVE");
    }

    @Test
    void freshSchema_classifiesSeededCashAndDefaultsNewCustomerLiabilities() {
        assertThat(jdbcTemplate.queryForObject(
                "select accounting_class from accounts where account_number = 'SYS-CASH-VND'", String.class))
                .isEqualTo("ASSET");
        UUID customerAccount = jdbcTemplate.queryForObject("""
                insert into accounts(account_number, customer_id, currency)
                values (?, ?, 'VND') returning id
                """, UUID.class, accountNumber(), UUID.randomUUID());
        assertThat(jdbcTemplate.queryForObject("select accounting_class from accounts where id = ?",
                String.class, customerAccount)).isEqualTo("LIABILITY");
    }

    @Test
    void systemAccountWithoutExplicitClass_isRejected() {
        assertThatThrownBy(() -> jdbcTemplate.update("""
                insert into accounts(account_number, account_type, currency)
                values (?, 'SYSTEM', 'VND')
                """, accountNumber())).isInstanceOf(DataAccessException.class);
    }

    @Test
    void balancedJournal_commitsWithExactlyTwoEntriesAndIdempotencyResult() {
        UUID journalId = post("POSTING", null, new BigDecimal("100000"), UUID.randomUUID().toString());

        assertThat(count("transactions", "id", journalId)).isEqualTo(1L);
        assertThat(count("ledger_entries", "transaction_id", journalId)).isEqualTo(2L);
        assertThat(count("idempotency_records", "transaction_id", journalId)).isEqualTo(1L);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void incompleteJournal_isRejectedAtActualCommit(int entryCount) {
        UUID journalId = UUID.randomUUID();

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            header(journalId, "POSTING", null);
            idempotency(journalId, "POSTING", UUID.randomUUID().toString());
            if (entryCount == 1) {
                entry(journalId, 1, debitAccount, "VND", "DEBIT", BigDecimal.TEN);
            }
        })).hasStackTraceContaining("Journal must contain balanced");

        assertNothingPersisted(journalId);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNBALANCED", "SAME_ACCOUNT", "SAME_SIDE"})
    void invalidJournal_isRejectedAtActualCommit(String scenario) {
        UUID journalId = UUID.randomUUID();

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            header(journalId, "POSTING", null);
            idempotency(journalId, "POSTING", UUID.randomUUID().toString());
            entry(journalId, 1, debitAccount, "VND", "DEBIT", BigDecimal.TEN);
            entry(journalId, 2, "SAME_ACCOUNT".equals(scenario) ? debitAccount : creditAccount,
                    "VND", "SAME_SIDE".equals(scenario) ? "DEBIT" : "CREDIT",
                    "UNBALANCED".equals(scenario) ? BigDecimal.ONE : BigDecimal.TEN);
        })).hasStackTraceContaining("Journal must contain balanced");

        assertNothingPersisted(journalId);
    }

    @Test
    void missingIdempotencyResult_rollsBackOtherwiseBalancedJournal() {
        UUID journalId = UUID.randomUUID();

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            header(journalId, "POSTING", null);
            entries(journalId, BigDecimal.TEN);
        })).hasStackTraceContaining("Journal requires an atomic idempotency result");

        assertNothingPersisted(journalId);
    }

    @Test
    void exceptionAfterFirstEntry_rollsBackHeaderEntryBalanceAndIdempotency() {
        UUID journalId = UUID.randomUUID();

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            header(journalId, "POSTING", null);
            idempotency(journalId, "POSTING", UUID.randomUUID().toString());
            entry(journalId, 1, debitAccount, "VND", "DEBIT", BigDecimal.TEN);
            jdbcTemplate.update("update accounts set balance = 10 where id = ?", debitAccount);
            throw new IllegalStateException("Injected failure after first entry");
        })).isInstanceOf(IllegalStateException.class).hasMessageContaining("Injected failure");

        assertNothingPersisted(journalId);
        assertThat(jdbcTemplate.queryForObject("select balance from accounts where id = ?", Long.class, debitAccount))
                .isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "NaN", "Infinity", "10000000000000000000", "1.00001", "0.01"})
    void invalidAmount_isRejectedWithoutRounding(String amount) {
        UUID journalId = UUID.randomUUID();

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            header(journalId, "POSTING", null);
            // Cast from text also exercises PostgreSQL's non-finite numeric inputs.
            jdbcTemplate.update("""
                    insert into ledger_entries(transaction_id, line_number, account_id, currency, side, amount)
                    values (?, 1, ?, 'VND', 'DEBIT', cast(? as numeric))
                    """, journalId, debitAccount, amount);
        })).isInstanceOf(DataAccessException.class);

        assertNothingPersisted(journalId);
    }

    @Test
    void usdScale_acceptsExactCentsAndRejectsFractionalCents() {
        debitAccount = account("USD", "ACTIVE");
        creditAccount = account("USD", "ACTIVE");
        UUID journalId = UUID.randomUUID();
        transactionTemplate.executeWithoutResult(status -> {
            header(journalId, "POSTING", "USD", null);
            entry(journalId, 1, debitAccount, "USD", "DEBIT", new BigDecimal("12.3400"));
            entry(journalId, 2, creditAccount, "USD", "CREDIT", new BigDecimal("12.34"));
            idempotency(journalId, "POSTING", UUID.randomUUID().toString());
        });
        assertThat(jdbcTemplate.queryForObject("select sum(amount) from ledger_entries where transaction_id = ?",
                BigDecimal.class, journalId)).isEqualByComparingTo("24.68");

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            UUID invalidId = UUID.randomUUID();
            header(invalidId, "POSTING", "USD", null);
            entry(invalidId, 1, debitAccount, "USD", "DEBIT", new BigDecimal("0.001"));
        })).hasStackTraceContaining("fractional minor units");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACCOUNT", "JOURNAL"})
    void currencyMismatch_isRejected(String mismatch) {
        UUID usdAccount = account("USD", "ACTIVE");
        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            UUID journalId = UUID.randomUUID();
            header(journalId, "POSTING", null);
            entry(journalId, 1, "ACCOUNT".equals(mismatch) ? usdAccount : debitAccount,
                    "ACCOUNT".equals(mismatch) ? "VND" : "USD", "DEBIT", BigDecimal.TEN);
        })).isInstanceOf(DataAccessException.class).hasStackTraceContaining("currency");
    }

    @ParameterizedTest
    @ValueSource(strings = {"FROZEN", "CLOSED"})
    void inactiveAccount_isRejected(String accountStatus) {
        UUID inactiveAccount = account("VND", accountStatus);
        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            UUID journalId = UUID.randomUUID();
            header(journalId, "POSTING", null);
            entry(journalId, 1, inactiveAccount, "VND", "DEBIT", BigDecimal.TEN);
        })).hasStackTraceContaining("requires ACTIVE accounts");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "update transactions set reason = 'changed' where id = ?",
            "delete from transactions where id = ?",
            "update ledger_entries set amount = 99 where transaction_id = ?",
            "delete from ledger_entries where transaction_id = ?",
            "update idempotency_records set idempotency_key = 'changed' where transaction_id = ?",
            "delete from idempotency_records where transaction_id = ?"
    })
    void committedHistory_cannotBeUpdatedOrDeleted(String sql) {
        UUID journalId = post("POSTING", null, BigDecimal.TEN, UUID.randomUUID().toString());
        assertThatThrownBy(() -> jdbcTemplate.update(sql, journalId)).hasStackTraceContaining("Ledger history is immutable");
        assertThat(count("ledger_entries", "transaction_id", journalId)).isEqualTo(2L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"transactions", "ledger_entries", "idempotency_records"})
    void journalTables_cannotBeTruncated(String table) {
        assertThatThrownBy(() -> jdbcTemplate.execute("truncate table " + table + " cascade"))
                .hasStackTraceContaining("Ledger history is immutable");
    }

    @Test
    void committedJournal_cannotReceiveAdditionalEntries() {
        UUID journalId = post("POSTING", null, BigDecimal.TEN, UUID.randomUUID().toString());
        assertThatThrownBy(() -> entry(journalId, 3, debitAccount, "VND", "DEBIT", BigDecimal.ONE))
                .hasStackTraceContaining("Cannot append to a committed journal");
    }

    @Test
    void changingConstraintTiming_cannotBypassBalanceCheckForLaterEntries() {
        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            UUID journalId = UUID.randomUUID();
            header(journalId, "POSTING", null);
            entries(journalId, BigDecimal.TEN);
            idempotency(journalId, "POSTING", UUID.randomUUID().toString());
            jdbcTemplate.execute("set constraints all immediate");
            jdbcTemplate.execute("set constraints all deferred");
            entry(journalId, 3, debitAccount, "VND", "DEBIT", BigDecimal.ONE);
        })).hasStackTraceContaining("Journal must contain balanced");
    }

    @Test
    void duplicateScopedKey_rollsBackSecondJournal() {
        String key = UUID.randomUUID().toString();
        UUID original = post("POSTING", null, BigDecimal.TEN, key);
        assertThatThrownBy(() -> post("POSTING", null, BigDecimal.TEN, key))
                .hasStackTraceContaining("pk_idempotency_records");
        assertThat(count("idempotency_records", "transaction_id", original)).isEqualTo(1L);
    }

    @Test
    void mismatchedIdempotencyCaller_isRejected() {
        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            UUID journalId = UUID.randomUUID();
            header(journalId, "POSTING", null);
            jdbcTemplate.update("""
                    insert into idempotency_records(caller_id, operation, idempotency_key, request_fingerprint, transaction_id)
                    values ('forged-caller', 'POSTING', ?, ?, ?)
                    """, UUID.randomUUID().toString(), "a".repeat(64), journalId);
        })).hasStackTraceContaining("Idempotency result must belong");
    }

    @Test
    void fullReversal_commitsOppositeEntriesWithoutModifyingOriginal() {
        UUID original = post("POSTING", null, BigDecimal.TEN, UUID.randomUUID().toString());
        UUID reversal = post("REVERSAL", original, BigDecimal.TEN, UUID.randomUUID().toString());
        assertThat(jdbcTemplate.queryForObject("select reversal_of from transactions where id = ?", UUID.class, reversal))
                .isEqualTo(original);
        assertThat(count("ledger_entries", "transaction_id", original)).isEqualTo(2L);
        assertThat(jdbcTemplate.queryForObject("""
                select sum(case side when 'DEBIT' then amount else -amount end)
                from ledger_entries where account_id = ? and transaction_id in (?, ?)
                """, BigDecimal.class, debitAccount, original, reversal)).isEqualByComparingTo(BigDecimal.ZERO);
        assertThatThrownBy(() -> post("REVERSAL", original, BigDecimal.TEN, UUID.randomUUID().toString()))
                .hasStackTraceContaining("uq_transactions_reversal");
        assertThatThrownBy(() -> post("REVERSAL", reversal, BigDecimal.TEN, UUID.randomUUID().toString()))
                .hasStackTraceContaining("existing committed normal journal");
    }

    @Test
    void balancedButInexactReversal_isRejected() {
        UUID original = post("POSTING", null, BigDecimal.TEN, UUID.randomUUID().toString());
        assertThatThrownBy(() -> post("REVERSAL", original, BigDecimal.ONE, UUID.randomUUID().toString()))
                .hasStackTraceContaining("Reversal must exactly invert");
    }

    @ParameterizedTest
    @CsvSource({"accounting_class,'EQUITY'", "account_type,'CUSTOMER'"})
    void accountWithHistory_cannotBeReinterpreted(String column, String value) {
        post("POSTING", null, BigDecimal.TEN, UUID.randomUUID().toString());
        assertThatThrownBy(() -> jdbcTemplate.update("update accounts set " + column + " = ? where id = ?",
                value, debitAccount)).hasStackTraceContaining("Cannot reinterpret an account");
    }

    @Test
    void dependentCurrencyScale_cannotBeChanged() {
        assertThatThrownBy(() -> jdbcTemplate.update("update currencies set minor_unit = 2 where code = 'VND'"))
                .hasStackTraceContaining("Cannot change currency scale");
    }

    @Test
    void normalAccess_cannotCreateOpeningJournalAfterCutover() {
        assertThatThrownBy(() -> header(UUID.randomUUID(), "OPENING_BALANCE", null))
                .hasStackTraceContaining("Opening balances are restricted");
    }

    private UUID account(String currency, String status) {
        return jdbcTemplate.queryForObject("""
                insert into accounts(account_number, account_type, accounting_class, currency, status, closed_at)
                values (?, 'SYSTEM', 'ASSET', ?, ?, case when ? = 'CLOSED' then now() else null end) returning id
                """, UUID.class, accountNumber(), currency, status, status);
    }

    private String accountNumber() {
        return "L" + UUID.randomUUID().toString().replace("-", "").substring(0, 19);
    }

    private UUID post(String type, UUID reversalOf, BigDecimal amount, String key) {
        UUID journalId = UUID.randomUUID();
        transactionTemplate.executeWithoutResult(status -> {
            header(journalId, type, reversalOf);
            if ("REVERSAL".equals(type)) {
                entry(journalId, 1, debitAccount, "VND", "CREDIT", amount);
                entry(journalId, 2, creditAccount, "VND", "DEBIT", amount);
            } else {
                entries(journalId, amount);
            }
            idempotency(journalId, type, key);
        });
        return journalId;
    }

    private void header(UUID journalId, String type, UUID reversalOf) {
        header(journalId, type, "VND", reversalOf);
    }

    private void header(UUID journalId, String type, String currency, UUID reversalOf) {
        jdbcTemplate.update("""
                insert into transactions(id, transaction_type, currency, reversal_of, actor_id, reason)
                values (?, ?, ?, ?, ?, 'Schema verification')
                """, journalId, type, currency, reversalOf, actorId);
    }

    private void entries(UUID journalId, BigDecimal amount) {
        entry(journalId, 1, debitAccount, "VND", "DEBIT", amount);
        entry(journalId, 2, creditAccount, "VND", "CREDIT", amount);
    }

    private void entry(UUID journalId, int line, UUID accountId, String currency, String side, BigDecimal amount) {
        jdbcTemplate.update("""
                insert into ledger_entries(transaction_id, line_number, account_id, currency, side, amount)
                values (?, ?, ?, ?, ?, ?)
                """, journalId, line, accountId, currency, side, amount);
    }

    private void idempotency(UUID journalId, String operation, String key) {
        jdbcTemplate.update("""
                insert into idempotency_records(caller_id, operation, idempotency_key, request_fingerprint, transaction_id)
                values (?, ?, ?, ?, ?)
                """, actorId, operation, key, "a".repeat(64), journalId);
    }

    private long count(String table, String column, UUID id) {
        return jdbcTemplate.queryForObject("select count(*) from " + table + " where " + column + " = ?", Long.class, id);
    }

    private void assertNothingPersisted(UUID journalId) {
        assertThat(count("transactions", "id", journalId)).isZero();
        assertThat(count("ledger_entries", "transaction_id", journalId)).isZero();
        assertThat(count("idempotency_records", "transaction_id", journalId)).isZero();
    }
}
