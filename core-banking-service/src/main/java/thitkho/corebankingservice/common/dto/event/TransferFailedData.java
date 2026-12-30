package thitkho.corebankingservice.common.dto.event;

import java.util.UUID;

/**
 * A transfer attempt rejected by a business rule. {@code amount} is the plain decimal the client asked for (it may not
 * be valid for the currency when the failure is an amount error); {@code errorCode} is the stable Core error name.
 */
public record TransferFailedData(UUID attemptId, UUID customerId, UUID fromAccountId, UUID toAccountId, String amount,
                                 String currency, String errorCode) {
}
