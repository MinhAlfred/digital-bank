package thitkho.corebankingservice.config;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Relay tuning. The relay stops sending a claimed batch when less than twice {@code sendTimeout} of the {@code lease}
 * remains, so a healthy relay does not publish rows another relay may already have re-claimed.
 */
@Validated
@ConfigurationProperties("app.outbox")
public record OutboxProperties(@DefaultValue("50") @Min(1) @Max(500) int batchSize,
                               @DefaultValue("60s") @NotNull Duration lease,
                               @DefaultValue("5s") @NotNull Duration sendTimeout,
                               @DefaultValue("1s") @NotNull Duration initialBackoff,
                               @DefaultValue("5m") @NotNull Duration maxBackoff) {
    @AssertTrue(message = "Outbox durations must be positive and satisfy: 2 * sendTimeout < lease, "
            + "initialBackoff <= maxBackoff")
    public boolean isValidDurations() {
        return lease != null && sendTimeout != null && initialBackoff != null && maxBackoff != null
                && sendTimeout.isPositive() && initialBackoff.isPositive()
                && sendTimeout.multipliedBy(2).compareTo(lease) < 0
                && initialBackoff.compareTo(maxBackoff) <= 0;
    }
}
