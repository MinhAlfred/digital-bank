package thitkho.corebankingservice.common.dto.transfer;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import thitkho.corebankingservice.common.constant.TransferApiConstants;

import java.math.BigDecimal;
import java.util.UUID;

public record CreateTransferRequest(
        @NotNull UUID fromAccountId,
        @NotNull UUID toAccountId,
        @NotNull @DecimalMin(value = "0", inclusive = false) BigDecimal amount,
        @NotBlank @Pattern(regexp = TransferApiConstants.CURRENCY_PATTERN) String currency,
        @NotBlank @Size(max = TransferApiConstants.MAX_DESCRIPTION_LENGTH) String description) {
}
