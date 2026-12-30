package thitkho.frauddetectionservice.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import thitkho.frauddetectionservice.domain.FraudRuleCode;
import thitkho.frauddetectionservice.domain.FraudSeverity;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

@Repository
public class FraudAlertRepository {
    private final JdbcTemplate jdbcTemplate;

    public FraudAlertRepository(DataSource dataSource) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    public void insert(UUID eventId, UUID transactionId, UUID customerId, UUID fromAccountId, UUID toAccountId,
                       FraudRuleCode ruleCode, FraudSeverity severity, String details,
                       Instant occurredAt, Instant createdAt) {
        jdbcTemplate.update("""
                insert into fraud_alerts(id, event_id, transaction_id, customer_id, from_account_id, to_account_id,
                                         rule_code, severity, details, occurred_at, created_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), eventId, transactionId, customerId, fromAccountId, toAccountId,
                ruleCode.name(), severity.name(), details, Timestamp.from(occurredAt), Timestamp.from(createdAt));
    }
}
