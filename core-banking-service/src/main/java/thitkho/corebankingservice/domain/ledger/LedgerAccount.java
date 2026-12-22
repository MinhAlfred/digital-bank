package thitkho.corebankingservice.domain.ledger;

import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.common.exception.ErrorCode;
import thitkho.corebankingservice.model.enums.AccountStatus;
import thitkho.corebankingservice.model.enums.AccountType;

import java.math.BigDecimal;
import java.util.UUID;

/** Locked persistence snapshot; balances are calculated without intermediate long overflow. */
public record LedgerAccount(UUID id, UUID customerId, AccountType accountType, AccountStatus status, String currency,
                            AccountingClass accountingClass, long balance, long version) {
    public long balanceAfter(BigDecimal deltaMajor, int minorUnit) {
        if (status != AccountStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.LEDGER_ACCOUNT_NOT_ACTIVE);
        }
        long result;
        try {
            result = BigDecimal.valueOf(balance).add(deltaMajor.movePointRight(minorUnit)).longValueExact();
        } catch (ArithmeticException exception) {
            throw new BusinessException(ErrorCode.LEDGER_BALANCE_OVERFLOW);
        }
        if (accountType == AccountType.CUSTOMER && result < 0) {
            throw new BusinessException(ErrorCode.INSUFFICIENT_FUNDS);
        }
        return result;
    }
}
