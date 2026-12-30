package thitkho.corebankingservice.service.impl;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import thitkho.corebankingservice.common.constant.LedgerConstants;
import thitkho.corebankingservice.common.constant.TransferApiConstants;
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
import thitkho.corebankingservice.domain.transfer.TransferResult;
import thitkho.corebankingservice.domain.transfer.TransferStatus;
import thitkho.corebankingservice.integration.customer.CustomerGateway;
import thitkho.corebankingservice.mapper.TransferMapper;
import thitkho.corebankingservice.model.enums.AccountType;
import thitkho.corebankingservice.service.TransferService;

import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@Slf4j
public class TransferServiceImpl implements TransferService {
    private final CustomerGateway customerGateway;
    private final LedgerPostingEngine ledgerPostingEngine;
    private final TransferMapper transferMapper;
    private final OutboxEventFactory outboxEventFactory;
    private final TransferFailurePublisher transferFailurePublisher;

    public TransferServiceImpl(CustomerGateway customerGateway, LedgerPostingEngine ledgerPostingEngine,
                               TransferMapper transferMapper, OutboxEventFactory outboxEventFactory,
                               TransferFailurePublisher transferFailurePublisher) {
        this.customerGateway = customerGateway;
        this.ledgerPostingEngine = ledgerPostingEngine;
        this.transferMapper = transferMapper;
        this.outboxEventFactory = outboxEventFactory;
        this.transferFailurePublisher = transferFailurePublisher;
    }

    @Override
    public TransferResponse transfer(String idempotencyKey, CreateTransferRequest request, String bearerToken) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Transfer must start outside an existing transaction");
        }
        validateInput(idempotencyKey, request);

        // Resolve customer identity outside Core's local database transaction.
        CustomerInfo customer = customerGateway.findCurrentCustomer(bearerToken)
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_ELIGIBLE, "Customer not found"));
        if (!TransferApiConstants.ACTIVE_CUSTOMER_STATUS.equals(customer.status())) {
            throw new BusinessException(ErrorCode.CUSTOMER_NOT_ELIGIBLE);
        }

        LedgerPosting ledgerPosting = new LedgerPosting(request.currency(), request.description(), List.of(
                new LedgerLine(request.fromAccountId(), EntrySide.DEBIT, request.amount()),
                new LedgerLine(request.toAccountId(), EntrySide.CREDIT, request.amount())));
        String actorId = TransferApiConstants.CUSTOMER_ACTOR_PREFIX + customer.id();

        PostedJournal postedJournal;
        try {
            postedJournal = ledgerPostingEngine.post(actorId, idempotencyKey, ledgerPosting,
                    ErrorCode.INVALID_TRANSFER_AMOUNT,
                    accounts -> validateAccounts(accounts, request.fromAccountId(), request.toAccountId(), customer.id()),
                    (journal, accounts) -> List.of(outboxEventFactory.moneyTransferred(journal,
                            accounts.get(request.fromAccountId()), accounts.get(request.toAccountId()))));
        } catch (BusinessException failure) {
            // The posting transaction has rolled back; record the rejected attempt outside it, then rethrow.
            transferFailurePublisher.publish(customer.id(), request, failure);
            throw failure;
        }

        TransferResult transferResult = toTransferResult(postedJournal);
        log.info("Transfer completed transferId={} currency={} customerId={}",
                transferResult.id(), transferResult.currency(), customer.id());
        return transferMapper.toResponse(transferResult);
    }

    private void validateInput(String idempotencyKey, CreateTransferRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank()
                || idempotencyKey.length() > TransferApiConstants.MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "Idempotency-Key must not be blank and must be at most 128 characters");
        }
        if (request == null || request.fromAccountId() == null || request.toAccountId() == null
                || request.currency() == null || !request.currency().matches(TransferApiConstants.CURRENCY_PATTERN)
                || request.description() == null || request.description().isBlank()
                || request.description().length() > TransferApiConstants.MAX_DESCRIPTION_LENGTH) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        }
        if (request.amount() == null || request.amount().signum() <= 0
                || request.amount().compareTo(LedgerConstants.AMOUNT_UPPER_BOUND) >= 0
                || request.amount().stripTrailingZeros().scale() > LedgerConstants.MAX_CURRENCY_SCALE) {
            throw new BusinessException(ErrorCode.INVALID_TRANSFER_AMOUNT);
        }
        if (request.fromAccountId().equals(request.toAccountId())) {
            throw new BusinessException(ErrorCode.SAME_ACCOUNT_TRANSFER);
        }
    }

    private void validateAccounts(Map<UUID, LedgerAccount> accounts, UUID fromAccountId,
                                  UUID toAccountId, UUID customerId) {
        LedgerAccount sourceAccount = accounts.get(fromAccountId);
        if (sourceAccount == null || sourceAccount.accountType() != AccountType.CUSTOMER
                || !customerId.equals(sourceAccount.customerId())) {
            throw new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND);
        }
        LedgerAccount destinationAccount = accounts.get(toAccountId);
        if (destinationAccount == null || destinationAccount.accountType() != AccountType.CUSTOMER) {
            throw new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND);
        }
    }

    private TransferResult toTransferResult(PostedJournal postedJournal) {
        LedgerLine debitLine = null;
        LedgerLine creditLine = null;
        for (LedgerLine line : postedJournal.lines()) {
            if (line.side() == EntrySide.DEBIT) {
                debitLine = line;
            } else if (line.side() == EntrySide.CREDIT) {
                creditLine = line;
            }
        }
        if (debitLine == null || creditLine == null || postedJournal.lines().size() != 2) {
            throw new IllegalStateException("Posted transfer journal must contain one debit and one credit line");
        }
        String formattedAmount = debitLine.amount()
                .setScale(postedJournal.minorUnit(), RoundingMode.UNNECESSARY)
                .toPlainString();
        return new TransferResult(postedJournal.id(), debitLine.accountId(), creditLine.accountId(),
                formattedAmount, postedJournal.currency(), postedJournal.reason(),
                TransferStatus.COMPLETED, postedJournal.createdAt());
    }
}
