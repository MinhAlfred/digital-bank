package thitkho.corebankingservice.service.impl;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import thitkho.corebankingservice.common.dto.transfer.CreateTransferRequest;
import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.common.exception.ErrorCode;
import thitkho.corebankingservice.domain.outbox.OutboxEventDraft;
import thitkho.corebankingservice.repository.OutboxRepository;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Records a rejected transfer attempt in the outbox so Analytics can compute a failure rate.
 * <p>
 * The ledger transaction has already rolled back, so the event is appended outside it, in its own autocommit
 * statement. That is best effort by design: a failure here is logged and never replaces the business error the
 * client must see. Idempotency-key misuse is a client contract error, not a failed transfer, so it is not recorded.
 */
@Slf4j
@Component
public class TransferFailurePublisher {
    private final OutboxEventFactory outboxEventFactory;
    private final OutboxRepository outboxRepository;
    private final Clock clock;

    public TransferFailurePublisher(OutboxEventFactory outboxEventFactory, OutboxRepository outboxRepository,
                                    Clock clock) {
        this.outboxEventFactory = outboxEventFactory;
        this.outboxRepository = outboxRepository;
        this.clock = clock;
    }

    public void publish(UUID customerId, CreateTransferRequest request, BusinessException failure) {
        if (ErrorCode.IDEMPOTENCY_CONFLICT.name().equals(failure.getErrorCode())) {
            return;
        }
        try {
            Instant now = clock.instant();
            OutboxEventDraft draft = outboxEventFactory.transferFailed(customerId, request.fromAccountId(),
                    request.toAccountId(), request.amount(), request.currency(), failure.getErrorCode(), now);
            outboxRepository.append(List.of(draft), now);
        } catch (RuntimeException exception) {
            log.warn("Could not record TransferFailed event errorCode={}", failure.getErrorCode(), exception);
        }
    }
}
