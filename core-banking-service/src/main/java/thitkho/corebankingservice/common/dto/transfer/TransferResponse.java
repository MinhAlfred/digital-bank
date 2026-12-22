package thitkho.corebankingservice.common.dto.transfer;

import thitkho.corebankingservice.domain.transfer.TransferStatus;

import java.time.Instant;
import java.util.UUID;

public record TransferResponse(
        UUID id,
        UUID fromAccountId,
        UUID toAccountId,
        String amount,
        String currency,
        String description,
        TransferStatus status,
        Instant createdAt) {
}
