package thitkho.corebankingservice.service;

import thitkho.corebankingservice.common.dto.ledger.LedgerPostingResponse;
import thitkho.corebankingservice.common.dto.ledger.PostLedgerRequest;
import thitkho.corebankingservice.common.exception.BusinessException;

public interface LedgerService {
    /**
     * Posts one balanced, single-currency journal and updates balances atomically.
     * Requires an authenticated JWT with scope {@code ledger.post}, granting internal on-behalf-of
     * posting authority. No caller/owner identity is accepted from the request.
     * Must be invoked outside an existing database transaction; returns only after commit.
     * Equivalent retries return the original result, including after account status changes.
     *
     * @throws BusinessException if unauthorized, malformed, unbalanced, currency/account-ineligible,
     *         insufficiently funded, outside the balance range, or conflicting with a used key
     * @throws IllegalStateException if called within an existing transaction
     */
    LedgerPostingResponse post(PostLedgerRequest request);
}
