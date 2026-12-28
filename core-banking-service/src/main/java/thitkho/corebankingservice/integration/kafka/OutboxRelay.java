package thitkho.corebankingservice.integration.kafka;

import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import thitkho.corebankingservice.common.constant.OutboxConstants;
import thitkho.corebankingservice.config.OutboxProperties;
import thitkho.corebankingservice.domain.outbox.OutboxMessage;
import thitkho.corebankingservice.repository.OutboxRepository;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Publishes committed outbox rows to Kafka. Broker I/O never happens inside a database transaction: rows are leased
 * with one short statement, sent, then marked. A crash anywhere after the business commit only delays publication;
 * once the lease expires the row is sent again, so delivery is at-least-once and consumers must deduplicate.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "app.outbox.relay-enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelay {
    private final OutboxRepository outboxRepository;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final OutboxProperties outboxProperties;
    private final Clock clock;

    public OutboxRelay(OutboxRepository outboxRepository, KafkaTemplate<String, String> kafkaTemplate,
                       OutboxProperties outboxProperties, Clock clock) {
        this.outboxRepository = outboxRepository;
        this.kafkaTemplate = kafkaTemplate;
        this.outboxProperties = outboxProperties;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.outbox.poll-interval:PT1S}")
    void poll() {
        try {
            publishPending();
        } catch (RuntimeException exception) {
            // Typically the database is unavailable; the next poll retries and nothing was lost.
            log.warn("Outbox relay poll failed", exception);
        }
    }

    /** Publishes one batch and returns how many events reached Kafka. Stops at the first failure to keep order. */
    public int publishPending() {
        Instant now = clock.instant();
        Instant leaseUntil = now.plus(outboxProperties.lease());
        List<OutboxMessage> batch = outboxRepository.claimDue(now, leaseUntil, outboxProperties.batchSize());
        int published = 0;
        for (int index = 0; index < batch.size(); index++) {
            OutboxMessage message = batch.get(index);
            if (clock.instant().plus(sendBudget()).isAfter(leaseUntil)) {
                releaseFrom(batch, index);
                break;
            }
            try {
                send(message);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                releaseFrom(batch, index);
                break;
            } catch (ExecutionException | TimeoutException | RuntimeException exception) {
                outboxRepository.markFailed(message.id(), clock.instant().plus(backoff(message.attempts())),
                        exception.getClass().getSimpleName() + ": " + exception.getMessage());
                releaseFrom(batch, index + 1);
                log.warn("Outbox publish failed eventId={} eventType={} attempt={}", message.id(),
                        message.eventType(), message.attempts(), exception);
                break;
            }
            outboxRepository.markPublished(message.id(), clock.instant());
            published++;
        }
        return published;
    }

    private void send(OutboxMessage message) throws InterruptedException, ExecutionException, TimeoutException {
        ProducerRecord<String, String> record = new ProducerRecord<>(message.topic(), message.eventKey(),
                message.payload());
        record.headers().add(OutboxConstants.EVENT_ID_HEADER, message.id().toString().getBytes(StandardCharsets.UTF_8));
        record.headers().add(OutboxConstants.EVENT_TYPE_HEADER, message.eventType().getBytes(StandardCharsets.UTF_8));
        kafkaTemplate.send(record).get(outboxProperties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
    }

    private void releaseFrom(List<OutboxMessage> batch, int fromIndex) {
        outboxRepository.release(batch.subList(fromIndex, batch.size()).stream().map(OutboxMessage::id).toList(),
                clock.instant());
    }

    /** One send may block on metadata for up to the producer's max.block.ms and then wait for the acknowledgement. */
    private Duration sendBudget() {
        return outboxProperties.sendTimeout().multipliedBy(2);
    }

    private Duration backoff(int attempts) {
        int exponent = Math.min(Math.max(attempts - 1, 0), OutboxConstants.MAX_BACKOFF_EXPONENT);
        Duration delay = outboxProperties.initialBackoff().multipliedBy(1L << exponent);
        return delay.compareTo(outboxProperties.maxBackoff()) > 0 ? outboxProperties.maxBackoff() : delay;
    }
}
