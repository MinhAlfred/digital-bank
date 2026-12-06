package thitkho.corebankingservice.domain.ledger;

import thitkho.corebankingservice.common.constant.LedgerConstants;
import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.common.exception.ErrorCode;

import java.math.BigDecimal;
import java.util.UUID;

public record LedgerLine(UUID accountId, EntrySide side, BigDecimal amount) {
    public LedgerLine {
        if (accountId == null || side == null || amount == null || amount.signum() <= 0
                || amount.compareTo(LedgerConstants.AMOUNT_UPPER_BOUND) >= 0) {
            throw new BusinessException(ErrorCode.INVALID_LEDGER_POSTING);
        }
        amount = amount.stripTrailingZeros();
        if (amount.scale() > LedgerConstants.MAX_CURRENCY_SCALE) {
            throw new BusinessException(ErrorCode.INVALID_LEDGER_POSTING);
        }
        if (amount.scale() < 0) {
            amount = amount.setScale(0);
        }
    }
}
