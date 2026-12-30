package thitkho.analyticsservice.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;

@Repository
public class TransferMetricsRepository {
    private final JdbcTemplate jdbcTemplate;

    public TransferMetricsRepository(DataSource dataSource) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    public void recordSuccess(Instant bucketStart, String currency, BigDecimal amount, Instant updatedAt) {
        jdbcTemplate.update("""
                insert into transfer_metrics_hourly(bucket_start, currency, success_count, failure_count,
                                                    total_amount, updated_at)
                values (?, ?, 1, 0, ?, ?)
                on conflict (bucket_start, currency) do update
                set success_count = transfer_metrics_hourly.success_count + 1,
                    total_amount = transfer_metrics_hourly.total_amount + excluded.total_amount,
                    updated_at = excluded.updated_at
                """, Timestamp.from(bucketStart), currency, amount, Timestamp.from(updatedAt));
    }

    public void recordFailure(Instant bucketStart, String currency, String errorCode, Instant updatedAt) {
        jdbcTemplate.update("""
                insert into transfer_metrics_hourly(bucket_start, currency, success_count, failure_count,
                                                    total_amount, updated_at)
                values (?, ?, 0, 1, 0, ?)
                on conflict (bucket_start, currency) do update
                set failure_count = transfer_metrics_hourly.failure_count + 1,
                    updated_at = excluded.updated_at
                """, Timestamp.from(bucketStart), currency, Timestamp.from(updatedAt));

        jdbcTemplate.update("""
                insert into transfer_failure_reasons_hourly(bucket_start, currency, error_code,
                                                            failure_count, updated_at)
                values (?, ?, ?, 1, ?)
                on conflict (bucket_start, currency, error_code) do update
                set failure_count = transfer_failure_reasons_hourly.failure_count + 1,
                    updated_at = excluded.updated_at
                """, Timestamp.from(bucketStart), currency, errorCode, Timestamp.from(updatedAt));
    }

    public AggregateTotals sumInRange(Instant fromInclusive, Instant toExclusive, String currency) {
        return jdbcTemplate.queryForObject("""
                select coalesce(sum(success_count), 0) as success_count,
                       coalesce(sum(failure_count), 0) as failure_count,
                       coalesce(sum(total_amount), 0) as total_amount
                from transfer_metrics_hourly
                where currency = ? and bucket_start >= ? and bucket_start < ?
                """, (row, index) -> new AggregateTotals(
                row.getLong("success_count"),
                row.getLong("failure_count"),
                row.getBigDecimal("total_amount")),
                currency, Timestamp.from(fromInclusive), Timestamp.from(toExclusive));
    }

    public record AggregateTotals(long successCount, long failureCount, BigDecimal totalAmount) {
    }
}
