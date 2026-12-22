package thitkho.corebankingservice.domain.transfer;

import java.time.Instant;
import java.util.UUID;

public record TransferResult(
        UUID id,
        UUID fromAccountId,
        UUID toAccountId,
        String amount,
        String currency,
        String description,
        TransferStatus status,
        Instant createdAt) {
}
