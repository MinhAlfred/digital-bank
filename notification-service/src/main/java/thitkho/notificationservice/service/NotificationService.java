package thitkho.notificationservice.service;

import thitkho.notificationservice.common.dto.external.corebanking.MoneyTransferredEvent;

public interface NotificationService {
    /**
     * Creates the sender and receiver notifications for a transfer. Safe under at-least-once delivery.
     *
     * @return {@code true} if the event was processed now, {@code false} if it was already processed earlier
     * @throws IllegalArgumentException if the event is malformed or has an unsupported schema version
     */
    boolean handleMoneyTransferred(MoneyTransferredEvent event);
}
