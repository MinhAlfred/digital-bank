package thitkho.frauddetectionservice.config;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.math.BigDecimal;
import java.time.Duration;

@Validated
@ConfigurationProperties("app.fraud")
public record FraudDetectionProperties(
        @DefaultValue("50000000") @NotNull BigDecimal highAmountVnd,
        @DefaultValue("2000") @NotNull BigDecimal highAmountUsd,
        @DefaultValue("5m") @NotNull Duration velocityWindow,
        @DefaultValue("5") @Min(2) int velocityMaxTransfers,
        @DefaultValue("15m") @NotNull Duration recipientWindow,
        @DefaultValue("4") @Min(2) int maxDistinctRecipients) {

    public BigDecimal highAmountThreshold(String currency) {
        return switch (currency) {
            case "VND" -> highAmountVnd;
            case "USD" -> highAmountUsd;
            default -> null;
        };
    }

    @AssertTrue(message = "Fraud thresholds and windows must be positive")
    public boolean isValidConfiguration() {
        return highAmountVnd != null && highAmountVnd.signum() > 0
                && highAmountUsd != null && highAmountUsd.signum() > 0
                && velocityWindow != null && velocityWindow.isPositive()
                && recipientWindow != null && recipientWindow.isPositive();
    }
}
