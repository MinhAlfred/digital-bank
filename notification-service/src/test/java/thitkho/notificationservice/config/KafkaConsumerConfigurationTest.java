package thitkho.notificationservice.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.CommonErrorHandler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class KafkaConsumerConfigurationTest {
    @SuppressWarnings("unchecked")
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(KafkaConsumerConfiguration.class)
            .withBean(KafkaOperations.class, () -> mock(KafkaOperations.class));

    @Test
    void defaults_registerErrorHandlerAndDltTopics() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed()
                    .hasSingleBean(CommonErrorHandler.class)
                    .hasSingleBean(KafkaAdmin.NewTopics.class);
            KafkaConsumerProperties properties = context.getBean(KafkaConsumerProperties.class);
            assertThat(properties.dltSuffix()).isEqualTo(".notification.dlt");
            assertThat(properties.maxRetries()).isEqualTo(3);
        });
    }

    @Test
    void invalidBackoff_failsStartupValidation() {
        contextRunner.withPropertyValues("app.kafka.consumer.initial-backoff=30s",
                        "app.kafka.consumer.max-backoff=5s")
                .run(context -> assertThat(context).hasFailed());
    }
}
