package thitkho.corebankingservice.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.kafka.core.KafkaAdmin;
import thitkho.corebankingservice.domain.outbox.OutboxEventType;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class KafkaTopicConfigurationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(KafkaTopicConfiguration.class);

    @Test
    void defaults_declareAllCoreEventTopicsWithExplicitPartitionsReplicationAndRetention() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(KafkaAdmin.NewTopics.class);
            KafkaTopicConfiguration configuration = context.getBean(KafkaTopicConfiguration.class);
            KafkaTopicProperties properties = context.getBean(KafkaTopicProperties.class);
            List<NewTopic> declared = configuration.topicDefinitions(properties);
            assertThat(declared).hasSize(OutboxEventType.values().length);
            assertThat(declared).extracting(NewTopic::name)
                    .containsExactlyInAnyOrderElementsOf(
                            Arrays.stream(OutboxEventType.values()).map(OutboxEventType::topic).toList());
            for (NewTopic topic : declared) {
                assertThat(topic.numPartitions()).isEqualTo(3);
                assertThat(topic.replicationFactor()).isEqualTo((short) 3);
                assertThat(topic.configs()).containsEntry(TopicConfig.RETENTION_MS_CONFIG,
                        Long.toString(Duration.ofDays(7).toMillis()));
            }
        });
    }

    @Test
    void declareFalse_skipsTopicRegistration() {
        contextRunner.withPropertyValues("app.kafka.topics.declare=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(KafkaAdmin.NewTopics.class);
        });
    }

    @Test
    void invalidRetention_failsStartupValidation() {
        contextRunner.withPropertyValues("app.kafka.topics.retention=10s")
                .run(context -> assertThat(context).hasFailed());
    }
}
