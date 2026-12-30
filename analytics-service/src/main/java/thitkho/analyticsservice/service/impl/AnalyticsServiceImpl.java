package thitkho.analyticsservice.service.impl;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import thitkho.analyticsservice.common.constant.CoreBankingEventConstants;
import thitkho.analyticsservice.common.dto.analytics.TransferMetricsSummary;
import thitkho.analyticsservice.common.dto.external.corebanking.MoneyTransferredEvent;
import thitkho.analyticsservice.common.dto.external.corebanking.TransferFailedEvent;
import thitkho.analyticsservice.repository.InboxRepository;
import thitkho.analyticsservice.repository.TransferMetricsRepository;
import thitkho.analyticsservice.service.AnalyticsService;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

@Slf4j
@Service
public class AnalyticsServiceImpl implements AnalyticsService {
    private final InboxRepository inboxRepository;
    private final TransferMetricsRepository transferMetricsRepository;
    private final TransactionTemplate transactionTemplate;
    private final TransactionTemplate readTransactionTemplate;
    private final Clock clock;

    public AnalyticsServiceImpl(InboxRepository inboxRepository,
                                TransferMetricsRepository transferMetricsRepository,
                                PlatformTransactionManager platformTransactionManager,
                                Clock clock) {
        this.inboxRepository = inboxRepository;
        this.transferMetricsRepository = transferMetricsRepository;
        this.transactionTemplate = new TransactionTemplate(platformTransactionManager);
        this.readTransactionTemplate = new TransactionTemplate(platformTransactionManager);
        this.readTransactionTemplate.setReadOnly(true);
        this.clock = clock;
    }

    @Override
    public boolean handleMoneyTransferred(MoneyTransferredEvent event) {
        ValidatedSuccess validated = validateSuccess(event);
        boolean processed = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            Instant now = clock.instant();
            if (!inboxRepository.recordIfNew(event.eventId(), event.eventType(), now)) {
                return false;
            }
            Instant bucketStart = validated.occurredAt().truncatedTo(ChronoUnit.HOURS);
            transferMetricsRepository.recordSuccess(bucketStart, event.data().currency(), validated.amount(), now);
            return true;
        }));
        if (processed) {
            log.info("Analytics recorded transfer success eventId={} currency={}",
                    event.eventId(), event.data().currency());
        } else {
            log.info("Duplicate event ignored eventId={} eventType={}", event.eventId(), event.eventType());
        }
        return processed;
    }

    @Override
    public boolean handleTransferFailed(TransferFailedEvent event) {
        Instant occurredAt = validateFailure(event);
        boolean processed = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            Instant now = clock.instant();
            if (!inboxRepository.recordIfNew(event.eventId(), event.eventType(), now)) {
                return false;
            }
            Instant bucketStart = occurredAt.truncatedTo(ChronoUnit.HOURS);
            transferMetricsRepository.recordFailure(bucketStart, event.data().currency(),
                    event.data().errorCode(), now);
            return true;
        }));
        if (processed) {
            log.info("Analytics recorded transfer failure eventId={} currency={} errorCode={}",
                    event.eventId(), event.data().currency(), event.data().errorCode());
        } else {
            log.info("Duplicate event ignored eventId={} eventType={}", event.eventId(), event.eventType());
        }
        return processed;
    }

    @Override
    public TransferMetricsSummary getSummary(Instant fromInclusive, Instant toExclusive, String currency) {
        if (fromInclusive == null || toExclusive == null || !toExclusive.isAfter(fromInclusive)) {
            throw new IllegalArgumentException("toExclusive must be strictly after fromInclusive");
        }
        if (currency == null || !currency.matches("^[A-Z]{3}$")) {
            throw new IllegalArgumentException("Currency must be 3 uppercase ASCII letters");
        }
        TransferMetricsRepository.AggregateTotals totals = Objects.requireNonNull(
                readTransactionTemplate.execute(status ->
                        transferMetricsRepository.sumInRange(fromInclusive, toExclusive, currency)));
        long totalCount = totals.successCount() + totals.failureCount();
        BigDecimal errorRate = totalCount == 0
                ? BigDecimal.ZERO.setScale(4, RoundingMode.UNNECESSARY)
                : BigDecimal.valueOf(totals.failureCount())
                        .divide(BigDecimal.valueOf(totalCount), 4, RoundingMode.HALF_UP);
        return new TransferMetricsSummary(fromInclusive, toExclusive, currency,
                totals.successCount(), totals.failureCount(), totalCount, totals.totalAmount(), errorRate);
    }

    private ValidatedSuccess validateSuccess(MoneyTransferredEvent event) {
        if (event == null || event.eventId() == null || event.occurredAt() == null || event.data() == null
                || !CoreBankingEventConstants.MONEY_TRANSFERRED_EVENT.equals(event.eventType())
                || event.schemaVersion() != CoreBankingEventConstants.SUPPORTED_SCHEMA_VERSION
                || Objects.isNull(event.data().transactionId())
                || event.data().amount() == null || event.data().currency() == null
                || !event.data().currency().matches("^[A-Z]{3}$")) {
            throw new IllegalArgumentException("Malformed or unsupported MoneyTransferred event");
        }
        try {
            BigDecimal amount = new BigDecimal(event.data().amount());
            Instant occurredAt = Instant.parse(event.occurredAt());
            if (amount.signum() <= 0) {
                throw new IllegalArgumentException("Transfer amount must be positive");
            }
            return new ValidatedSuccess(amount, occurredAt);
        } catch (NumberFormatException | DateTimeParseException exception) {
            throw new IllegalArgumentException("Invalid amount or occurredAt in MoneyTransferred event", exception);
        }
    }

    private Instant validateFailure(TransferFailedEvent event) {
        if (event == null || event.eventId() == null || event.occurredAt() == null || event.data() == null
                || !CoreBankingEventConstants.TRANSFER_FAILED_EVENT.equals(event.eventType())
                || event.schemaVersion() != CoreBankingEventConstants.SUPPORTED_SCHEMA_VERSION
                || event.data().currency() == null || !event.data().currency().matches("^[A-Z]{3}$")
                || event.data().errorCode() == null || event.data().errorCode().isBlank()) {
            throw new IllegalArgumentException("Malformed or unsupported TransferFailed event");
        }
        try {
            return Instant.parse(event.occurredAt());
        } catch (DateTimeParseException exception) {
            throw new IllegalArgumentException("Invalid occurredAt in TransferFailed event", exception);
        }
    }

    private record ValidatedSuccess(BigDecimal amount, Instant occurredAt) {
    }
}
