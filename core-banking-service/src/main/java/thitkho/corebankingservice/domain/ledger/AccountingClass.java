package thitkho.corebankingservice.domain.ledger;

import java.math.BigDecimal;

public enum AccountingClass {
    ASSET,
    LIABILITY,
    EQUITY;

    public BigDecimal delta(EntrySide side, BigDecimal amount) {
        return (this == ASSET) == (side == EntrySide.DEBIT) ? amount : amount.negate();
    }
}
