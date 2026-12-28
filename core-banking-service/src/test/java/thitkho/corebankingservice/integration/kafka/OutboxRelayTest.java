package thitkho.corebankingservice.integration.kafka;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import thitkho.corebankingservice.config.OutboxProperties;
import thitkho.corebankingservice.domain.outbox.OutboxMessage;
import thitkho.corebankingservice.repository.OutboxRepository;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
class OutboxRelayTest {
    private static final Instant NOW = Instant.parse("2026-12-23T00:00:00Z");

    @Mock private OutboxRepository outboxRepository;
    @Mock private KafkaTemplate<String, String> kafkaTemplate;

    private final OutboxProperties outboxProperties = new OutboxProperties(50, Duration.ofSeconds(60),
            Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ofSeconds(30));
    private OutboxRelay outboxRelay;
    private OutboxMessage first;
    private OutboxMessage second;

    @BeforeEach
    void setUp() {
        outboxRelay = new OutboxRelay(outboxRepository, kafkaTemplate, outboxProperties,
                Clock.fixed(NOW, ZoneOffset.UTC));
        first = message("a", 1);
        second = message("b", 1);
    }

    @Test
    void publishPending_sendsInOrderWithIdentityHeadersAndMarksEachPublished() {
        given(outboxRepository.claimDue(NOW, NOW.plusSeconds(60), 50)).willReturn(List.of(first, second));
        given(kafkaTemplate.send(any(ProducerRecord.class))).willReturn(CompletableFuture.completedFuture(
                (SendResult<String, String>) null));

        assertThat(outboxRelay.publishPending()).isEqualTo(2);

        ArgumentCaptor<ProducerRecord<String, String>> records = ArgumentCaptor.forClass(ProducerRecord.class);
        then(kafkaTemplate).should(org.mockito.Mockito.times(2)).send(records.capture());
        ProducerRecord<String, String> sent = records.getAllValues().getFirst();
        assertThat(sent.topic()).isEqualTo("topic");
        assertThat(sent.key()).isEqualTo("key-a");
        assertThat(sent.value()).isEqualTo("{\"n\":\"a\"}");
        assertThat(new String(sent.headers().lastHeader("event-id").value(), StandardCharsets.UTF_8))
                .isEqualTo(first.id().toString());
        assertThat(new String(sent.headers().lastHeader("event-type").value(), StandardCharsets.UTF_8))
                .isEqualTo("MoneyTransferred");
        then(outboxRepository).should().markPublished(first.id(), NOW);
        then(outboxRepository).should().markPublished(second.id(), NOW);
    }

    @Test
    void publishPending_brokerFailure_keepsRowPendingWithBackoffAndReleasesRemainder() {
        OutboxMessage retried = message("a", 3);
        given(outboxRepository.claimDue(NOW, NOW.plusSeconds(60), 50)).willReturn(List.of(retried, second));
        given(kafkaTemplate.send(any(ProducerRecord.class)))
                .willReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        assertThat(outboxRelay.publishPending()).isZero();

        // Attempt 3 backs off 1s * 2^2, and the unsent second event goes straight back to the queue.
        then(outboxRepository).should().markFailed(eq(retried.id()), eq(NOW.plusSeconds(4)), startsWith("ExecutionException"));
        then(outboxRepository).should().release(List.of(second.id()), NOW);
        then(outboxRepository).should(never()).markPublished(any(), any());
    }

    @Test
    void publishPending_backoffIsCapped() {
        OutboxMessage hopeless = message("a", 40);
        given(outboxRepository.claimDue(NOW, NOW.plusSeconds(60), 50)).willReturn(List.of(hopeless));
        given(kafkaTemplate.send(any(ProducerRecord.class)))
                .willReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        outboxRelay.publishPending();

        then(outboxRepository).should().markFailed(eq(hopeless.id()), eq(NOW.plusSeconds(30)), any());
    }

    @Test
    void publishPending_nothingDue_doesNotTouchKafka() {
        given(outboxRepository.claimDue(NOW, NOW.plusSeconds(60), 50)).willReturn(List.of());

        assertThat(outboxRelay.publishPending()).isZero();

        then(kafkaTemplate).shouldHaveNoInteractions();
        then(outboxRepository).should(never()).release(any(), any());
        then(outboxRepository).should(never()).markFailed(any(), any(), any());
        then(outboxRepository).should(never()).markPublished(any(), any());
        then(outboxRepository).should().claimDue(any(), any(), anyInt());
    }

    private OutboxMessage message(String name, int attempts) {
        return new OutboxMessage(UUID.randomUUID(), "topic", "key-" + name, "MoneyTransferred",
                "{\"n\":\"" + name + "\"}", attempts, NOW.minusSeconds(10));
    }
}
