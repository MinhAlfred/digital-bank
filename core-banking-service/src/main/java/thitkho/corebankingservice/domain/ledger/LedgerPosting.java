package thitkho.corebankingservice.domain.ledger;

import thitkho.corebankingservice.common.constant.LedgerConstants;
import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.common.exception.ErrorCode;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;

public record LedgerPosting(String currency, String reason, List<LedgerLine> lines) {
    public LedgerPosting {
        if (currency == null || !currency.matches("[A-Z]{3}") || reason == null || reason.isBlank()
                || reason.length() > LedgerConstants.MAX_REASON_LENGTH || lines == null
                || lines.size() < 2 || lines.size() > LedgerConstants.MAX_ENTRIES
                || lines.stream().anyMatch(line -> line == null)) {
            throw new BusinessException(ErrorCode.INVALID_LEDGER_POSTING);
        }
        lines = lines.stream().sorted(Comparator.comparing((LedgerLine line) -> line.accountId().toString())
                .thenComparing(line -> line.side().name()).thenComparing(LedgerLine::amount)).toList();
        if (lines.stream().map(LedgerLine::accountId).distinct().count() < 2) {
            throw new BusinessException(ErrorCode.INVALID_LEDGER_POSTING);
        }
        BigDecimal difference = BigDecimal.ZERO;
        for (LedgerLine line : lines) {
            difference = difference.add(line.side() == EntrySide.DEBIT ? line.amount() : line.amount().negate());
        }
        if (difference.signum() != 0) {
            throw new BusinessException(ErrorCode.UNBALANCED_LEDGER_POSTING);
        }
    }
}
