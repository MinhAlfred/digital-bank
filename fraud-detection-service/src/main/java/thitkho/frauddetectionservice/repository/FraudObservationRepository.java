package thitkho.frauddetectionservice.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

@Repository
public class FraudObservationRepository {
    private final JdbcTemplate jdbcTemplate;

    public FraudObservationRepository(DataSource dataSource) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    public void recordTransfer(UUID eventId, UUID transactionId, UUID fromCustomerId, UUID fromAccountId,
                               UUID toCustomerId, UUID toAccountId, BigDecimal amount, String currency,
                               Instant occurredAt) {
        jdbcTemplate.update("""
                insert into transfer_observations(event_id, transaction_id, from_customer_id, from_account_id,
                                                  to_customer_id, to_account_id, amount, currency, occurred_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, eventId, transactionId, fromCustomerId, fromAccountId, toCustomerId, toAccountId,
                amount, currency, Timestamp.from(occurredAt));
    }

    public long countTransfersInWindow(UUID fromCustomerId, Instant windowStartInclusive, Instant windowEndInclusive) {
        Long count = jdbcTemplate.queryForObject("""
                select count(*) from transfer_observations
                where from_customer_id = ? and occurred_at >= ? and occurred_at <= ?
                """, Long.class, fromCustomerId, Timestamp.from(windowStartInclusive), Timestamp.from(windowEndInclusive));
        return count != null ? count : 0L;
    }

    public long countDistinctExternalRecipientsInWindow(UUID fromCustomerId, Instant windowStartInclusive,
                                                        Instant windowEndInclusive) {
        Long count = jdbcTemplate.queryForObject("""
                select count(distinct to_account_id) from transfer_observations
                where from_customer_id = ? and to_customer_id <> from_customer_id
                  and occurred_at >= ? and occurred_at <= ?
                """, Long.class, fromCustomerId, Timestamp.from(windowStartInclusive), Timestamp.from(windowEndInclusive));
        return count != null ? count : 0L;
    }
}
