package thitkho.corebankingservice;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import thitkho.corebankingservice.common.dto.external.customer.CustomerInfo;
import thitkho.corebankingservice.common.dto.transfer.CreateTransferRequest;
import thitkho.corebankingservice.common.dto.transfer.TransferResponse;
import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.config.JpaAuditingConfiguration;
import thitkho.corebankingservice.config.OutboxProperties;
import thitkho.corebankingservice.integration.customer.CustomerGateway;
import thitkho.corebankingservice.integration.kafka.OutboxRelay;
import thitkho.corebankingservice.mapper.TransferMapperImpl;
import thitkho.corebankingservice.repository.OutboxRepository;
import thitkho.corebankingservice.service.TransferService;
import thitkho.corebankingservice.service.impl.TransferServiceImpl;
import thitkho.corebankingservice.support.LedgerPostingTestConfiguration;
import thitkho.corebankingservice.support.LedgerTestFixture;
import thitkho.corebankingservice.support.PostgresTestConfiguration;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=validate", "spring.jpa.open-in-view=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({JpaAuditingConfiguration.class, PostgresTestConfiguration.class, LedgerPostingTestConfiguration.class,
        TransferMapperImpl.class, TransferServiceImpl.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OutboxPersistenceTest {
    /** Matches the fixed test clock the transfer is posted with. */
    private static final Instant POSTED_AT = Instant.parse("2026-11-22T00:00:00Z");

    @Autowired private TransferService transferService;
    @Autowired private LedgerTestFixture ledgerTestFixture;
    @Autowired private OutboxRepository outboxRepository;
    @Autowired private DataSource dataSource;
    @MockitoBean private CustomerGateway customerGateway;

    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final OutboxProperties outboxProperties = new OutboxProperties(50, Duration.ofSeconds(60),
            Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ofSeconds(30));
    private JdbcTemplate jdbcTemplate;
    private UUID senderCustomerId;
    private UUID receiverCustomerId;
    private String senderToken;
    private UUID source;
    private UUID destination;

    @BeforeEach
    void setUp() {
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("delete from outbox_events");
        senderCustomerId = UUID.randomUUID();
        receiverCustomerId = UUID.randomUUID();
        senderToken = "token-" + senderCustomerId;
        ledgerTestFixture.authenticate("setup-" + UUID.randomUUID());
        source = ledgerTestFixture.customer(senderCustomerId, "VND");
        destination = ledgerTestFixture.customer(receiverCustomerId, "VND");
        given(customerGateway.findCurrentCustomer(senderToken))
                .willReturn(Optional.of(new CustomerInfo(senderCustomerId, "ACTIVE")));
        ledgerTestFixture.fund(source, "VND", "500000");
        // Funding is a generic ledger posting and must not publish a business event.
        assertThat(outboxCount()).isZero();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void transfer_appendsOneMoneyTransferredEventAtomicallyWithTheJournal() {
        TransferResponse response = transfer("outbox-" + UUID.randomUUID(), "100000");

        Map<String, Object> row = jdbcTemplate.queryForMap("""
                select id, aggregate_type, aggregate_id, event_type, topic, event_key, payload::text as payload,
                       attempts, published_at
                from outbox_events
                """);
        assertThat(row.get("aggregate_type")).isEqualTo("TRANSACTION");
        assertThat(row.get("aggregate_id")).isEqualTo(response.id());
        assertThat(row.get("event_type")).isEqualTo("MoneyTransferred");
        assertThat(row.get("topic")).isEqualTo("core-banking.money-transferred.v1");
        assertThat(row.get("event_key")).isEqualTo(response.id().toString());
        assertThat(row.get("attempts")).isEqualTo(0);
        assertThat(row.get("published_at")).isNull();
        var event = jsonMapper.readTree((String) row.get("payload"));
        assertThat(event.get("eventId").asString()).isEqualTo(row.get("id").toString());
        assertThat(event.get("data").get("amount").asString()).isEqualTo("100000");
        assertThat(event.get("data").get("fromCustomerId").asString()).isEqualTo(senderCustomerId.toString());
        assertThat(event.get("data").get("toCustomerId").asString()).isEqualTo(receiverCustomerId.toString());
    }

    @Test
    void idempotentReplay_returnsStoredResultWithoutASecondEvent() {
        String key = "replay-" + UUID.randomUUID();

        TransferResponse first = transfer(key, "100000");
        TransferResponse replay = transfer(key, "100000");

        assertThat(replay).isEqualTo(first);
        assertThat(outboxCount()).isEqualTo(1L);
    }

    @Test
    void rejectedTransfer_publishesOnlyATransferFailedEventAndNoMoneyTransferred() {
        assertThatThrownBy(() -> transfer("too-much-" + UUID.randomUUID(), "900000"))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode()).isEqualTo("INSUFFICIENT_FUNDS"));

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "select event_type, topic, event_key, payload::text as payload from outbox_events");
        assertThat(row.get("event_type")).isEqualTo("TransferFailed");
        assertThat(row.get("topic")).isEqualTo("core-banking.transfer-failed.v1");
        assertThat(row.get("event_key")).isEqualTo(source.toString());
        var data = jsonMapper.readTree((String) row.get("payload")).get("data");
        assertThat(data.get("errorCode").asString()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(data.get("customerId").asString()).isEqualTo(senderCustomerId.toString());
        assertThat(data.get("amount").asString()).isEqualTo("900000");
        assertThat(outboxCount()).isEqualTo(1L);
    }

    @Test
    void idempotencyKeyReusedWithDifferentPayload_isNotCountedAsAFailedTransfer() {
        String key = "conflict-" + UUID.randomUUID();
        transfer(key, "100000");

        assertThatThrownBy(() -> transfer(key, "200000")).isInstanceOfSatisfying(BusinessException.class,
                exception -> assertThat(exception.getErrorCode()).isEqualTo("IDEMPOTENCY_CONFLICT"));

        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from outbox_events where event_type = 'TransferFailed'", Long.class)).isZero();
    }

    @Test
    void failedAttemptCannotBeRecorded_clientStillGetsTheBusinessError() {
        jdbcTemplate.execute("""
                alter table outbox_events add constraint reject_test_failed check (event_type <> 'TransferFailed') not valid
                """);
        try {
            assertThatThrownBy(() -> transfer("too-much-" + UUID.randomUUID(), "900000"))
                    .isInstanceOfSatisfying(BusinessException.class,
                            exception -> assertThat(exception.getErrorCode()).isEqualTo("INSUFFICIENT_FUNDS"));
        } finally {
            jdbcTemplate.execute("alter table outbox_events drop constraint reject_test_failed");
        }

        assertThat(outboxCount()).isZero();
    }

    @Test
    void outboxWriteFailure_rollsBackJournalAndBalances() {
        long sourceBalance = ledgerTestFixture.balance(source);
        jdbcTemplate.execute("""
                alter table outbox_events add constraint reject_test_outbox check (event_type <> 'MoneyTransferred') not valid
                """);
        try {
            assertThatThrownBy(() -> transfer("outbox-fail-" + UUID.randomUUID(), "100000"))
                    .isInstanceOf(DataAccessException.class)
                    .hasStackTraceContaining("reject_test_outbox");
        } finally {
            jdbcTemplate.execute("alter table outbox_events drop constraint reject_test_outbox");
        }

        assertThat(outboxCount()).isZero();
        assertThat(ledgerTestFixture.balance(source)).isEqualTo(sourceBalance);
        assertThat(ledgerTestFixture.balance(destination)).isZero();
    }

    @Test
    void publisherDownAfterCommit_eventIsPublishedAfterRecovery() {
        TransferResponse response = transfer("recover-" + UUID.randomUUID(), "100000");
        KafkaTemplate<String, String> unavailableBroker = broker(false);

        // The service is up and polling, but Kafka is not reachable: the committed event stays pending.
        assertThat(relay(unavailableBroker, POSTED_AT.plusSeconds(1)).publishPending()).isZero();
        Map<String, Object> pending = jdbcTemplate.queryForMap(
                "select attempts, published_at, last_error, next_attempt_at from outbox_events");
        assertThat(pending.get("attempts")).isEqualTo(1);
        assertThat(pending.get("published_at")).isNull();
        assertThat((String) pending.get("last_error")).contains("broker down");

        // Not yet due: backing off, so an immediate poll sends nothing.
        KafkaTemplate<String, String> recoveredBroker = broker(true);
        assertThat(relay(recoveredBroker, POSTED_AT.plusSeconds(1)).publishPending()).isZero();

        // After the backoff, the recovered service publishes the very same event.
        assertThat(relay(recoveredBroker, POSTED_AT.plusSeconds(10)).publishPending()).isEqualTo(1);
        List<ProducerRecord<String, String>> sent = sentRecords(recoveredBroker);
        assertThat(sent).singleElement().satisfies(record -> {
            assertThat(record.topic()).isEqualTo("core-banking.money-transferred.v1");
            assertThat(record.key()).isEqualTo(response.id().toString());
        });
        assertThat(jdbcTemplate.queryForObject("select published_at from outbox_events", Object.class)).isNotNull();
        assertThat(relay(recoveredBroker, POSTED_AT.plusSeconds(20)).publishPending()).isZero();
    }

    @Test
    void relayCrashedMidPublish_rowIsReclaimedOnlyAfterTheLeaseExpires() {
        transfer("crash-" + UUID.randomUUID(), "100000");

        // A relay claims the row and dies before marking it published.
        assertThat(outboxRepository.claimDue(POSTED_AT.plusSeconds(1), POSTED_AT.plusSeconds(61), 50)).hasSize(1);

        KafkaTemplate<String, String> broker = broker(true);
        assertThat(relay(broker, POSTED_AT.plusSeconds(30)).publishPending()).isZero();
        assertThat(relay(broker, POSTED_AT.plusSeconds(62)).publishPending()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("select attempts from outbox_events", Integer.class)).isEqualTo(2);
    }

    private TransferResponse transfer(String key, String amount) {
        return transferService.transfer(key,
                new CreateTransferRequest(source, destination, new BigDecimal(amount), "VND", "Outbox test"),
                senderToken);
    }

    private OutboxRelay relay(KafkaTemplate<String, String> broker, Instant now) {
        return new OutboxRelay(outboxRepository, broker, outboxProperties, Clock.fixed(now, ZoneOffset.UTC));
    }

    @SuppressWarnings("unchecked")
    private KafkaTemplate<String, String> broker(boolean available) {
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        given(kafkaTemplate.send(any(ProducerRecord.class))).willReturn(available
                ? CompletableFuture.completedFuture(null)
                : CompletableFuture.failedFuture(new IllegalStateException("broker down")));
        return kafkaTemplate;
    }

    @SuppressWarnings("unchecked")
    private List<ProducerRecord<String, String>> sentRecords(KafkaTemplate<String, String> kafkaTemplate) {
        var captor = org.mockito.ArgumentCaptor.forClass(ProducerRecord.class);
        org.mockito.Mockito.verify(kafkaTemplate, org.mockito.Mockito.atLeastOnce()).send(captor.capture());
        return (List<ProducerRecord<String, String>>) (List<?>) captor.getAllValues();
    }

    private long outboxCount() {
        return jdbcTemplate.queryForObject("select count(*) from outbox_events", Long.class);
    }
}
