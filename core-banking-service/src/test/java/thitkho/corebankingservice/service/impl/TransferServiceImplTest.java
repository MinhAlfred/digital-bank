package thitkho.corebankingservice.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import thitkho.corebankingservice.common.dto.external.customer.CustomerInfo;
import thitkho.corebankingservice.common.dto.transfer.CreateTransferRequest;
import thitkho.corebankingservice.common.dto.transfer.TransferResponse;
import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.common.exception.ErrorCode;
import thitkho.corebankingservice.domain.ledger.EntrySide;
import thitkho.corebankingservice.domain.ledger.LedgerAccount;
import thitkho.corebankingservice.domain.ledger.LedgerLine;
import thitkho.corebankingservice.domain.ledger.LedgerPosting;
import thitkho.corebankingservice.domain.ledger.PostedJournal;
import thitkho.corebankingservice.domain.transfer.TransferStatus;
import thitkho.corebankingservice.integration.customer.CustomerGateway;
import thitkho.corebankingservice.mapper.TransferMapper;
import thitkho.corebankingservice.mapper.TransferMapperImpl;
import thitkho.corebankingservice.model.enums.AccountStatus;
import thitkho.corebankingservice.model.enums.AccountType;
import thitkho.corebankingservice.domain.ledger.AccountingClass;
import thitkho.corebankingservice.domain.outbox.PostingEventFactory;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class TransferServiceImplTest {
    private final UUID customerId = UUID.fromString("10000000-0000-0000-0000-000000000001");
    private final UUID fromAccountId = UUID.fromString("20000000-0000-0000-0000-000000000001");
    private final UUID toAccountId = UUID.fromString("20000000-0000-0000-0000-000000000002");
    private final UUID journalId = UUID.fromString("30000000-0000-0000-0000-000000000001");
    private final Instant createdAt = Instant.parse("2026-11-24T00:00:00Z");
    private final String bearerToken = "verified-token";

    @Mock private CustomerGateway customerGateway;
    @Mock private LedgerPostingEngine ledgerPostingEngine;
    @Spy private TransferMapper transferMapper = new TransferMapperImpl();
    @Spy private OutboxEventFactory outboxEventFactory = new OutboxEventFactory();
    @Mock private TransferFailurePublisher transferFailurePublisher;
    @InjectMocks private TransferServiceImpl transferService;

    @Test
    void transfer_validRequest_postsBalancedJournalWithCustomerActorAndFormatsAmount() {
        CreateTransferRequest request = new CreateTransferRequest(fromAccountId, toAccountId,
                new BigDecimal("12.3"), "USD", "Lunch");
        given(customerGateway.findCurrentCustomer(bearerToken))
                .willReturn(Optional.of(new CustomerInfo(customerId, "ACTIVE")));
        PostedJournal postedJournal = new PostedJournal(journalId, "USD", 2, "Lunch", createdAt, List.of(
                new LedgerLine(fromAccountId, EntrySide.DEBIT, new BigDecimal("12.3")),
                new LedgerLine(toAccountId, EntrySide.CREDIT, new BigDecimal("12.3"))));
        given(ledgerPostingEngine.post(eq("customer:" + customerId), eq("key-1"), any(),
                eq(ErrorCode.INVALID_TRANSFER_AMOUNT), any(), any())).willReturn(postedJournal);

        TransferResponse response = transferService.transfer("key-1", request, bearerToken);

        assertThat(response).isEqualTo(new TransferResponse(journalId, fromAccountId, toAccountId,
                "12.30", "USD", "Lunch", TransferStatus.COMPLETED, createdAt));

        ArgumentCaptor<LedgerPosting> postingCaptor = ArgumentCaptor.forClass(LedgerPosting.class);
        ArgumentCaptor<PostingEventFactory> eventFactoryCaptor = ArgumentCaptor.forClass(PostingEventFactory.class);
        then(ledgerPostingEngine).should().post(eq("customer:" + customerId), eq("key-1"),
                postingCaptor.capture(), eq(ErrorCode.INVALID_TRANSFER_AMOUNT), any(), eventFactoryCaptor.capture());
        assertThat(postingCaptor.getValue().currency()).isEqualTo("USD");
        assertThat(postingCaptor.getValue().reason()).isEqualTo("Lunch");
        assertThat(postingCaptor.getValue().lines()).containsExactlyInAnyOrder(
                new LedgerLine(fromAccountId, EntrySide.DEBIT, new BigDecimal("12.3")),
                new LedgerLine(toAccountId, EntrySide.CREDIT, new BigDecimal("12.3")));

        // The engine appends this event to the outbox inside the posting transaction.
        LedgerAccount source = account(fromAccountId, customerId);
        LedgerAccount destination = account(toAccountId, UUID.fromString("10000000-0000-0000-0000-000000000002"));
        var events = eventFactoryCaptor.getValue().create(postedJournal,
                Map.of(fromAccountId, source, toAccountId, destination));
        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.eventType()).isEqualTo("MoneyTransferred");
            assertThat(event.topic()).isEqualTo("core-banking.money-transferred.v1");
            assertThat(event.eventKey()).isEqualTo(journalId.toString());
            assertThat(event.payload()).contains("\"amount\":\"12.30\"", "\"currency\":\"USD\"");
        });
    }

    private LedgerAccount account(UUID id, UUID ownerId) {
        return new LedgerAccount(id, ownerId, AccountType.CUSTOMER, AccountStatus.ACTIVE, "USD",
                AccountingClass.LIABILITY, 0L, 0L);
    }

    @Test
    void transfer_sameAccount_rejectsBeforeCallingCustomerService() {
        CreateTransferRequest request = new CreateTransferRequest(fromAccountId, fromAccountId,
                new BigDecimal("100"), "VND", "Self");

        assertBusinessError(() -> transferService.transfer("key-same", request, bearerToken),
                ErrorCode.SAME_ACCOUNT_TRANSFER);
        verifyNoInteractions(customerGateway, ledgerPostingEngine);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "0.00001", "10000000000000000000"})
    void transfer_invalidAmount_rejectsBeforeCallingCustomerService(String invalidAmount) {
        CreateTransferRequest request = new CreateTransferRequest(fromAccountId, toAccountId,
                new BigDecimal(invalidAmount), "USD", "Bad amount");

        assertBusinessError(() -> transferService.transfer("key-amount", request, bearerToken),
                ErrorCode.INVALID_TRANSFER_AMOUNT);
        verifyNoInteractions(customerGateway, ledgerPostingEngine);
    }

    @Test
    void transfer_blankOrOversizedIdempotencyKey_rejectsBeforeCallingCustomerService() {
        CreateTransferRequest request = new CreateTransferRequest(fromAccountId, toAccountId,
                new BigDecimal("100"), "VND", "Test");

        assertBusinessError(() -> transferService.transfer("   ", request, bearerToken), ErrorCode.VALIDATION_ERROR);
        assertBusinessError(() -> transferService.transfer("x".repeat(129), request, bearerToken),
                ErrorCode.VALIDATION_ERROR);
        verifyNoInteractions(customerGateway, ledgerPostingEngine);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUSPENDED", "CLOSED"})
    void transfer_inactiveOrMissingCustomer_rejectsBeforePosting(String status) {
        CreateTransferRequest request = new CreateTransferRequest(fromAccountId, toAccountId,
                new BigDecimal("100"), "VND", "Test");
        given(customerGateway.findCurrentCustomer(bearerToken))
                .willReturn(Optional.of(new CustomerInfo(customerId, status)));

        assertBusinessError(() -> transferService.transfer("key-inactive", request, bearerToken),
                ErrorCode.CUSTOMER_NOT_ELIGIBLE);
        verifyNoInteractions(ledgerPostingEngine);

        given(customerGateway.findCurrentCustomer(bearerToken)).willReturn(Optional.empty());
        assertBusinessError(() -> transferService.transfer("key-missing", request, bearerToken),
                ErrorCode.CUSTOMER_NOT_ELIGIBLE);
        verifyNoInteractions(ledgerPostingEngine);
    }

    @Test
    void transfer_postingRejected_recordsTheFailedAttemptAndRethrowsTheSameError() {
        CreateTransferRequest request = new CreateTransferRequest(fromAccountId, toAccountId,
                new BigDecimal("900000"), "VND", "Too much");
        given(customerGateway.findCurrentCustomer(bearerToken))
                .willReturn(Optional.of(new CustomerInfo(customerId, "ACTIVE")));
        BusinessException rejection = new BusinessException(ErrorCode.INSUFFICIENT_FUNDS);
        given(ledgerPostingEngine.post(any(), any(), any(), any(), any(), any())).willThrow(rejection);

        assertThatThrownBy(() -> transferService.transfer("key-failed", request, bearerToken)).isSameAs(rejection);

        then(transferFailurePublisher).should().publish(customerId, request, rejection);
    }

    @Test
    void transfer_requestRejectedBeforePosting_recordsNoFailedAttempt() {
        CreateTransferRequest request = new CreateTransferRequest(fromAccountId, fromAccountId,
                new BigDecimal("100"), "VND", "Self");

        assertBusinessError(() -> transferService.transfer("key-same", request, bearerToken),
                ErrorCode.SAME_ACCOUNT_TRANSFER);

        verifyNoInteractions(transferFailurePublisher);
    }

    private void assertBusinessError(Runnable action, ErrorCode expected) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                exception -> assertThat(exception.getErrorCode()).isEqualTo(expected.name()));
    }
}
