package thitkho.analyticsservice.common.dto.analytics;

import java.math.BigDecimal;
import java.time.Instant;

/** Aggregated transfer metrics for a currency across a time window {@code [fromInclusive, toExclusive)}. */
public record TransferMetricsSummary(
        Instant fromInclusive,
        Instant toExclusive,
        String currency,
        long successCount,
        long failureCount,
        long totalCount,
        BigDecimal totalAmount,
        BigDecimal errorRate) {
}
