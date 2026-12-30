package thitkho.analyticsservice.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.TopicConfig;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import thitkho.analyticsservice.common.constant.CoreBankingEventConstants;
import tools.jackson.core.JacksonException;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(KafkaConsumerProperties.class)
public class KafkaConsumerConfiguration {

    @Bean
    CommonErrorHandler kafkaErrorHandler(KafkaOperations<Object, Object> kafkaOperations,
                                         KafkaConsumerProperties kafkaConsumerProperties) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(kafkaOperations,
                (record, exception) -> new TopicPartition(record.topic() + kafkaConsumerProperties.dltSuffix(), -1));
        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(
                kafkaConsumerProperties.maxRetries());
        backOff.setInitialInterval(kafkaConsumerProperties.initialBackoff().toMillis());
        backOff.setMultiplier(kafkaConsumerProperties.multiplier());
        backOff.setMaxInterval(kafkaConsumerProperties.maxBackoff().toMillis());

        DefaultErrorHandler errorHandler = new DefaultErrorHandler(recoverer, backOff);
        errorHandler.addNotRetryableExceptions(IllegalArgumentException.class, JacksonException.class);
        return errorHandler;
    }

    @Bean
    @ConditionalOnProperty(name = "app.kafka.dlt.declare", havingValue = "true", matchIfMissing = true)
    KafkaAdmin.NewTopics analyticsDltTopics(KafkaConsumerProperties kafkaConsumerProperties) {
        NewTopic transferredDlt = buildDlt(CoreBankingEventConstants.MONEY_TRANSFERRED_TOPIC, kafkaConsumerProperties);
        NewTopic failedDlt = buildDlt(CoreBankingEventConstants.TRANSFER_FAILED_TOPIC, kafkaConsumerProperties);
        return new KafkaAdmin.NewTopics(transferredDlt, failedDlt);
    }

    private NewTopic buildDlt(String sourceTopic, KafkaConsumerProperties properties) {
        return TopicBuilder.name(sourceTopic + properties.dltSuffix())
                .partitions(properties.dltPartitions())
                .replicas(properties.dltReplicationFactor())
                .config(TopicConfig.RETENTION_MS_CONFIG,
                        Long.toString(properties.dltRetention().toMillis()))
                .build();
    }
}
