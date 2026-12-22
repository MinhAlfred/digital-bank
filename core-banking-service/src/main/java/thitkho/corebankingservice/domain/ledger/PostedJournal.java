package thitkho.corebankingservice.domain.ledger;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record PostedJournal(UUID id, String currency, int minorUnit, String reason, Instant createdAt,
                            List<LedgerLine> lines) {
    public PostedJournal {
        lines = List.copyOf(lines);
    }
}
