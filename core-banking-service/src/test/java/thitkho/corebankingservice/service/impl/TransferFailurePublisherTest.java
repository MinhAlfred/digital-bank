package thitkho.corebankingservice.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import thitkho.corebankingservice.common.dto.transfer.CreateTransferRequest;
import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.common.exception.ErrorCode;
import thitkho.corebankingservice.domain.outbox.OutboxEventDraft;
import thitkho.corebankingservice.repository.OutboxRepository;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class TransferFailurePublisherTest {
    private final Instant now = Instant.parse("2026-12-28T00:00:00Z");
    private final UUID customerId = UUID.randomUUID();
    private final CreateTransferRequest request = new CreateTransferRequest(UUID.randomUUID(), UUID.randomUUID(),
            new BigDecimal("500"), "VND", "Test");

    @Mock private OutboxRepository outboxRepository;

    private TransferFailurePublisher publisher() {
        return new TransferFailurePublisher(new OutboxEventFactory(), outboxRepository,
                Clock.fixed(now, ZoneOffset.UTC));
    }

    @Test
    void publish_businessFailure_appendsOneTransferFailedEventWithTheErrorCode() {
        publisher().publish(customerId, request, new BusinessException(ErrorCode.INSUFFICIENT_FUNDS));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<OutboxEventDraft>> drafts = ArgumentCaptor.forClass(List.class);
        then(outboxRepository).should().append(drafts.capture(), org.mockito.ArgumentMatchers.eq(now));
        assertThat(drafts.getValue()).singleElement().satisfies(draft -> {
            assertThat(draft.eventType()).isEqualTo("TransferFailed");
            assertThat(draft.payload()).contains("INSUFFICIENT_FUNDS");
        });
    }

    @Test
    void publish_idempotencyConflict_isAClientContractErrorAndNotAFailedTransfer() {
        publisher().publish(customerId, request, new BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT));

        verifyNoInteractions(outboxRepository);
    }

    @Test
    void publish_outboxUnavailable_isSwallowedSoTheClientStillSeesTheBusinessError() {
        willThrow(new IllegalStateException("database down")).given(outboxRepository).append(any(), any());

        publisher().publish(customerId, request, new BusinessException(ErrorCode.INSUFFICIENT_FUNDS));

        then(outboxRepository).should().append(any(), any());
    }
}
