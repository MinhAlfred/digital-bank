package thitkho.corebankingservice.service.impl;

import org.springframework.stereotype.Service;
import thitkho.corebankingservice.common.constant.LedgerConstants;
import thitkho.corebankingservice.common.dto.ledger.LedgerPostingResponse;
import thitkho.corebankingservice.common.dto.ledger.PostLedgerRequest;
import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.common.exception.ErrorCode;
import thitkho.corebankingservice.domain.ledger.LedgerLine;
import thitkho.corebankingservice.domain.ledger.LedgerPosting;
import thitkho.corebankingservice.mapper.LedgerMapper;
import thitkho.corebankingservice.security.LedgerPostingAuthorization;
import thitkho.corebankingservice.service.LedgerService;

@Service
public class LedgerServiceImpl implements LedgerService {
    private final LedgerPostingEngine ledgerPostingEngine;
    private final LedgerMapper ledgerMapper;
    private final LedgerPostingAuthorization ledgerPostingAuthorization;

    public LedgerServiceImpl(LedgerPostingEngine ledgerPostingEngine, LedgerMapper ledgerMapper,
                             LedgerPostingAuthorization ledgerPostingAuthorization) {
        this.ledgerPostingEngine = ledgerPostingEngine;
        this.ledgerMapper = ledgerMapper;
        this.ledgerPostingAuthorization = ledgerPostingAuthorization;
    }

    @Override
    public LedgerPostingResponse post(PostLedgerRequest request) {
        String actorId = ledgerPostingAuthorization.requirePostingActor();
        LedgerPosting ledgerPosting = prepare(request);
        return ledgerMapper.toResponse(ledgerPostingEngine.post(actorId, request.idempotencyKey(), ledgerPosting,
                ErrorCode.INVALID_LEDGER_POSTING, accounts -> { }));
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
}
