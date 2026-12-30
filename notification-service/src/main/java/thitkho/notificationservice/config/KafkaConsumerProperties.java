package thitkho.notificationservice.config;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties("app.kafka.consumer")
public record KafkaConsumerProperties(
        @DefaultValue("3") @Min(0) @Max(20) int maxRetries,
        @DefaultValue("500ms") @NotNull Duration initialBackoff,
        @DefaultValue("10s") @NotNull Duration maxBackoff,
        @DefaultValue("2.0") double multiplier,
        @DefaultValue(".notification.dlt") @NotBlank String dltSuffix,
        @DefaultValue("3") @Min(1) @Max(100) int dltPartitions,
        @DefaultValue("3") @Min(1) @Max(10) int dltReplicationFactor,
        @DefaultValue("14d") @NotNull Duration dltRetention) {

    @AssertTrue(message = "Consumer backoff and DLT settings must be valid")
    public boolean isValidConfiguration() {
        return initialBackoff != null && maxBackoff != null && dltRetention != null
                && initialBackoff.isPositive()
                && initialBackoff.compareTo(maxBackoff) <= 0
                && multiplier >= 1.0
                && dltRetention.compareTo(Duration.ofMinutes(1)) >= 0;
    }
}
