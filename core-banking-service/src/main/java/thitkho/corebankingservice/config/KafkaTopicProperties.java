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
 * Settings for the topics Core owns. {@code retention} is how long a stopped consumer group (for example Analytics)
 * can stay down and still catch up on everything it missed; the defaults suit the 3-broker local cluster.
 */
@Validated
@ConfigurationProperties("app.kafka.topics")
public record KafkaTopicProperties(@DefaultValue("3") @Min(1) @Max(100) int partitions,
                                   @DefaultValue("3") @Min(1) @Max(10) int replicationFactor,
                                   @DefaultValue("7d") @NotNull Duration retention) {
    @AssertTrue(message = "Topic retention must be at least one minute")
    public boolean isValidRetention() {
        return retention != null && retention.compareTo(Duration.ofMinutes(1)) >= 0;
    }
}
