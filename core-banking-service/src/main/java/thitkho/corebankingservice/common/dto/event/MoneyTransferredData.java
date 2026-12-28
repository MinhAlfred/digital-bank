package thitkho.corebankingservice.common.dto.event;

import java.util.UUID;

/** Amount is a plain decimal string scaled to the currency's minor unit. */
public record MoneyTransferredData(UUID transactionId, UUID fromAccountId, UUID toAccountId, UUID fromCustomerId,
                                   UUID toCustomerId, String amount, String currency) {
}
