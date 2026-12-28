package thitkho.corebankingservice.common.dto.event;

import java.util.UUID;

/** Wire envelope shared by every Core event; {@code eventId} is the consumer deduplication key. */
public record EventEnvelope<T>(UUID eventId, String eventType, int schemaVersion, String occurredAt,
                               UUID aggregateId, T data) {
}
