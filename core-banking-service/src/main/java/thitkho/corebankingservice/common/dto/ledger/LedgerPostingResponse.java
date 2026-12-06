package thitkho.corebankingservice.common.dto.ledger;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record LedgerPostingResponse(UUID id, String currency, String reason, Instant createdAt,
                                    List<LedgerEntryResponse> entries) {
    public LedgerPostingResponse {
        entries = List.copyOf(entries);
    }
}
