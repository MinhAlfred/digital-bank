package thitkho.corebankingservice.common.dto.ledger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public record PostLedgerRequest(String idempotencyKey, String currency, String reason,
                                List<LedgerEntryRequest> entries) {
    public PostLedgerRequest {
        // Preserve invalid null elements for service validation while taking an immutable snapshot.
        if (entries != null) {
            entries = Collections.unmodifiableList(new ArrayList<>(entries));
        }
    }
}
