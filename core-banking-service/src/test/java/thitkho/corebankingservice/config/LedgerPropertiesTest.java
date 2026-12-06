package thitkho.corebankingservice.config;

import jakarta.validation.Validation;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class LedgerPropertiesTest {
    @ParameterizedTest
    @CsvSource({"PT5S,PT15S,true", "PT0S,PT15S,false", "PT-1S,PT15S,false", "PT5S,PT1S,false",
            "PT5S,PT121S,false", "PT0.5S,PT15S,false", "PT1S,PT1S,true"})
    void timeouts_arePositiveBoundedAndOrdered(String lock, String transaction, boolean valid) {
        try (var validatorFactory = Validation.buildDefaultValidatorFactory()) {
            LedgerProperties ledgerProperties = new LedgerProperties(Duration.parse(lock), Duration.parse(transaction));
            assertThat(validatorFactory.getValidator().validate(ledgerProperties).isEmpty()).isEqualTo(valid);
        }
    }
}
