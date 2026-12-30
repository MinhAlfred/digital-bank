package thitkho.frauddetectionservice.service.impl;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import thitkho.frauddetectionservice.common.constant.CoreBankingEventConstants;
import thitkho.frauddetectionservice.common.dto.external.corebanking.MoneyTransferredEvent;
import thitkho.frauddetectionservice.config.FraudDetectionProperties;
import thitkho.frauddetectionservice.domain.FraudRuleCode;
import thitkho.frauddetectionservice.domain.FraudSeverity;
import thitkho.frauddetectionservice.repository.FraudAlertRepository;
import thitkho.frauddetectionservice.repository.FraudObservationRepository;
import thitkho.frauddetectionservice.repository.InboxRepository;
import thitkho.frauddetectionservice.service.FraudDetectionService;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Slf4j
@Service
public class FraudDetectionServiceImpl implements FraudDetectionService {
    private final InboxRepository inboxRepository;
    private final FraudObservationRepository fraudObservationRepository;
    private final FraudAlertRepository fraudAlertRepository;
    private final FraudDetectionProperties fraudDetectionProperties;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    public FraudDetectionServiceImpl(InboxRepository inboxRepository,
                                     FraudObservationRepository fraudObservationRepository,
                                     FraudAlertRepository fraudAlertRepository,
                                     FraudDetectionProperties fraudDetectionProperties,
                                     PlatformTransactionManager platformTransactionManager,
                                     Clock clock) {
        this.inboxRepository = inboxRepository;
        this.fraudObservationRepository = fraudObservationRepository;
        this.fraudAlertRepository = fraudAlertRepository;
        this.fraudDetectionProperties = fraudDetectionProperties;
        this.transactionTemplate = new TransactionTemplate(platformTransactionManager);
        this.clock = clock;
    }

    @Override
    public boolean evaluateMoneyTransferred(MoneyTransferredEvent event) {
        ValidatedTransfer transfer = validate(event);
        List<FraudRuleCode> triggeredRules = new ArrayList<>();

        boolean processed = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            Instant now = clock.instant();
            if (!inboxRepository.recordIfNew(event.eventId(), event.eventType(), now)) {
                return false;
            }
            MoneyTransferredEvent.Data data = event.data();
            fraudObservationRepository.recordTransfer(event.eventId(), data.transactionId(), data.fromCustomerId(),
                    data.fromAccountId(), data.toCustomerId(), data.toAccountId(),
                    transfer.amount(), data.currency(), transfer.occurredAt());

            BigDecimal amountThreshold = fraudDetectionProperties.highAmountThreshold(data.currency());
            if (amountThreshold != null && transfer.amount().compareTo(amountThreshold) >= 0) {
                fraudAlertRepository.insert(event.eventId(), data.transactionId(), data.fromCustomerId(),
                        data.fromAccountId(), data.toAccountId(), FraudRuleCode.HIGH_AMOUNT, FraudSeverity.HIGH,
                        "Transfer amount " + transfer.amount().toPlainString() + " " + data.currency()
                                + " met or exceeded threshold " + amountThreshold.toPlainString(),
                        transfer.occurredAt(), now);
                triggeredRules.add(FraudRuleCode.HIGH_AMOUNT);
            }

            Instant velocityStart = transfer.occurredAt().minus(fraudDetectionProperties.velocityWindow());
            long transferCount = fraudObservationRepository.countTransfersInWindow(
                    data.fromCustomerId(), velocityStart, transfer.occurredAt());
            if (transferCount >= fraudDetectionProperties.velocityMaxTransfers()) {
                fraudAlertRepository.insert(event.eventId(), data.transactionId(), data.fromCustomerId(),
                        data.fromAccountId(), data.toAccountId(), FraudRuleCode.HIGH_VELOCITY, FraudSeverity.MEDIUM,
                        transferCount + " transfers within " + fraudDetectionProperties.velocityWindow(),
                        transfer.occurredAt(), now);
                triggeredRules.add(FraudRuleCode.HIGH_VELOCITY);
            }

            if (!data.fromCustomerId().equals(data.toCustomerId())) {
                Instant recipientStart = transfer.occurredAt().minus(fraudDetectionProperties.recipientWindow());
                long distinctRecipients = fraudObservationRepository.countDistinctExternalRecipientsInWindow(
                        data.fromCustomerId(), recipientStart, transfer.occurredAt());
                if (distinctRecipients >= fraudDetectionProperties.maxDistinctRecipients()) {
                    fraudAlertRepository.insert(event.eventId(), data.transactionId(), data.fromCustomerId(),
                            data.fromAccountId(), data.toAccountId(), FraudRuleCode.MANY_RECIPIENTS, FraudSeverity.HIGH,
                            distinctRecipients + " distinct external recipients within "
                                    + fraudDetectionProperties.recipientWindow(),
                            transfer.occurredAt(), now);
                    triggeredRules.add(FraudRuleCode.MANY_RECIPIENTS);
                }
            }
            return true;
        }));

        if (processed) {
            if (triggeredRules.isEmpty()) {
                log.debug("Fraud evaluation cleared eventId={}", event.eventId());
            } else {
                log.warn("Fraud alert raised eventId={} customerId={} rules={}",
                        event.eventId(), event.data().fromCustomerId(), triggeredRules);
            }
        } else {
            log.info("Duplicate event ignored eventId={} eventType={}", event.eventId(), event.eventType());
        }
        return processed;
    }

    private ValidatedTransfer validate(MoneyTransferredEvent event) {
        if (event == null || event.eventId() == null || event.occurredAt() == null || event.data() == null
                || !CoreBankingEventConstants.MONEY_TRANSFERRED_EVENT.equals(event.eventType())
                || event.schemaVersion() != CoreBankingEventConstants.SUPPORTED_SCHEMA_VERSION
                || Objects.isNull(event.data().transactionId())
                || Objects.isNull(event.data().fromAccountId()) || Objects.isNull(event.data().toAccountId())
                || Objects.isNull(event.data().fromCustomerId()) || Objects.isNull(event.data().toCustomerId())
                || event.data().amount() == null || event.data().currency() == null
                || !event.data().currency().matches("^[A-Z]{3}$")) {
            throw new IllegalArgumentException("Malformed or unsupported MoneyTransferred event");
        }
        BigDecimal amount;
        Instant occurredAt;
        try {
            amount = new BigDecimal(event.data().amount());
            occurredAt = Instant.parse(event.occurredAt());
        } catch (NumberFormatException | DateTimeParseException exception) {
            throw new IllegalArgumentException("Invalid amount or occurredAt in MoneyTransferred event", exception);
        }
        if (amount.signum() <= 0) {
            throw new IllegalArgumentException("Transfer amount must be positive");
        }
        return new ValidatedTransfer(amount, occurredAt);
    }

    private record ValidatedTransfer(BigDecimal amount, Instant occurredAt) {
    }
}
