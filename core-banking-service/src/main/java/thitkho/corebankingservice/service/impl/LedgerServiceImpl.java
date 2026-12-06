package thitkho.corebankingservice.service.impl;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import thitkho.corebankingservice.common.constant.LedgerConstants;
import thitkho.corebankingservice.common.dto.ledger.LedgerPostingResponse;
import thitkho.corebankingservice.common.dto.ledger.PostLedgerRequest;
import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.common.exception.ErrorCode;
import thitkho.corebankingservice.config.LedgerProperties;
import thitkho.corebankingservice.domain.ledger.LedgerAccount;
import thitkho.corebankingservice.domain.ledger.LedgerLine;
import thitkho.corebankingservice.domain.ledger.LedgerPosting;
import thitkho.corebankingservice.domain.ledger.PostedJournal;
import thitkho.corebankingservice.domain.ledger.PostingReceipt;
import thitkho.corebankingservice.mapper.LedgerMapper;
import thitkho.corebankingservice.repository.LedgerRepository;
import thitkho.corebankingservice.security.LedgerPostingAuthorization;
import thitkho.corebankingservice.service.LedgerService;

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

@Service
public class LedgerServiceImpl implements LedgerService {
    private final LedgerRepository ledgerRepository;
    private final LedgerMapper ledgerMapper;
    private final LedgerPostingAuthorization ledgerPostingAuthorization;
    private final LedgerProperties ledgerProperties;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public LedgerServiceImpl(LedgerRepository ledgerRepository, LedgerMapper ledgerMapper,
                             LedgerPostingAuthorization ledgerPostingAuthorization,
                             PlatformTransactionManager platformTransactionManager,
                             LedgerProperties ledgerProperties, Clock clock) {
        this.ledgerRepository = ledgerRepository;
        this.ledgerMapper = ledgerMapper;
        this.ledgerPostingAuthorization = ledgerPostingAuthorization;
        this.ledgerProperties = ledgerProperties;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(platformTransactionManager);
        this.transactionTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transactionTemplate.setTimeout(Math.toIntExact(ledgerProperties.transactionTimeout().toSeconds()));
    }

    @Override
    public LedgerPostingResponse post(PostLedgerRequest request) {
        String actorId = ledgerPostingAuthorization.requirePostingActor();
        // Avoid returning an uncommitted result or mixing JDBC balance writes with an outer JPA context.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Ledger posting must start outside an existing transaction");
        }
        LedgerPosting ledgerPosting = prepare(request);
        String fingerprint = LedgerFingerprint.of(ledgerPosting);
        return Objects.requireNonNull(transactionTemplate.execute(status -> {
            Optional<PostingReceipt> receipt = ledgerRepository.lockPostingKeyAndFindReceipt(actorId,
                    request.idempotencyKey(), LedgerFingerprint.lockKey(actorId, request.idempotencyKey()),
                    ledgerProperties.lockTimeout());
            if (receipt.isPresent()) {
                if (!receipt.orElseThrow().fingerprint().equals(fingerprint)) {
                    throw new BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT);
                }
                return ledgerMapper.toResponse(ledgerRepository.getJournal(receipt.orElseThrow().transactionId()));
            }
            return postNew(ledgerPosting, actorId, request.idempotencyKey(), fingerprint);
        }));
    }

    private LedgerPosting prepare(PostLedgerRequest request) {
        if (request == null || request.idempotencyKey() == null || request.idempotencyKey().isBlank()
                || request.idempotencyKey().length() > LedgerConstants.MAX_KEY_LENGTH || request.entries() == null
                || request.entries().size() < 2 || request.entries().size() > LedgerConstants.MAX_ENTRIES) {
            throw new BusinessException(ErrorCode.INVALID_LEDGER_POSTING);
        }
        return new LedgerPosting(request.currency(), request.reason(), request.entries().stream().map(entry -> {
            if (entry == null) {
                throw new BusinessException(ErrorCode.INVALID_LEDGER_POSTING);
            }
            return new LedgerLine(entry.accountId(), entry.side(), entry.amount());
        }).toList());
    }

    private LedgerPostingResponse postNew(LedgerPosting ledgerPosting, String actorId, String key, String fingerprint) {
        int minorUnit = ledgerRepository.findCurrencyScale(ledgerPosting.currency())
                .orElseThrow(() -> new BusinessException(ErrorCode.UNSUPPORTED_CURRENCY));
        validatePrecision(ledgerPosting, minorUnit);
        List<UUID> accountIds = ledgerPosting.lines().stream().map(LedgerLine::accountId).distinct().toList();
        Map<UUID, LedgerAccount> accounts = new LinkedHashMap<>();
        for (LedgerAccount account : ledgerRepository.lockAccounts(accountIds)) {
            accounts.put(account.id(), account);
        }
        for (UUID accountId : accountIds) {
            LedgerAccount account = accounts.get(accountId);
            if (account == null) {
                throw new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND);
            }
            if (!account.currency().equals(ledgerPosting.currency())) {
                throw new BusinessException(ErrorCode.LEDGER_CURRENCY_MISMATCH);
            }
        }
        Map<UUID, BigDecimal> deltas = new LinkedHashMap<>();
        for (LedgerLine ledgerLine : ledgerPosting.lines()) {
            LedgerAccount ledgerAccount = accounts.get(ledgerLine.accountId());
            deltas.merge(ledgerAccount.id(), ledgerAccount.accountingClass().delta(ledgerLine.side(), ledgerLine.amount()),
                    BigDecimal::add);
        }
        Map<LedgerAccount, Long> balances = new LinkedHashMap<>();
        accounts.forEach((id, account) -> balances.put(account, account.balanceAfter(deltas.get(id), minorUnit)));

        UUID journalId = UUID.randomUUID();
        Instant createdAt = clock.instant();
        Instant persistedCreatedAt = ledgerRepository.persistPosting(journalId, ledgerPosting, actorId, key,
                fingerprint, createdAt, balances);
        return ledgerMapper.toResponse(new PostedJournal(journalId, ledgerPosting.currency(), ledgerPosting.reason(),
                persistedCreatedAt, ledgerPosting.lines()));
    }

    private void validatePrecision(LedgerPosting ledgerPosting, int minorUnit) {
        try {
            for (LedgerLine ledgerLine : ledgerPosting.lines()) {
                ledgerLine.amount().setScale(minorUnit, RoundingMode.UNNECESSARY);
            }
        } catch (ArithmeticException exception) {
            throw new BusinessException(ErrorCode.INVALID_LEDGER_POSTING);
        }
    }
}
