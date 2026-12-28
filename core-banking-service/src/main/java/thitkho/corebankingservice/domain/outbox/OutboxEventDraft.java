package thitkho.corebankingservice.domain.outbox;

import java.util.UUID;

/** An event to append to the outbox inside the caller's local transaction. */
public record OutboxEventDraft(UUID id, String aggregateType, UUID aggregateId, String eventType, String topic,
                               String eventKey, String payload) {
}
