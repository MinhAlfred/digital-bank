package thitkho.corebankingservice.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;
import thitkho.corebankingservice.domain.outbox.OutboxEventType;

import java.util.Arrays;
import java.util.List;

/**
 * Core owns the event topics it publishes, so it declares them with explicit partitions, replication and retention
 * rather than relying on broker auto-creation. Consumers only declare their own dead-letter topics.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(KafkaTopicProperties.class)
public class KafkaTopicConfiguration {
    @Bean
    @ConditionalOnProperty(name = "app.kafka.topics.declare", havingValue = "true", matchIfMissing = true)
    KafkaAdmin.NewTopics coreEventTopics(KafkaTopicProperties kafkaTopicProperties) {
        return new KafkaAdmin.NewTopics(topicDefinitions(kafkaTopicProperties).toArray(NewTopic[]::new));
    }

    List<NewTopic> topicDefinitions(KafkaTopicProperties kafkaTopicProperties) {
        return Arrays.stream(OutboxEventType.values())
                .map(type -> TopicBuilder.name(type.topic())
                        .partitions(kafkaTopicProperties.partitions())
                        .replicas(kafkaTopicProperties.replicationFactor())
                        .config(TopicConfig.RETENTION_MS_CONFIG,
                                Long.toString(kafkaTopicProperties.retention().toMillis()))
                        .build())
                .toList();
    }
}
