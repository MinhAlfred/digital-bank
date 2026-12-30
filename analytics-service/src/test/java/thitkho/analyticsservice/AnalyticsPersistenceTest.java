package thitkho.analyticsservice;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import thitkho.analyticsservice.common.dto.analytics.TransferMetricsSummary;
import thitkho.analyticsservice.common.dto.external.corebanking.MoneyTransferredEvent;
import thitkho.analyticsservice.common.dto.external.corebanking.TransferFailedEvent;
import thitkho.analyticsservice.repository.InboxRepository;
import thitkho.analyticsservice.repository.TransferMetricsRepository;
import thitkho.analyticsservice.service.AnalyticsService;
import thitkho.analyticsservice.service.impl.AnalyticsServiceImpl;

import java.math.BigDecimal;
import java.time.Clock;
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

/** Real PostgreSQL (Docker) and real Flyway migration; verifies hourly aggregates, error rate, and inbox idempotency. */
class AnalyticsPersistenceTest {
    private static PostgreSQLContainer<?> postgres;
    private static DriverManagerDataSource dataSource;

    private JdbcTemplate jdbcTemplate;
    private AnalyticsService analyticsService;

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
        jdbcTemplate.update("delete from transfer_failure_reasons_hourly");
        jdbcTemplate.update("delete from transfer_metrics_hourly");
        jdbcTemplate.update("delete from inbox_events");
        analyticsService = new AnalyticsServiceImpl(
                new InboxRepository(dataSource),
                new TransferMetricsRepository(dataSource),
                new DataSourceTransactionManager(dataSource),
                Clock.fixed(Instant.parse("2026-12-28T12:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void aggregatesSuccessTotalAmountAndErrorRateByTimeWindowAndCurrency() {
        Instant h10 = Instant.parse("2026-12-28T10:15:00Z");
        Instant h11 = Instant.parse("2026-12-28T11:45:00Z");

        analyticsService.handleMoneyTransferred(successEvent(UUID.randomUUID(), "100000", "VND", h10));
        analyticsService.handleMoneyTransferred(successEvent(UUID.randomUUID(), "250000", "VND", h10.plusSeconds(30)));
        analyticsService.handleTransferFailed(failedEvent(UUID.randomUUID(), "500000", "VND",
                "INSUFFICIENT_FUNDS", h10.plusSeconds(60)));
        // Different hour and different currency.
        analyticsService.handleMoneyTransferred(successEvent(UUID.randomUUID(), "12.50", "USD", h10));
        analyticsService.handleMoneyTransferred(successEvent(UUID.randomUUID(), "400000", "VND", h11));

        TransferMetricsSummary hour10Vnd = analyticsService.getSummary(
                Instant.parse("2026-12-28T10:00:00Z"), Instant.parse("2026-12-28T11:00:00Z"), "VND");
        assertThat(hour10Vnd.successCount()).isEqualTo(2L);
        assertThat(hour10Vnd.failureCount()).isEqualTo(1L);
        assertThat(hour10Vnd.totalCount()).isEqualTo(3L);
        assertThat(hour10Vnd.totalAmount()).isEqualByComparingTo("350000");
        assertThat(hour10Vnd.errorRate()).isEqualByComparingTo("0.3333");

        TransferMetricsSummary twoHoursVnd = analyticsService.getSummary(
                Instant.parse("2026-12-28T10:00:00Z"), Instant.parse("2026-12-28T12:00:00Z"), "VND");
        assertThat(twoHoursVnd.successCount()).isEqualTo(3L);
        assertThat(twoHoursVnd.failureCount()).isEqualTo(1L);
        assertThat(twoHoursVnd.totalCount()).isEqualTo(4L);
        assertThat(twoHoursVnd.totalAmount()).isEqualByComparingTo("750000");
        assertThat(twoHoursVnd.errorRate()).isEqualByComparingTo("0.2500");

        TransferMetricsSummary hour10Usd = analyticsService.getSummary(
                Instant.parse("2026-12-28T10:00:00Z"), Instant.parse("2026-12-28T11:00:00Z"), "USD");
        assertThat(hour10Usd.successCount()).isEqualTo(1L);
        assertThat(hour10Usd.failureCount()).isZero();
        assertThat(hour10Usd.totalAmount()).isEqualByComparingTo("12.50");
        assertThat(hour10Usd.errorRate()).isEqualByComparingTo("0.0000");

        assertThat(jdbcTemplate.queryForObject("""
                select failure_count from transfer_failure_reasons_hourly
                where currency = 'VND' and error_code = 'INSUFFICIENT_FUNDS'
                """, Long.class)).isEqualTo(1L);
    }

    @Test
    void concurrentDuplicateDeliveries_countExactlyOnce() throws Exception {
        MoneyTransferredEvent event = successEvent(UUID.randomUUID(), "100000", "VND",
                Instant.parse("2026-12-28T10:00:00Z"));
        int deliveries = 6;
        ExecutorService executor = Executors.newFixedThreadPool(deliveries);
        try {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < deliveries; i++) {
                tasks.add(() -> analyticsService.handleMoneyTransferred(event));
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

        TransferMetricsSummary summary = analyticsService.getSummary(
                Instant.parse("2026-12-28T10:00:00Z"), Instant.parse("2026-12-28T11:00:00Z"), "VND");
        assertThat(summary.successCount()).isEqualTo(1L);
        assertThat(summary.totalAmount()).isEqualByComparingTo("100000");
        assertThat(inboxCount()).isEqualTo(1L);
    }

    @Test
    void failureUpdatingMetrics_rollsBackInboxSoRedeliveryRetriesCleanly() {
        MoneyTransferredEvent event = successEvent(UUID.randomUUID(), "100000", "VND",
                Instant.parse("2026-12-28T10:00:00Z"));
        jdbcTemplate.execute("alter table transfer_metrics_hourly add constraint reject_test_metric "
                + "check (currency <> 'VND') not valid");
        try {
            assertThatThrownBy(() -> analyticsService.handleMoneyTransferred(event))
                    .hasStackTraceContaining("reject_test_metric");
        } finally {
            jdbcTemplate.execute("alter table transfer_metrics_hourly drop constraint reject_test_metric");
        }

        assertThat(inboxCount()).isZero();

        assertThat(analyticsService.handleMoneyTransferred(event)).isTrue();
        TransferMetricsSummary summary = analyticsService.getSummary(
                Instant.parse("2026-12-28T10:00:00Z"), Instant.parse("2026-12-28T11:00:00Z"), "VND");
        assertThat(summary.successCount()).isEqualTo(1L);
        assertThat(summary.totalAmount()).isEqualByComparingTo("100000");
    }

    @Test
    void emptyWindow_returnsZeroTotalsAndZeroErrorRate() {
        TransferMetricsSummary summary = analyticsService.getSummary(
                Instant.parse("2026-12-28T08:00:00Z"), Instant.parse("2026-12-28T09:00:00Z"), "VND");

        assertThat(summary.totalCount()).isZero();
        assertThat(summary.totalAmount()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(summary.errorRate()).isEqualByComparingTo("0.0000");
    }

    @Test
    void malformedEvents_areRejectedWithoutTouchingInbox() {
        MoneyTransferredEvent badSuccess = new MoneyTransferredEvent(UUID.randomUUID(), "MoneyTransferred", 2,
                "2026-12-28T10:00:00Z", UUID.randomUUID(),
                new MoneyTransferredEvent.Data(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                        UUID.randomUUID(), UUID.randomUUID(), "100", "VND"));
        TransferFailedEvent badFailure = new TransferFailedEvent(UUID.randomUUID(), "TransferFailed", 1,
                "not-a-timestamp", UUID.randomUUID(),
                new TransferFailedEvent.Data(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                        UUID.randomUUID(), "100", "VND", "INSUFFICIENT_FUNDS"));

        assertThatThrownBy(() -> analyticsService.handleMoneyTransferred(badSuccess))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> analyticsService.handleTransferFailed(badFailure))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(inboxCount()).isZero();
    }

    private MoneyTransferredEvent successEvent(UUID eventId, String amount, String currency, Instant occurredAt) {
        UUID txId = UUID.randomUUID();
        return new MoneyTransferredEvent(eventId, "MoneyTransferred", 1, occurredAt.toString(), txId,
                new MoneyTransferredEvent.Data(txId, UUID.randomUUID(), UUID.randomUUID(),
                        UUID.randomUUID(), UUID.randomUUID(), amount, currency));
    }

    private TransferFailedEvent failedEvent(UUID eventId, String amount, String currency,
                                            String errorCode, Instant occurredAt) {
        UUID attemptId = UUID.randomUUID();
        return new TransferFailedEvent(eventId, "TransferFailed", 1, occurredAt.toString(), attemptId,
                new TransferFailedEvent.Data(attemptId, UUID.randomUUID(), UUID.randomUUID(),
                        UUID.randomUUID(), amount, currency, errorCode));
    }

    private long inboxCount() {
        return jdbcTemplate.queryForObject("select count(*) from inbox_events", Long.class);
    }
}
