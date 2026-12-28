package thitkho.corebankingservice.common.dto.event;

import java.util.UUID;

/** Amount is a plain decimal string scaled to the currency's minor unit. */
public record MoneyDepositedData(UUID transactionId, UUID accountId, UUID customerId, String amount,
                                 String currency) {
}
