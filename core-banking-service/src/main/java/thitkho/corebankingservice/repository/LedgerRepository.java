package thitkho.corebankingservice.repository;

import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import thitkho.corebankingservice.common.constant.LedgerConstants;
import thitkho.corebankingservice.domain.ledger.AccountingClass;
import thitkho.corebankingservice.domain.ledger.EntrySide;
import thitkho.corebankingservice.domain.ledger.LedgerAccount;
import thitkho.corebankingservice.domain.ledger.LedgerLine;
import thitkho.corebankingservice.domain.ledger.LedgerPosting;
import thitkho.corebankingservice.domain.ledger.PostedJournal;
import thitkho.corebankingservice.domain.ledger.PostingReceipt;
import thitkho.corebankingservice.model.enums.AccountStatus;
import thitkho.corebankingservice.model.enums.AccountType;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Explicit append-only JDBC writes share Core's JPA transaction and DataSource. */
@Repository
public class LedgerRepository {
    private final JdbcTemplate jdbcTemplate;

    public LedgerRepository(DataSource dataSource) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    public void setLockTimeout(Duration lockTimeout) {
        jdbcTemplate.queryForObject("select set_config('lock_timeout', ?, true)", String.class,
                lockTimeout.toMillis() + "ms");
    }

    public void lockPostingKey(long key) {
        // Transaction-scoped advisory lock coordinates retries across application instances.
        jdbcTemplate.queryForList("select pg_advisory_xact_lock(?)", key);
    }

    public Optional<PostingReceipt> findReceipt(String actorId, String key) {
        return jdbcTemplate.query("""
                select transaction_id, request_fingerprint from idempotency_records
                where caller_id = ? and operation = ? and idempotency_key = ?
                """, (row, index) -> new PostingReceipt(row.getObject("transaction_id", UUID.class),
                row.getString("request_fingerprint")), actorId, LedgerConstants.POSTING_OPERATION, key).stream().findFirst();
    }

    public Optional<Integer> findCurrencyScale(String currency) {
        return jdbcTemplate.query("select minor_unit from currencies where code = ? for share",
                (row, index) -> row.getInt("minor_unit"), currency).stream().findFirst();
    }

    public Optional<LedgerAccount> lockAccount(UUID accountId) {
        return jdbcTemplate.query("""
                select id, account_type, status, currency, accounting_class, balance, version
                from accounts where id = ? for update
                """, (row, index) -> new LedgerAccount(row.getObject("id", UUID.class),
                AccountType.valueOf(row.getString("account_type")), AccountStatus.valueOf(row.getString("status")),
                row.getString("currency"), AccountingClass.valueOf(row.getString("accounting_class")),
                row.getLong("balance"), row.getLong("version")), accountId).stream().findFirst();
    }

    public void insertJournal(UUID id, LedgerPosting ledgerPosting, String actorId, Instant createdAt) {
        jdbcTemplate.update("""
                insert into transactions(id, transaction_type, currency, actor_id, reason, created_at)
                values (?, ?, ?, ?, ?, ?)
                """, id, LedgerConstants.POSTING_OPERATION, ledgerPosting.currency(), actorId,
                ledgerPosting.reason(), Timestamp.from(createdAt));
    }

    public void updateBalance(LedgerAccount ledgerAccount, long balance, Instant updatedAt) {
        int updated = jdbcTemplate.update("""
                update accounts set balance = ?, version = version + 1, updated_at = ?
                where id = ? and version = ?
                """, balance, Timestamp.from(updatedAt), ledgerAccount.id(), ledgerAccount.version());
        if (updated != 1) {
            throw new OptimisticLockingFailureException("Account changed while posting ledger");
        }
    }

    public void insertEntry(UUID journalId, int lineNumber, String currency, LedgerLine ledgerLine, Instant createdAt) {
        jdbcTemplate.update("""
                insert into ledger_entries(transaction_id, line_number, account_id, currency, side, amount, created_at)
                values (?, ?, ?, ?, ?, ?, ?)
                """, journalId, lineNumber, ledgerLine.accountId(), currency, ledgerLine.side().name(),
                ledgerLine.amount(), Timestamp.from(createdAt));
    }

    public void insertReceipt(UUID journalId, String actorId, String key, String fingerprint, Instant createdAt) {
        jdbcTemplate.update("""
                insert into idempotency_records(caller_id, operation, idempotency_key, request_fingerprint, transaction_id, created_at)
                values (?, ?, ?, ?, ?, ?)
                """, actorId, LedgerConstants.POSTING_OPERATION, key, fingerprint, journalId, Timestamp.from(createdAt));
    }

    public PostedJournal getJournal(UUID journalId) {
        List<LedgerLine> lines = jdbcTemplate.query("""
                select account_id, side, amount from ledger_entries where transaction_id = ? order by line_number
                """, (row, index) -> new LedgerLine(row.getObject("account_id", UUID.class),
                EntrySide.valueOf(row.getString("side")), row.getBigDecimal("amount")), journalId);
        return jdbcTemplate.queryForObject("""
                select id, currency, reason, created_at from transactions where id = ?
                """, (row, index) -> new PostedJournal(row.getObject("id", UUID.class), row.getString("currency"),
                row.getString("reason"), row.getTimestamp("created_at").toInstant(), lines), journalId);
    }
}
