package thitkho.analyticsservice.service;

import thitkho.analyticsservice.common.dto.analytics.TransferMetricsSummary;
import thitkho.analyticsservice.common.dto.external.corebanking.MoneyTransferredEvent;
import thitkho.analyticsservice.common.dto.external.corebanking.TransferFailedEvent;

import java.time.Instant;

public interface AnalyticsService {
    /**
     * Records a committed transfer into hourly metrics with inbox deduplication.
     *
     * @return {@code true} if newly aggregated, {@code false} if already processed (redelivery)
     * @throws IllegalArgumentException if the event is malformed or unsupported
     */
    boolean handleMoneyTransferred(MoneyTransferredEvent event);

    /**
     * Records a rejected transfer attempt into hourly failure metrics with inbox deduplication.
     *
     * @return {@code true} if newly aggregated, {@code false} if already processed (redelivery)
     * @throws IllegalArgumentException if the event is malformed or unsupported
     */
    boolean handleTransferFailed(TransferFailedEvent event);

    /**
     * Summarizes transfer count, total transferred amount, and error rate for a currency over
     * {@code [fromInclusive, toExclusive)}.
     */
    TransferMetricsSummary getSummary(Instant fromInclusive, Instant toExclusive, String currency);
}
