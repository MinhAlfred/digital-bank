package thitkho.frauddetectionservice.common.dto.external.corebanking;

import java.util.UUID;

/** Core Banking's MoneyTransferred contract (schema v1). Unknown fields are ignored so Core can add fields. */
public record MoneyTransferredEvent(UUID eventId, String eventType, int schemaVersion, String occurredAt,
                                    UUID aggregateId, Data data) {
    public record Data(UUID transactionId, UUID fromAccountId, UUID toAccountId, UUID fromCustomerId,
                       UUID toCustomerId, String amount, String currency) {
    }
}
