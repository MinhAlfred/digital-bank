package thitkho.corebankingservice.service.impl;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.common.exception.ErrorCode;
import thitkho.corebankingservice.config.LedgerProperties;
import thitkho.corebankingservice.domain.ledger.LedgerAccount;
import thitkho.corebankingservice.domain.ledger.LedgerLine;
import thitkho.corebankingservice.domain.ledger.LedgerPosting;
import thitkho.corebankingservice.domain.ledger.PostedJournal;
import thitkho.corebankingservice.domain.ledger.PostingReceipt;
import thitkho.corebankingservice.domain.outbox.OutboxEventDraft;
import thitkho.corebankingservice.domain.outbox.PostingEventFactory;
import thitkho.corebankingservice.model.enums.AccountStatus;
import thitkho.corebankingservice.repository.LedgerRepository;
import thitkho.corebankingservice.repository.OutboxRepository;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

@Component
public class LedgerPostingEngine {
    private final LedgerRepository ledgerRepository;
    private final OutboxRepository outboxRepository;
    private final LedgerProperties ledgerProperties;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public LedgerPostingEngine(LedgerRepository ledgerRepository, OutboxRepository outboxRepository,
                               PlatformTransactionManager platformTransactionManager,
                               LedgerProperties ledgerProperties,
                               Clock clock) {
        this.ledgerRepository = ledgerRepository;
        this.outboxRepository = outboxRepository;
        this.ledgerProperties = ledgerProperties;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(platformTransactionManager);
        this.transactionTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transactionTemplate.setTimeout(Math.toIntExact(ledgerProperties.transactionTimeout().toSeconds()));
    }

    public PostedJournal post(String actorId, String idempotencyKey, LedgerPosting ledgerPosting,
                              ErrorCode invalidAmountErrorCode,
                              Consumer<Map<UUID, LedgerAccount>> lockedAccountsValidator) {
        return post(actorId, idempotencyKey, ledgerPosting, invalidAmountErrorCode, lockedAccountsValidator,
                PostingEventFactory.NONE);
    }

    /**
     * Events are appended to the outbox in the posting transaction, so they commit or roll back with the journal.
     * An idempotent replay returns the stored journal and emits nothing.
     */
    public PostedJournal post(String actorId, String idempotencyKey, LedgerPosting ledgerPosting,
                              ErrorCode invalidAmountErrorCode,
                              Consumer<Map<UUID, LedgerAccount>> lockedAccountsValidator,
                              PostingEventFactory postingEventFactory) {
        // Avoid returning an uncommitted result or mixing JDBC balance writes with an outer JPA context.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Ledger posting must start outside an existing transaction");
        }
        String fingerprint = LedgerFingerprint.of(ledgerPosting);
        return Objects.requireNonNull(transactionTemplate.execute(status -> {
            // Get the lock with idempotency key
            Optional<PostingReceipt> receipt = ledgerRepository.lockPostingKeyAndFindReceipt(actorId,
                    idempotencyKey, LedgerFingerprint.lockKey(actorId, idempotencyKey),
                    ledgerProperties.lockTimeout());
            if (receipt.isPresent()) {
                if (!receipt.orElseThrow().fingerprint().equals(fingerprint)) {
                    throw new BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT);
                }
                // return the transfer before
                return ledgerRepository.getJournal(receipt.orElseThrow().transactionId());
            }
            return postNew(ledgerPosting, actorId, idempotencyKey, fingerprint,
                    invalidAmountErrorCode, lockedAccountsValidator, postingEventFactory);
        }));
    }

    private PostedJournal postNew(LedgerPosting ledgerPosting, String actorId, String key, String fingerprint,
                                  ErrorCode invalidAmountErrorCode,
                                  Consumer<Map<UUID, LedgerAccount>> lockedAccountsValidator,
                                  PostingEventFactory postingEventFactory) {
        int minorUnit = ledgerRepository.findCurrencyScale(ledgerPosting.currency())
                .orElseThrow(() -> new BusinessException(ErrorCode.UNSUPPORTED_CURRENCY));
        validatePrecision(ledgerPosting, minorUnit, invalidAmountErrorCode);
        List<UUID> accountIds = ledgerPosting.lines().stream().map(LedgerLine::accountId).distinct().toList();
        Map<UUID, LedgerAccount> accounts = new LinkedHashMap<>();
        for (LedgerAccount account : ledgerRepository.lockAccounts(accountIds)) {
            accounts.put(account.id(), account);
        }
        for (UUID accountId : accountIds) {
            if (!accounts.containsKey(accountId)) {
                throw new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND);
            }
        }
        lockedAccountsValidator.accept(accounts);
        for (UUID accountId : accountIds) {
            LedgerAccount account = accounts.get(accountId);
            if (!account.currency().equals(ledgerPosting.currency())) {
                throw new BusinessException(ErrorCode.LEDGER_CURRENCY_MISMATCH);
            }
            if (account.status() != AccountStatus.ACTIVE) {
                throw new BusinessException(ErrorCode.LEDGER_ACCOUNT_NOT_ACTIVE);
            }
        }
        Map<UUID, BigDecimal> deltas = new LinkedHashMap<>();
        for (LedgerLine ledgerLine : ledgerPosting.lines()) {
            LedgerAccount ledgerAccount = accounts.get(ledgerLine.accountId());
            deltas.merge(ledgerAccount.id(),
                    ledgerAccount.accountingClass().delta(ledgerLine.side(), ledgerLine.amount()),
                    BigDecimal::add);
        }
        Map<LedgerAccount, Long> balances = new LinkedHashMap<>();
        accounts.forEach((id, account) -> balances.put(account, account.balanceAfter(deltas.get(id), minorUnit)));

        UUID journalId = UUID.randomUUID();
        Instant createdAt = clock.instant();
        Instant persistedCreatedAt = ledgerRepository.persistPosting(journalId, ledgerPosting, actorId, key,
                fingerprint, createdAt, balances);
        PostedJournal postedJournal = new PostedJournal(journalId, ledgerPosting.currency(), minorUnit,
                ledgerPosting.reason(), persistedCreatedAt, ledgerPosting.lines());
        List<OutboxEventDraft> events = postingEventFactory.create(postedJournal, accounts);
        outboxRepository.append(events, persistedCreatedAt);
        return postedJournal;
    }

    private void validatePrecision(LedgerPosting ledgerPosting, int minorUnit, ErrorCode invalidAmountErrorCode) {
        try {
            for (LedgerLine ledgerLine : ledgerPosting.lines()) {
                ledgerLine.amount().setScale(minorUnit, RoundingMode.UNNECESSARY);
            }
        } catch (ArithmeticException exception) {
            throw new BusinessException(invalidAmountErrorCode);
        }
    }
}
