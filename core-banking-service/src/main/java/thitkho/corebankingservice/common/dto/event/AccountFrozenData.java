package thitkho.corebankingservice.common.dto.event;

import java.util.UUID;

public record AccountFrozenData(UUID accountId, UUID customerId, String reason) {
}
