package thitkho.corebankingservice.common.dto.event;

import java.util.UUID;

public record TransactionReversedData(UUID reversalTransactionId, UUID originalTransactionId, String currency,
                                      String reason) {
}
