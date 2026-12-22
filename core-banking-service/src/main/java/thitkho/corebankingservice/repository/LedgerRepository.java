package thitkho.corebankingservice.repository;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Explicit append-only JDBC writes share Core's JPA transaction and DataSource. */
@Repository
public class LedgerRepository {
    private final JdbcTemplate jdbcTemplate;

    public LedgerRepository(DataSource dataSource) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    public Optional<PostingReceipt> lockPostingKeyAndFindReceipt(String actorId, String key, long lockKey,
                                                                Duration lockTimeout) {
        return jdbcTemplate.query("""
                select transaction_id, request_fingerprint from ledger_lock_and_find_posting_receipt(?, ?, ?, ?)
                """, (row, index) -> new PostingReceipt(row.getObject("transaction_id", UUID.class),
                row.getString("request_fingerprint")), actorId, key, lockKey,
                lockTimeout.toMillis() + "ms").stream().findFirst();
    }

    public Optional<Integer> findCurrencyScale(String currency) {
        return jdbcTemplate.query("select minor_unit from currencies where code = ? for share",
                (row, index) -> row.getInt("minor_unit"), currency).stream().findFirst();
    }

    public List<LedgerAccount> lockAccounts(List<UUID> accountIds) {
        // PostgreSQL UUID order matches canonical UUID text order used by LedgerPosting.
        return jdbcTemplate.query("""
                select id, customer_id, account_type, status, currency, accounting_class, balance, version
                from accounts where id = any (?) order by id for update
                """, (row, index) -> new LedgerAccount(row.getObject("id", UUID.class),
                row.getObject("customer_id", UUID.class), AccountType.valueOf(row.getString("account_type")),
                AccountStatus.valueOf(row.getString("status")), row.getString("currency"),
                AccountingClass.valueOf(row.getString("accounting_class")), row.getLong("balance"),
                row.getLong("version")), new SqlArrayValue("uuid", accountIds.toArray()));
    }

    public Instant persistPosting(UUID journalId, LedgerPosting ledgerPosting, String actorId, String key,
                                  String fingerprint, Instant createdAt, Map<LedgerAccount, Long> balances) {
        Object[] accountIds = new Object[balances.size()];
        Object[] versions = new Object[balances.size()];
        Object[] updatedBalances = new Object[balances.size()];
        int index = 0;
        for (var entry : balances.entrySet()) {
            accountIds[index] = entry.getKey().id();
            versions[index] = entry.getKey().version();
            updatedBalances[index] = entry.getValue();
            index++;
        }
        List<LedgerLine> lines = ledgerPosting.lines();
        return jdbcTemplate.queryForObject("""
                select ledger_persist_posting(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) as created_at
                """, (row, rowIndex) -> row.getTimestamp("created_at").toInstant(),
                journalId, ledgerPosting.currency(), actorId, ledgerPosting.reason(), key, fingerprint,
                Timestamp.from(createdAt), new SqlArrayValue("uuid", accountIds),
                new SqlArrayValue("int8", versions), new SqlArrayValue("int8", updatedBalances),
                new SqlArrayValue("uuid", lines.stream().map(LedgerLine::accountId).toArray()),
                new SqlArrayValue("text", lines.stream().map(line -> line.side().name()).toArray()),
                new SqlArrayValue("numeric", lines.stream().map(LedgerLine::amount).toArray()));
    }

    public PostedJournal getJournal(UUID journalId) {
        return jdbcTemplate.query("""
                select journal.id, journal.currency, currency.minor_unit, journal.reason, journal.created_at,
                       entry.account_id, entry.side, entry.amount
                from transactions journal
                join currencies currency on currency.code = journal.currency
                join ledger_entries entry on entry.transaction_id = journal.id
                where journal.id = ? order by entry.line_number
                """, this::readJournal, journalId);
    }

    private PostedJournal readJournal(ResultSet rows) throws SQLException {
        if (!rows.next()) {
            throw new EmptyResultDataAccessException(1);
        }
        UUID id = rows.getObject("id", UUID.class);
        String currency = rows.getString("currency");
        int minorUnit = rows.getInt("minor_unit");
        String reason = rows.getString("reason");
        Instant createdAt = rows.getTimestamp("created_at").toInstant();
        List<LedgerLine> lines = new ArrayList<>();
        do {
            lines.add(new LedgerLine(rows.getObject("account_id", UUID.class),
                    EntrySide.valueOf(rows.getString("side")), rows.getBigDecimal("amount")));
        } while (rows.next());
        return new PostedJournal(id, currency, minorUnit, reason, createdAt, lines);
    }
}
