package thitkho.corebankingservice.domain.ledger;

import java.util.UUID;

public record PostingReceipt(UUID transactionId, String fingerprint) {
}
