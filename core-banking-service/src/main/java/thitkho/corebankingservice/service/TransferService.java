package thitkho.corebankingservice.service;

import thitkho.corebankingservice.common.dto.transfer.CreateTransferRequest;
import thitkho.corebankingservice.common.dto.transfer.TransferResponse;
import thitkho.corebankingservice.common.exception.BusinessException;

public interface TransferService {
    /**
     * Transfers funds between two active customer accounts in the same currency atomically.
     * Resolves the acting customer from the validated bearer token outside the local database
     * transaction, enforces source-account ownership, locks participating accounts in canonical
     * order, validates balances and posts a balanced double-entry journal with idempotency.
     *
     * @param idempotencyKey client-provided idempotency key (nonblank, at most 128 characters)
     * @param request transfer details (source/destination accounts, positive major-unit amount, currency, description)
     * @param bearerToken validated JWT token used to resolve the acting customer
     * @return the committed transfer result; equivalent retries return the original result
     * @throws BusinessException if the request is invalid, the customer is ineligible, an account
     *         is missing/inaccessible/inactive, currencies differ, funds are insufficient, the
     *         resulting balance overflows, or the idempotency key conflicts with a different request
     * @throws IllegalStateException if invoked within an existing database transaction
     */
    TransferResponse transfer(String idempotencyKey, CreateTransferRequest request, String bearerToken);
}
