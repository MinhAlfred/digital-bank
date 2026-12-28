package thitkho.notificationservice;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import thitkho.notificationservice.common.dto.external.corebanking.MoneyTransferredEvent;
import thitkho.notificationservice.repository.InboxRepository;
import thitkho.notificationservice.repository.NotificationRepository;
import thitkho.notificationservice.service.NotificationService;
import thitkho.notificationservice.service.impl.NotificationServiceImpl;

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

/** Real PostgreSQL (Docker) and the real Flyway migration; no Spring context or broker is needed. */
class NotificationInboxPersistenceTest {
    private static PostgreSQLContainer<?> postgres;
    private static DriverManagerDataSource dataSource;

    private JdbcTemplate jdbcTemplate;
    private NotificationService notificationService;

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
        jdbcTemplate.update("delete from notifications");
        jdbcTemplate.update("delete from inbox_events");
        notificationService = new NotificationServiceImpl(new InboxRepository(dataSource),
                new NotificationRepository(dataSource), new DataSourceTransactionManager(dataSource),
                Clock.fixed(Instant.parse("2026-12-23T00:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void firstDelivery_createsSenderAndReceiverNotificationsOnce() {
        MoneyTransferredEvent event = transferEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());

        assertThat(notificationService.handleMoneyTransferred(event)).isTrue();

        assertThat(jdbcTemplate.queryForList(
                "select notification_type from notifications where event_id = ? order by notification_type",
                String.class, event.eventId())).containsExactly("TRANSFER_RECEIVED", "TRANSFER_SENT");
        assertThat(jdbcTemplate.queryForObject("select message from notifications where customer_id = ?",
                String.class, event.data().fromCustomerId())).isEqualTo("You sent 100000 VND");
        assertThat(inboxCount()).isEqualTo(1L);
    }

    @Test
    void redeliveredEvent_hasNoSecondBusinessEffect() {
        MoneyTransferredEvent event = transferEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());

        assertThat(notificationService.handleMoneyTransferred(event)).isTrue();
        assertThat(notificationService.handleMoneyTransferred(event)).isFalse();
        assertThat(notificationService.handleMoneyTransferred(event)).isFalse();

        assertThat(notificationCount()).isEqualTo(2L);
        assertThat(inboxCount()).isEqualTo(1L);
    }

    @Test
    void concurrentDuplicateDeliveries_applyExactlyOnce() throws Exception {
        MoneyTransferredEvent event = transferEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        int deliveries = 8;
        ExecutorService executor = Executors.newFixedThreadPool(deliveries);
        try {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < deliveries; i++) {
                tasks.add(() -> notificationService.handleMoneyTransferred(event));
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

        assertThat(notificationCount()).isEqualTo(2L);
        assertThat(inboxCount()).isEqualTo(1L);
    }

    @Test
    void transferBetweenOwnAccounts_notifiesTheSameCustomerAsSenderAndReceiver() {
        UUID customer = UUID.randomUUID();

        assertThat(notificationService.handleMoneyTransferred(transferEvent(UUID.randomUUID(), customer, customer)))
                .isTrue();

        assertThat(notificationCount()).isEqualTo(2L);
    }

    @Test
    void failureWhileCreatingNotifications_rollsBackInboxSoRedeliveryRetriesTheWork() {
        MoneyTransferredEvent event = transferEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        jdbcTemplate.execute("alter table notifications add constraint reject_test_notification "
                + "check (notification_type <> 'TRANSFER_RECEIVED') not valid");
        try {
            assertThatThrownBy(() -> notificationService.handleMoneyTransferred(event))
                    .hasStackTraceContaining("reject_test_notification");
        } finally {
            jdbcTemplate.execute("alter table notifications drop constraint reject_test_notification");
        }
        assertThat(inboxCount()).isZero();
        assertThat(notificationCount()).isZero();

        assertThat(notificationService.handleMoneyTransferred(event)).isTrue();
        assertThat(notificationCount()).isEqualTo(2L);
    }

    @Test
    void malformedEvent_isRejectedWithoutTouchingTheInbox() {
        MoneyTransferredEvent wrongVersion = new MoneyTransferredEvent(UUID.randomUUID(), "MoneyTransferred", 2,
                "2026-12-23T00:00:00Z", UUID.randomUUID(), transferEvent(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID()).data());

        assertThatThrownBy(() -> notificationService.handleMoneyTransferred(wrongVersion))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(inboxCount()).isZero();
    }

    private MoneyTransferredEvent transferEvent(UUID eventId, UUID fromCustomerId, UUID toCustomerId) {
        UUID transactionId = UUID.randomUUID();
        return new MoneyTransferredEvent(eventId, "MoneyTransferred", 1, "2026-12-23T00:00:00Z", transactionId,
                new MoneyTransferredEvent.Data(transactionId, UUID.randomUUID(), UUID.randomUUID(), fromCustomerId,
                        toCustomerId, "100000", "VND"));
    }

    private long inboxCount() {
        return jdbcTemplate.queryForObject("select count(*) from inbox_events", Long.class);
    }

    private long notificationCount() {
        return jdbcTemplate.queryForObject("select count(*) from notifications", Long.class);
    }
}
