package thitkho.frauddetectionservice;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import thitkho.frauddetectionservice.common.dto.external.corebanking.MoneyTransferredEvent;
import thitkho.frauddetectionservice.config.FraudDetectionProperties;
import thitkho.frauddetectionservice.repository.FraudAlertRepository;
import thitkho.frauddetectionservice.repository.FraudObservationRepository;
import thitkho.frauddetectionservice.repository.InboxRepository;
import thitkho.frauddetectionservice.service.FraudDetectionService;
import thitkho.frauddetectionservice.service.impl.FraudDetectionServiceImpl;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real PostgreSQL (Docker) and real Flyway migration; exercises all 3 fraud rules and inbox idempotency. */
class FraudDetectionPersistenceTest {
    private static PostgreSQLContainer<?> postgres;
    private static DriverManagerDataSource dataSource;

    private JdbcTemplate jdbcTemplate;
    private FraudDetectionService fraudDetectionService;

    @BeforeAll
    static void startDatabase() {
        postgres = new PostgreSQLContainer<>("postgres:15-alpine");
        postgres.start();
        dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword());
        Flyway.configure().dataSource(dataSource).load().migrate();
    }

    @AfterAll
    static void stopDatabase() {
        postgres.stop();
    }

    @BeforeEach
    void setUp() {
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("delete from fraud_alerts");
        jdbcTemplate.update("delete from transfer_observations");
        jdbcTemplate.update("delete from inbox_events");
        FraudDetectionProperties properties = new FraudDetectionProperties(
                new BigDecimal("50000000"), new BigDecimal("2000"),
                Duration.ofMinutes(5), 3,
                Duration.ofMinutes(15), 3);
        fraudDetectionService = new FraudDetectionServiceImpl(
                new InboxRepository(dataSource),
                new FraudObservationRepository(dataSource),
                new FraudAlertRepository(dataSource),
                properties,
                new DataSourceTransactionManager(dataSource),
                Clock.fixed(Instant.parse("2026-12-28T10:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void normalTransfer_recordsObservationWithoutRaisingAlert() {
        MoneyTransferredEvent event = transferEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), "100000", "VND", Instant.parse("2026-12-28T10:00:00Z"));

        assertThat(fraudDetectionService.evaluateMoneyTransferred(event)).isTrue();
        assertThat(inboxCount()).isEqualTo(1L);
        assertThat(observationCount()).isEqualTo(1L);
        assertThat(alertCount()).isZero();
    }

    @Test
    void highAmountTransfer_raisesHighSeverityAlertForVndAndUsd() {
        MoneyTransferredEvent vndHigh = transferEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), "50000000", "VND", Instant.parse("2026-12-28T10:00:00Z"));
        MoneyTransferredEvent usdHigh = transferEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), "2500.00", "USD", Instant.parse("2026-12-28T10:01:00Z"));

        assertThat(fraudDetectionService.evaluateMoneyTransferred(vndHigh)).isTrue();
        assertThat(fraudDetectionService.evaluateMoneyTransferred(usdHigh)).isTrue();

        assertThat(alertRulesFor(vndHigh.eventId())).containsExactly("HIGH_AMOUNT");
        assertThat(alertRulesFor(usdHigh.eventId())).containsExactly("HIGH_AMOUNT");
    }

    @Test
    void rapidTransfersWithinVelocityWindow_raisesHighVelocityAlert() {
        UUID customer = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        UUID recipientAccount = UUID.randomUUID();
        Instant base = Instant.parse("2026-12-28T10:00:00Z");

        fraudDetectionService.evaluateMoneyTransferred(
                transferEvent(UUID.randomUUID(), customer, recipient, recipientAccount, "10000", "VND", base));
        fraudDetectionService.evaluateMoneyTransferred(
                transferEvent(UUID.randomUUID(), customer, recipient, recipientAccount, "10000", "VND",
                        base.plusSeconds(60)));
        assertThat(alertCount()).isZero();

        MoneyTransferredEvent third = transferEvent(UUID.randomUUID(), customer, recipient, recipientAccount,
                "10000", "VND", base.plusSeconds(120));
        fraudDetectionService.evaluateMoneyTransferred(third);

        assertThat(alertRulesFor(third.eventId())).containsExactly("HIGH_VELOCITY");
    }

    @Test
    void manyDistinctExternalRecipients_raisesManyRecipientsAlertWhileIgnoringOwnAccounts() {
        UUID customer = UUID.randomUUID();
        Instant base = Instant.parse("2026-12-28T10:00:00Z");

        // Own-account transfer does not count toward external recipients.
        fraudDetectionService.evaluateMoneyTransferred(
                transferEvent(UUID.randomUUID(), customer, customer, UUID.randomUUID(), "10000", "VND", base));
        fraudDetectionService.evaluateMoneyTransferred(
                transferEvent(UUID.randomUUID(), customer, UUID.randomUUID(), UUID.randomUUID(), "10000", "VND",
                        base.plus(Duration.ofMinutes(6))));
        fraudDetectionService.evaluateMoneyTransferred(
                transferEvent(UUID.randomUUID(), customer, UUID.randomUUID(), UUID.randomUUID(), "10000", "VND",
                        base.plus(Duration.ofMinutes(12))));
        assertThat(alertCount()).isZero();

        // 3rd distinct external recipient within 15m window (and spaced > 5m apart so velocity does not fire).
        MoneyTransferredEvent thirdExternal = transferEvent(UUID.randomUUID(), customer, UUID.randomUUID(),
                UUID.randomUUID(), "10000", "VND", base.plus(Duration.ofMinutes(18)));
        fraudDetectionService.evaluateMoneyTransferred(thirdExternal);

        assertThat(alertRulesFor(thirdExternal.eventId())).containsExactly("MANY_RECIPIENTS");
    }

    @Test
    void concurrentDuplicateDeliveries_evaluateExactlyOnce() throws Exception {
        MoneyTransferredEvent event = transferEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), "75000000", "VND", Instant.parse("2026-12-28T10:00:00Z"));
        int deliveries = 6;
        ExecutorService executor = Executors.newFixedThreadPool(deliveries);
        try {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < deliveries; i++) {
                tasks.add(() -> fraudDetectionService.evaluateMoneyTransferred(event));
            }
            int processed = 0;
            for (Future<Boolean> result : executor.invokeAll(tasks)) {
                if (result.get(30, TimeUnit.SECONDS)) {
                    processed++;
                }
            }
            assertThat(processed).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }

        assertThat(inboxCount()).isEqualTo(1L);
        assertThat(observationCount()).isEqualTo(1L);
        assertThat(alertCount()).isEqualTo(1L);
    }

    @Test
    void failureWhileSavingAlert_rollsBackInboxAndObservationForCleanRetry() {
        MoneyTransferredEvent event = transferEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), "60000000", "VND", Instant.parse("2026-12-28T10:00:00Z"));
        jdbcTemplate.execute("alter table fraud_alerts add constraint reject_test_alert "
                + "check (rule_code <> 'HIGH_AMOUNT') not valid");
        try {
            assertThatThrownBy(() -> fraudDetectionService.evaluateMoneyTransferred(event))
                    .hasStackTraceContaining("reject_test_alert");
        } finally {
            jdbcTemplate.execute("alter table fraud_alerts drop constraint reject_test_alert");
        }

        assertThat(inboxCount()).isZero();
        assertThat(observationCount()).isZero();
        assertThat(alertCount()).isZero();

        assertThat(fraudDetectionService.evaluateMoneyTransferred(event)).isTrue();
        assertThat(alertRulesFor(event.eventId())).containsExactly("HIGH_AMOUNT");
    }

    @Test
    void malformedEvent_isRejectedWithoutTouchingInbox() {
        MoneyTransferredEvent invalid = new MoneyTransferredEvent(UUID.randomUUID(), "MoneyTransferred", 2,
                "2026-12-28T10:00:00Z", UUID.randomUUID(),
                new MoneyTransferredEvent.Data(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                        UUID.randomUUID(), UUID.randomUUID(), "100", "VND"));

        assertThatThrownBy(() -> fraudDetectionService.evaluateMoneyTransferred(invalid))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(inboxCount()).isZero();
    }

    private MoneyTransferredEvent transferEvent(UUID eventId, UUID fromCustomerId, UUID toCustomerId,
                                                UUID toAccountId, String amount, String currency, Instant occurredAt) {
        UUID txId = UUID.randomUUID();
        return new MoneyTransferredEvent(eventId, "MoneyTransferred", 1, occurredAt.toString(), txId,
                new MoneyTransferredEvent.Data(txId, UUID.randomUUID(), toAccountId, fromCustomerId,
                        toCustomerId, amount, currency));
    }

    private List<String> alertRulesFor(UUID eventId) {
        return jdbcTemplate.queryForList(
                "select rule_code from fraud_alerts where event_id = ? order by rule_code",
                String.class, eventId);
    }

    private long inboxCount() {
        return jdbcTemplate.queryForObject("select count(*) from inbox_events", Long.class);
    }

    private long observationCount() {
        return jdbcTemplate.queryForObject("select count(*) from transfer_observations", Long.class);
    }

    private long alertCount() {
        return jdbcTemplate.queryForObject("select count(*) from fraud_alerts", Long.class);
    }
}
