package thitkho.corebankingservice.service.impl;

import org.junit.jupiter.api.Test;
import thitkho.corebankingservice.domain.ledger.AccountingClass;
import thitkho.corebankingservice.domain.ledger.EntrySide;
import thitkho.corebankingservice.domain.ledger.LedgerAccount;
import thitkho.corebankingservice.domain.ledger.LedgerLine;
import thitkho.corebankingservice.domain.ledger.PostedJournal;
import thitkho.corebankingservice.domain.outbox.OutboxEventDraft;
import thitkho.corebankingservice.model.enums.AccountStatus;
import thitkho.corebankingservice.model.enums.AccountType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class OutboxEventFactoryTest {
    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final OutboxEventFactory outboxEventFactory = new OutboxEventFactory();
    private final UUID journalId = UUID.fromString("30000000-0000-0000-0000-000000000001");
    private final Instant occurredAt = Instant.parse("2026-12-23T01:02:03Z");
    private final LedgerAccount source = account("20000000-0000-0000-0000-000000000001",
            "10000000-0000-0000-0000-000000000001");
    private final LedgerAccount destination = account("20000000-0000-0000-0000-000000000002",
            "10000000-0000-0000-0000-000000000002");

    @Test
    void moneyTransferred_carriesIdentifiersScaledAmountAndStableEnvelope() {
        PostedJournal journal = new PostedJournal(journalId, "USD", 2, "Lunch", occurredAt, List.of(
                new LedgerLine(source.id(), EntrySide.DEBIT, new BigDecimal("12.3")),
                new LedgerLine(destination.id(), EntrySide.CREDIT, new BigDecimal("12.3"))));

        OutboxEventDraft draft = outboxEventFactory.moneyTransferred(journal, source, destination);

        assertThat(draft.eventType()).isEqualTo("MoneyTransferred");
        assertThat(draft.topic()).isEqualTo("core-banking.money-transferred.v1");
        assertThat(draft.aggregateType()).isEqualTo("TRANSACTION");
        assertThat(draft.aggregateId()).isEqualTo(journalId);
        assertThat(draft.eventKey()).isEqualTo(journalId.toString());
        JsonNode event = jsonMapper.readTree(draft.payload());
        assertThat(event.get("eventId").asString()).isEqualTo(draft.id().toString());
        assertThat(event.get("eventType").asString()).isEqualTo("MoneyTransferred");
        assertThat(event.get("schemaVersion").asInt()).isEqualTo(1);
        assertThat(event.get("occurredAt").asString()).isEqualTo("2026-12-23T01:02:03Z");
        JsonNode data = event.get("data");
        assertThat(data.get("transactionId").asString()).isEqualTo(journalId.toString());
        assertThat(data.get("fromAccountId").asString()).isEqualTo(source.id().toString());
        assertThat(data.get("toAccountId").asString()).isEqualTo(destination.id().toString());
        assertThat(data.get("fromCustomerId").asString()).isEqualTo(source.customerId().toString());
        assertThat(data.get("toCustomerId").asString()).isEqualTo(destination.customerId().toString());
        assertThat(data.get("amount").asString()).isEqualTo("12.30");
        assertThat(data.get("currency").asString()).isEqualTo("USD");
    }

    @Test
    void everyDraftGetsItsOwnEventId() {
        PostedJournal journal = new PostedJournal(journalId, "VND", 0, "Rent", occurredAt, List.of(
                new LedgerLine(source.id(), EntrySide.DEBIT, new BigDecimal("100000")),
                new LedgerLine(destination.id(), EntrySide.CREDIT, new BigDecimal("100000"))));

        assertThat(outboxEventFactory.moneyTransferred(journal, source, destination).id())
                .isNotEqualTo(outboxEventFactory.moneyTransferred(journal, source, destination).id());
    }

    @Test
    void moneyDeposited_keysByAccountAndScalesAmount() {
        PostedJournal journal = new PostedJournal(journalId, "VND", 0, "Cash in", occurredAt, List.of(
                new LedgerLine(destination.id(), EntrySide.CREDIT, new BigDecimal("50000.0000"))));

        OutboxEventDraft draft = outboxEventFactory.moneyDeposited(journal, destination,
                new BigDecimal("50000.0000"));

        assertThat(draft.eventType()).isEqualTo("MoneyDeposited");
        assertThat(draft.topic()).isEqualTo("core-banking.money-deposited.v1");
        assertThat(draft.eventKey()).isEqualTo(destination.id().toString());
        JsonNode data = jsonMapper.readTree(draft.payload()).get("data");
        assertThat(data.get("accountId").asString()).isEqualTo(destination.id().toString());
        assertThat(data.get("amount").asString()).isEqualTo("50000");
    }

    @Test
    void accountFrozen_isAnAccountAggregateEvent() {
        OutboxEventDraft draft = outboxEventFactory.accountFrozen(source, "FRAUD_SUSPECTED", occurredAt);

        assertThat(draft.eventType()).isEqualTo("AccountFrozen");
        assertThat(draft.topic()).isEqualTo("core-banking.account-frozen.v1");
        assertThat(draft.aggregateType()).isEqualTo("ACCOUNT");
        assertThat(draft.aggregateId()).isEqualTo(source.id());
        JsonNode data = jsonMapper.readTree(draft.payload()).get("data");
        assertThat(data.get("customerId").asString()).isEqualTo(source.customerId().toString());
        assertThat(data.get("reason").asString()).isEqualTo("FRAUD_SUSPECTED");
    }

    @Test
    void transactionReversed_linksReversalToOriginalAndKeysByOriginal() {
        UUID originalId = UUID.fromString("30000000-0000-0000-0000-000000000009");

        OutboxEventDraft draft = outboxEventFactory.transactionReversed(journalId, originalId, "VND",
                "Duplicate charge", occurredAt);

        assertThat(draft.eventType()).isEqualTo("TransactionReversed");
        assertThat(draft.topic()).isEqualTo("core-banking.transaction-reversed.v1");
        assertThat(draft.eventKey()).isEqualTo(originalId.toString());
        JsonNode data = jsonMapper.readTree(draft.payload()).get("data");
        assertThat(data.get("reversalTransactionId").asString()).isEqualTo(journalId.toString());
        assertThat(data.get("originalTransactionId").asString()).isEqualTo(originalId.toString());
    }

    @Test
    void transferFailed_carriesAttemptContextAndKeysBySourceAccount() {
        UUID customerId = source.customerId();

        OutboxEventDraft draft = outboxEventFactory.transferFailed(customerId, source.id(), destination.id(),
                new BigDecimal("900000.00"), "VND", "INSUFFICIENT_FUNDS", occurredAt);

        assertThat(draft.eventType()).isEqualTo("TransferFailed");
        assertThat(draft.topic()).isEqualTo("core-banking.transfer-failed.v1");
        assertThat(draft.aggregateType()).isEqualTo("TRANSFER_ATTEMPT");
        assertThat(draft.eventKey()).isEqualTo(source.id().toString());
        JsonNode event = jsonMapper.readTree(draft.payload());
        assertThat(event.get("eventId").asString()).isEqualTo(draft.id().toString());
        assertThat(event.get("aggregateId").asString()).isEqualTo(draft.aggregateId().toString());
        JsonNode data = event.get("data");
        assertThat(data.get("attemptId").asString()).isEqualTo(draft.aggregateId().toString());
        assertThat(data.get("customerId").asString()).isEqualTo(customerId.toString());
        assertThat(data.get("fromAccountId").asString()).isEqualTo(source.id().toString());
        assertThat(data.get("toAccountId").asString()).isEqualTo(destination.id().toString());
        assertThat(data.get("amount").asString()).isEqualTo("900000");
        assertThat(data.get("currency").asString()).isEqualTo("VND");
        assertThat(data.get("errorCode").asString()).isEqualTo("INSUFFICIENT_FUNDS");
    }

    @Test
    void transferFailed_everyAttemptIsADistinctEvent() {
        OutboxEventDraft first = outboxEventFactory.transferFailed(source.customerId(), source.id(), destination.id(),
                BigDecimal.TEN, "VND", "INSUFFICIENT_FUNDS", occurredAt);
        OutboxEventDraft second = outboxEventFactory.transferFailed(source.customerId(), source.id(), destination.id(),
                BigDecimal.TEN, "VND", "INSUFFICIENT_FUNDS", occurredAt);

        assertThat(first.id()).isNotEqualTo(second.id());
        assertThat(first.aggregateId()).isNotEqualTo(second.aggregateId());
    }

    private LedgerAccount account(String id, String customerId) {
        return new LedgerAccount(UUID.fromString(id), UUID.fromString(customerId), AccountType.CUSTOMER,
                AccountStatus.ACTIVE, "USD", AccountingClass.LIABILITY, 0L, 0L);
    }
}
