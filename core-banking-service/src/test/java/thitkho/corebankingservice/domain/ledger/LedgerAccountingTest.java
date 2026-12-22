package thitkho.corebankingservice.domain.ledger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import thitkho.corebankingservice.model.enums.AccountStatus;
import thitkho.corebankingservice.model.enums.AccountType;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class LedgerAccountingTest {
    @ParameterizedTest
    @CsvSource({"ASSET,DEBIT,100", "ASSET,CREDIT,-100", "LIABILITY,DEBIT,-100", "LIABILITY,CREDIT,100",
            "EQUITY,DEBIT,-100", "EQUITY,CREDIT,100"})
    void accountingClass_definesNormalSideBalanceEffect(AccountingClass accountingClass, EntrySide side, String delta) {
        assertThat(accountingClass.delta(side, new BigDecimal("100"))).isEqualByComparingTo(delta);
    }

    @Test
    void largeDelta_usesExactArithmeticUntilTheFinalBalanceConversion() {
        LedgerAccount ledgerAccount = new LedgerAccount(UUID.randomUUID(), null, AccountType.SYSTEM,
                AccountStatus.ACTIVE, "VND", AccountingClass.ASSET, Long.MIN_VALUE, 0);

        assertThat(ledgerAccount.balanceAfter(new BigDecimal("9223372036854775808"), 0)).isZero();
    }
}
