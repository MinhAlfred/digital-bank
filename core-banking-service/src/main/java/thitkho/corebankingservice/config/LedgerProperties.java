package thitkho.corebankingservice.config;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties("app.ledger")
public record LedgerProperties(@DefaultValue("5s") @NotNull Duration lockTimeout,
                                @DefaultValue("15s") @NotNull Duration transactionTimeout) {
    @AssertTrue(message = "Ledger timeouts must be whole seconds: 1 <= lock <= transaction <= 120")
    public boolean isValidTimeouts() {
        return lockTimeout != null && transactionTimeout != null
                && lockTimeout.getNano() == 0 && transactionTimeout.getNano() == 0
                && lockTimeout.toSeconds() >= 1 && lockTimeout.compareTo(transactionTimeout) <= 0
                && transactionTimeout.toSeconds() <= 120;
    }
}
