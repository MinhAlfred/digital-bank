package thitkho.analyticsservice.common.dto.external.corebanking;

import java.util.UUID;

/** Core Banking's TransferFailed contract (schema v1). Unknown fields are ignored so Core can add fields. */
public record TransferFailedEvent(UUID eventId, String eventType, int schemaVersion, String occurredAt,
                                  UUID aggregateId, Data data) {
    public record Data(UUID attemptId, UUID customerId, UUID fromAccountId, UUID toAccountId,
                       String amount, String currency, String errorCode) {
    }
}
