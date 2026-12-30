package thitkho.frauddetectionservice.service;

import thitkho.frauddetectionservice.common.dto.external.corebanking.MoneyTransferredEvent;

public interface FraudDetectionService {
    /**
     * Evaluates fraud rules for a committed transfer event with inbox deduplication.
     *
     * @param event wire event emitted by Core Banking
     * @return {@code true} if newly evaluated, {@code false} if already processed (redelivery)
     * @throws IllegalArgumentException if the event envelope or payload is malformed/unsupported
     */
    boolean evaluateMoneyTransferred(MoneyTransferredEvent event);
}
