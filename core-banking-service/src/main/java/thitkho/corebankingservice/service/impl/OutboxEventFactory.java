package thitkho.corebankingservice.service.impl;

import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import thitkho.corebankingservice.common.constant.OutboxConstants;
import thitkho.corebankingservice.common.dto.event.AccountFrozenData;
import thitkho.corebankingservice.common.dto.event.EventEnvelope;
import thitkho.corebankingservice.common.dto.event.MoneyDepositedData;
import thitkho.corebankingservice.common.dto.event.MoneyTransferredData;
import thitkho.corebankingservice.common.dto.event.TransactionReversedData;
import thitkho.corebankingservice.common.dto.event.TransferFailedData;
import thitkho.corebankingservice.domain.ledger.EntrySide;
import thitkho.corebankingservice.domain.ledger.LedgerAccount;
import thitkho.corebankingservice.domain.ledger.LedgerLine;
import thitkho.corebankingservice.domain.ledger.PostedJournal;
import thitkho.corebankingservice.domain.outbox.OutboxEventDraft;
import thitkho.corebankingservice.domain.outbox.OutboxEventType;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.UUID;

/** Creates serialized outbox drafts. Payloads carry identifiers and amounts only, never names or contact data. */
@Component
public class OutboxEventFactory {
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    public OutboxEventDraft moneyTransferred(PostedJournal journal, LedgerAccount source, LedgerAccount destination) {
        BigDecimal amount = journal.lines().stream()
                .filter(line -> line.side() == EntrySide.DEBIT && line.accountId().equals(source.id()))
                .map(LedgerLine::amount).findFirst()
                .orElseThrow(() -> new IllegalStateException("Transfer journal has no debit line for the source"));
        return draft(OutboxEventType.MONEY_TRANSFERRED, journal.id(), journal.id().toString(), journal.createdAt(),
                new MoneyTransferredData(journal.id(), source.id(), destination.id(), source.customerId(),
                        destination.customerId(), format(amount, journal.minorUnit()), journal.currency()));
    }

    /** One event per rejected attempt; the key is the source account so its attempts stay ordered on a partition. */
    public OutboxEventDraft transferFailed(UUID customerId, UUID fromAccountId, UUID toAccountId, BigDecimal amount,
                                           String currency, String errorCode, Instant occurredAt) {
        UUID attemptId = UUID.randomUUID();
        BigDecimal plainAmount = amount.stripTrailingZeros();
        if (plainAmount.scale() < 0) {
            plainAmount = plainAmount.setScale(0);
        }
        return draft(OutboxEventType.TRANSFER_FAILED, attemptId, fromAccountId.toString(), occurredAt,
                new TransferFailedData(attemptId, customerId, fromAccountId, toAccountId,
                        plainAmount.toPlainString(), currency, errorCode));
    }

    public OutboxEventDraft moneyDeposited(PostedJournal journal, LedgerAccount account, BigDecimal amount) {
        return draft(OutboxEventType.MONEY_DEPOSITED, journal.id(), account.id().toString(), journal.createdAt(),
                new MoneyDepositedData(journal.id(), account.id(), account.customerId(),
                        format(amount, journal.minorUnit()), journal.currency()));
    }

    public OutboxEventDraft accountFrozen(LedgerAccount account, String reason, Instant occurredAt) {
        return draft(OutboxEventType.ACCOUNT_FROZEN, account.id(), account.id().toString(), occurredAt,
                new AccountFrozenData(account.id(), account.customerId(), reason));
    }

    public OutboxEventDraft transactionReversed(UUID reversalId, UUID originalId, String currency, String reason,
                                                Instant occurredAt) {
        return draft(OutboxEventType.TRANSACTION_REVERSED, reversalId, originalId.toString(), occurredAt,
                new TransactionReversedData(reversalId, originalId, currency, reason));
    }

    private OutboxEventDraft draft(OutboxEventType type, UUID aggregateId, String eventKey, Instant occurredAt,
                                   Object data) {
        UUID eventId = UUID.randomUUID();
        String payload = jsonMapper.writeValueAsString(new EventEnvelope<>(eventId, type.eventName(),
                OutboxConstants.EVENT_SCHEMA_VERSION, occurredAt.toString(), aggregateId, data));
        return new OutboxEventDraft(eventId, type.aggregateType(), aggregateId, type.eventName(), type.topic(),
                eventKey, payload);
    }

    private String format(BigDecimal amount, int minorUnit) {
        return amount.setScale(minorUnit, RoundingMode.UNNECESSARY).toPlainString();
    }
}
