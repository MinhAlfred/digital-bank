package thitkho.corebankingservice.domain.outbox;

import java.time.Instant;
import java.util.UUID;

/** A claimed outbox row ready to be sent to Kafka. */
public record OutboxMessage(UUID id, String topic, String eventKey, String eventType, String payload, int attempts,
                            Instant createdAt) {
}
