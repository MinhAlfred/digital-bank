package thitkho.analyticsservice;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import thitkho.analyticsservice.common.constant.CoreBankingEventConstants;
import thitkho.analyticsservice.common.dto.analytics.TransferMetricsSummary;
import thitkho.analyticsservice.service.AnalyticsService;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end Kafka + PostgreSQL Testcontainers verification for Phase 6:
 * 1. Stopping Analytics does not block event publishing or independent consumer groups.
 * 2. Restarting Analytics resumes from its committed offset and catches up on all retained events.
 * 3. Malformed poison-pill events are routed to the service's DLT without stalling subsequent valid events.
 */
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class AnalyticsKafkaResilienceTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(
            DockerImageName.parse("confluentinc/cp-kafka:7.4.0"));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("app.kafka.dlt.declare", () -> "true");
        registry.add("app.kafka.consumer.dlt-partitions", () -> "1");
        registry.add("app.kafka.consumer.dlt-replication-factor", () -> "1");
        registry.add("app.kafka.consumer.max-retries", () -> "1");
        registry.add("app.kafka.consumer.initial-backoff", () -> "50ms");
    }

    @BeforeAll
    static void createSourceTopicsWithExplicitRetention() throws Exception {
        String sevenDaysMs = Long.toString(Duration.ofDays(7).toMillis());
        try (AdminClient admin = AdminClient.create(
                Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(
                    new NewTopic(CoreBankingEventConstants.MONEY_TRANSFERRED_TOPIC, 1, (short) 1)
                            .configs(Map.of(TopicConfig.RETENTION_MS_CONFIG, sevenDaysMs)),
                    new NewTopic(CoreBankingEventConstants.TRANSFER_FAILED_TOPIC, 1, (short) 1)
                            .configs(Map.of(TopicConfig.RETENTION_MS_CONFIG, sevenDaysMs))
            )).all().get(30, TimeUnit.SECONDS);
        }
    }

    @Autowired private KafkaTemplate<String, String> kafkaTemplate;
    @Autowired private KafkaListenerEndpointRegistry kafkaListenerEndpointRegistry;
    @Autowired private AnalyticsService analyticsService;

    @Test
    void stoppedAnalytics_doesNotBlockOtherGroups_andCatchesUpFromRetentionOnRestart_andRoutesPoisonToDlt()
            throws Exception {
        Instant windowStart = Instant.parse("2026-12-28T10:00:00Z");
        Instant windowEnd = Instant.parse("2026-12-28T11:00:00Z");

        try (KafkaConsumer<String, String> peerGroup = createConsumer("independent-peer-group",
                CoreBankingEventConstants.MONEY_TRANSFERRED_TOPIC);
             KafkaConsumer<String, String> dltConsumer = createConsumer("dlt-verifier-group",
                     CoreBankingEventConstants.MONEY_TRANSFERRED_TOPIC + ".analytics.dlt")) {

            // 1. Both Analytics and an independent consumer group process Event #1 while online.
            UUID event1 = UUID.randomUUID();
            kafkaTemplate.send(CoreBankingEventConstants.MONEY_TRANSFERRED_TOPIC, event1.toString(),
                    moneyTransferredJson(event1, "100000", "2026-12-28T10:05:00Z")).get(10, TimeUnit.SECONDS);

            awaitUntil(() -> summary(windowStart, windowEnd).successCount() == 1L);
            assertThat(pollForKey(peerGroup, event1.toString())).isNotNull();

            // 2. Stop Analytics completely (simulates analytics-service downtime).
            kafkaListenerEndpointRegistry.stop();
            assertThat(kafkaListenerEndpointRegistry.isRunning()).isFalse();

            // 3. Transfers and failures keep flowing while Analytics is stopped; peer group still receives them.
            UUID event2 = UUID.randomUUID();
            UUID event3 = UUID.randomUUID();
            kafkaTemplate.send(CoreBankingEventConstants.MONEY_TRANSFERRED_TOPIC, event2.toString(),
                    moneyTransferredJson(event2, "250000", "2026-12-28T10:15:00Z")).get(10, TimeUnit.SECONDS);
            kafkaTemplate.send(CoreBankingEventConstants.TRANSFER_FAILED_TOPIC, event3.toString(),
                    transferFailedJson(event3, "500000", "INSUFFICIENT_FUNDS", "2026-12-28T10:20:00Z"))
                    .get(10, TimeUnit.SECONDS);

            assertThat(pollForKey(peerGroup, event2.toString())).isNotNull();
            assertThat(summary(windowStart, windowEnd).successCount()).isEqualTo(1L);
            assertThat(summary(windowStart, windowEnd).failureCount()).isZero();

            // 4. Restart Analytics: resumes from committed offset and catches up on Event #2 and #3 from retention.
            kafkaListenerEndpointRegistry.start();
            awaitUntil(() -> {
                TransferMetricsSummary s = summary(windowStart, windowEnd);
                return s.successCount() == 2L && s.failureCount() == 1L;
            });

            TransferMetricsSummary caughtUp = summary(windowStart, windowEnd);
            assertThat(caughtUp.totalCount()).isEqualTo(3L);
            assertThat(caughtUp.totalAmount()).isEqualByComparingTo("350000");
            assertThat(caughtUp.errorRate()).isEqualByComparingTo("0.3333");

            // 5. Malformed poison-pill event goes straight to Analytics DLT without blocking Event #4.
            UUID poisonKey = UUID.randomUUID();
            UUID event4 = UUID.randomUUID();
            kafkaTemplate.send(CoreBankingEventConstants.MONEY_TRANSFERRED_TOPIC, poisonKey.toString(),
                    "not-valid-json").get(10, TimeUnit.SECONDS);
            kafkaTemplate.send(CoreBankingEventConstants.MONEY_TRANSFERRED_TOPIC, event4.toString(),
                    moneyTransferredJson(event4, "50000", "2026-12-28T10:30:00Z")).get(10, TimeUnit.SECONDS);

            assertThat(pollForKey(dltConsumer, poisonKey.toString())).isNotNull();
            awaitUntil(() -> summary(windowStart, windowEnd).successCount() == 3L);
            assertThat(summary(windowStart, windowEnd).totalAmount()).isEqualByComparingTo("400000");
        }
    }

    private TransferMetricsSummary summary(Instant from, Instant to) {
        return analyticsService.getSummary(from, to, "VND");
    }

    private KafkaConsumer<String, String> createConsumer(String groupId, String topic) {
        KafkaConsumer<String, String> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, groupId,
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName(),
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName()));
        consumer.subscribe(List.of(topic));
        return consumer;
    }

    private ConsumerRecord<String, String> pollForKey(KafkaConsumer<String, String> consumer, String expectedKey) {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(250))) {
                if (expectedKey.equals(record.key())) {
                    return record;
                }
            }
        }
        return null;
    }

    private void awaitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(150);
        }
        assertThat(condition.getAsBoolean()).as("Condition met within timeout").isTrue();
    }

    private String moneyTransferredJson(UUID eventId, String amount, String occurredAt) {
        UUID txId = UUID.randomUUID();
        return """
                {"eventId":"%s","eventType":"MoneyTransferred","schemaVersion":1,"occurredAt":"%s",
                 "aggregateId":"%s",
                 "data":{"transactionId":"%s","fromAccountId":"%s","toAccountId":"%s",
                         "fromCustomerId":"%s","toCustomerId":"%s","amount":"%s","currency":"VND"}}
                """.formatted(eventId, occurredAt, txId, txId, UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), amount);
    }

    private String transferFailedJson(UUID eventId, String amount, String errorCode, String occurredAt) {
        UUID attemptId = UUID.randomUUID();
        return """
                {"eventId":"%s","eventType":"TransferFailed","schemaVersion":1,"occurredAt":"%s",
                 "aggregateId":"%s",
                 "data":{"attemptId":"%s","customerId":"%s","fromAccountId":"%s","toAccountId":"%s",
                         "amount":"%s","currency":"VND","errorCode":"%s"}}
                """.formatted(eventId, occurredAt, attemptId, attemptId, UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), amount, errorCode);
    }
}
