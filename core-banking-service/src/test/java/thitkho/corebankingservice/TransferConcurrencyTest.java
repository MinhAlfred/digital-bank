package thitkho.corebankingservice;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import thitkho.corebankingservice.common.dto.external.customer.CustomerInfo;
import thitkho.corebankingservice.common.dto.transfer.CreateTransferRequest;
import thitkho.corebankingservice.common.dto.transfer.TransferResponse;
import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.config.JpaAuditingConfiguration;
import thitkho.corebankingservice.integration.customer.CustomerGateway;
import thitkho.corebankingservice.mapper.TransferMapperImpl;
import thitkho.corebankingservice.repository.LedgerRepository;
import thitkho.corebankingservice.service.TransferService;
import thitkho.corebankingservice.service.impl.TransferServiceImpl;
import thitkho.corebankingservice.support.LedgerPostingTestConfiguration;
import thitkho.corebankingservice.support.LedgerTestFixture;
import thitkho.corebankingservice.support.PostgresTestConfiguration;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=validate", "spring.jpa.open-in-view=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({JpaAuditingConfiguration.class, PostgresTestConfiguration.class, LedgerPostingTestConfiguration.class,
        TransferMapperImpl.class, TransferServiceImpl.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class TransferConcurrencyTest {
    @Autowired private TransferService transferService;
    @Autowired private LedgerRepository ledgerRepository;
    @Autowired private LedgerTestFixture ledgerTestFixture;
    @Autowired private PlatformTransactionManager platformTransactionManager;
    @MockitoBean private CustomerGateway customerGateway;

    private UUID senderCustomerId;
    private UUID receiverCustomerId;
    private String senderToken;
    private String receiverToken;
    private String senderActor;
    private UUID source;
    private UUID destination;

    @BeforeEach
    void setUp() {
        senderCustomerId = UUID.randomUUID();
        receiverCustomerId = UUID.randomUUID();
        senderToken = "token-" + senderCustomerId;
        receiverToken = "token-" + receiverCustomerId;
        senderActor = "customer:" + senderCustomerId;

        ledgerTestFixture.authenticate("setup-" + UUID.randomUUID());
        source = ledgerTestFixture.customer(senderCustomerId, "VND");
        destination = ledgerTestFixture.customer(receiverCustomerId, "VND");
        ledgerTestFixture.fund(source, "VND", "100000");

        given(customerGateway.findCurrentCustomer(senderToken))
                .willReturn(Optional.of(new CustomerInfo(senderCustomerId, "ACTIVE")));
        given(customerGateway.findCurrentCustomer(receiverToken))
                .willReturn(Optional.of(new CustomerInfo(receiverCustomerId, "ACTIVE")));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void concurrentTransfersFromSameSource_cannotOverdrawAccount() throws Exception {
        UUID thirdAccount = ledgerTestFixture.customer(UUID.randomUUID(), "VND");
        List<TransferOutcome> outcomes = runConcurrently(
                () -> execute("spend-1", new CreateTransferRequest(source, destination,
                        new BigDecimal("100000"), "VND", "First"), senderToken),
                () -> execute("spend-2", new CreateTransferRequest(source, thirdAccount,
                        new BigDecimal("100000"), "VND", "Second"), senderToken));

        assertThat(outcomes.stream().filter(outcome -> outcome.response() != null).count()).isEqualTo(1);
        assertThat(outcomes.stream().map(TransferOutcome::error).filter(error -> error != null).toList())
                .containsExactly("INSUFFICIENT_FUNDS");
        assertThat(ledgerTestFixture.balance(source)).isZero();
        assertThat(ledgerTestFixture.balance(destination) + ledgerTestFixture.balance(thirdAccount)).isEqualTo(100000L);
        assertThat(ledgerTestFixture.journalCount(senderActor)).isEqualTo(1L);
        ledgerTestFixture.assertReconciled(source, destination, thirdAccount);
    }

    @Test
    void concurrentOppositeDirectionTransfers_completeWithoutDeadlock() throws Exception {
        ledgerTestFixture.fund(destination, "VND", "100000");

        List<TransferOutcome> outcomes = runConcurrently(
                () -> execute("forward", new CreateTransferRequest(source, destination,
                        new BigDecimal("100000"), "VND", "A to B"), senderToken),
                () -> execute("backward", new CreateTransferRequest(destination, source,
                        new BigDecimal("100000"), "VND", "B to A"), receiverToken));

        assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome.error()).isNull());
        assertThat(ledgerTestFixture.balance(source)).isEqualTo(100000L);
        assertThat(ledgerTestFixture.balance(destination)).isEqualTo(100000L);
        ledgerTestFixture.assertReconciled(source, destination);
    }

    @Test
    void concurrentIdenticalRetries_commitOnceAndReturnIdenticalResponse() throws Exception {
        CreateTransferRequest request = new CreateTransferRequest(source, destination,
                new BigDecimal("100000"), "VND", "Retry after timeout");
        String key = "duplicate-" + UUID.randomUUID();

        List<TransferOutcome> outcomes = runConcurrently(
                () -> execute(key, request, senderToken),
                () -> execute(key, request, senderToken));

        assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome.error()).isNull());
        assertThat(outcomes.getFirst().response()).isEqualTo(outcomes.getLast().response());
        assertThat(ledgerTestFixture.entryCount(outcomes.getFirst().response().id())).isEqualTo(2L);
        assertThat(ledgerTestFixture.receiptCount(senderActor, key)).isEqualTo(1L);
        assertThat(ledgerTestFixture.balance(source)).isZero();
        assertThat(ledgerTestFixture.balance(destination)).isEqualTo(100000L);
        ledgerTestFixture.assertReconciled(source, destination);
    }

    @Test
    void concurrentConflictingPayloadWithSameKey_commitsOneAndRejectsOther() throws Exception {
        String key = "conflict-" + UUID.randomUUID();
        List<TransferOutcome> outcomes = runConcurrently(
                () -> execute(key, new CreateTransferRequest(source, destination,
                        new BigDecimal("10000"), "VND", "Payload A"), senderToken),
                () -> execute(key, new CreateTransferRequest(source, destination,
                        new BigDecimal("20000"), "VND", "Payload B"), senderToken));

        assertThat(outcomes.stream().filter(outcome -> outcome.response() != null).count()).isEqualTo(1);
        assertThat(outcomes.stream().map(TransferOutcome::error).filter(error -> error != null).toList())
                .containsExactly("IDEMPOTENCY_CONFLICT");
        assertThat(ledgerTestFixture.journalCount(senderActor)).isEqualTo(1L);
        assertThat(ledgerTestFixture.receiptCount(senderActor, key)).isEqualTo(1L);
        assertThat(ledgerTestFixture.balance(destination)).isIn(10000L, 20000L);
        ledgerTestFixture.assertReconciled(source, destination);
    }

    @Test
    void lockedAccountTimeout_rollsBackCleanlyAndAllowsClientRetryWithSameKey() {
        String key = "lock-timeout-" + UUID.randomUUID();
        CreateTransferRequest request = new CreateTransferRequest(source, destination,
                new BigDecimal("100000"), "VND", "Timeout then retry");
        TransactionTemplate transactionTemplate = new TransactionTemplate(platformTransactionManager);

        try (var executorService = Executors.newSingleThreadExecutor()) {
            transactionTemplate.executeWithoutResult(status -> {
                assertThat(ledgerRepository.lockAccounts(List.of(source))).hasSize(1);
                Future<TransferResponse> future = executorService.submit(() ->
                        transferService.transfer(key, request, senderToken));
                assertThatThrownBy(() -> future.get(10, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(DataAccessException.class);
            });
        }

        assertThat(ledgerTestFixture.journalCount(senderActor)).isZero();
        assertThat(ledgerTestFixture.receiptCount(senderActor, key)).isZero();
        assertThat(ledgerTestFixture.balance(source)).isEqualTo(100000L);
        assertThat(ledgerTestFixture.balance(destination)).isZero();

        TransferResponse retried = transferService.transfer(key, request, senderToken);
        assertThat(ledgerTestFixture.entryCount(retried.id())).isEqualTo(2L);
        assertThat(ledgerTestFixture.balance(source)).isZero();
        assertThat(ledgerTestFixture.balance(destination)).isEqualTo(100000L);
        ledgerTestFixture.assertReconciled(source, destination);
    }

    private List<TransferOutcome> runConcurrently(Callable<TransferOutcome> first,
                                                  Callable<TransferOutcome> second) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var executorService = Executors.newFixedThreadPool(2)) {
            Future<TransferOutcome> firstFuture = executorService.submit(() -> runSynchronized(first, ready, start));
            Future<TransferOutcome> secondFuture = executorService.submit(() -> runSynchronized(second, ready, start));
            try {
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                start.countDown();
            }
            return List.of(firstFuture.get(20, TimeUnit.SECONDS), secondFuture.get(20, TimeUnit.SECONDS));
        }
    }

    private TransferOutcome runSynchronized(Callable<TransferOutcome> action, CountDownLatch ready,
                                            CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Concurrent transfer test did not start");
        }
        return action.call();
    }

    private TransferOutcome execute(String key, CreateTransferRequest request, String token) {
        try {
            return new TransferOutcome(transferService.transfer(key, request, token), null);
        } catch (BusinessException exception) {
            return new TransferOutcome(null, exception.getErrorCode());
        }
    }

    private record TransferOutcome(TransferResponse response, String error) {
    }
}
