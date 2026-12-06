package thitkho.corebankingservice.common.dto.ledger;

import thitkho.corebankingservice.domain.ledger.EntrySide;

import java.math.BigDecimal;
import java.util.UUID;

public record LedgerEntryResponse(UUID accountId, EntrySide side, BigDecimal amount) {
}
