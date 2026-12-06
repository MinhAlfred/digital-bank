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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import thitkho.corebankingservice.common.dto.ledger.LedgerPostingResponse;
import thitkho.corebankingservice.common.dto.ledger.PostLedgerRequest;
import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.config.JpaAuditingConfiguration;
import thitkho.corebankingservice.repository.LedgerRepository;
import thitkho.corebankingservice.service.LedgerService;
import thitkho.corebankingservice.support.LedgerPostingTestConfiguration;
import thitkho.corebankingservice.support.LedgerTestFixture;
import thitkho.corebankingservice.support.PostgresTestConfiguration;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=validate", "spring.jpa.open-in-view=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({JpaAuditingConfiguration.class, PostgresTestConfiguration.class, LedgerPostingTestConfiguration.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LedgerPostingConcurrencyTest {
    @Autowired private LedgerService ledgerService;
    @Autowired private LedgerRepository ledgerRepository;
    @Autowired private LedgerTestFixture ledgerTestFixture;
    @Autowired private PlatformTransactionManager platformTransactionManager;
    private UUID source;
    private UUID destination;
    private String actor;

    @BeforeEach
    void setUp() {
        actor = "concurrency-" + UUID.randomUUID();
        ledgerTestFixture.authenticate(actor);
        source = ledgerTestFixture.customer("VND");
        destination = ledgerTestFixture.customer("VND");
        ledgerTestFixture.fund(source, "VND", "100000");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void concurrentSpending_cannotSpendTheSameAvailableFundsTwice() throws Exception {
        UUID third = ledgerTestFixture.customer("VND");
        List<PostingOutcome> outcomes = concurrently(
                ledgerTestFixture.transfer("spend-one", source, destination, "100000"),
                ledgerTestFixture.transfer("spend-two", source, third, "100000"));

        assertThat(outcomes.stream().filter(result -> result.response() != null).count()).isEqualTo(1);
        assertThat(outcomes.stream().map(PostingOutcome::error).filter(error -> error != null).toList())
                .containsExactly("INSUFFICIENT_FUNDS");
        assertThat(ledgerTestFixture.balance(source)).isZero();
        assertThat(ledgerTestFixture.balance(destination) + ledgerTestFixture.balance(third)).isEqualTo(100000L);
        assertThat(ledgerTestFixture.journalCount(actor)).isEqualTo(2L); // Funding plus one spend.
        ledgerTestFixture.assertReconciled(source, destination, third);
    }

    @Test
    void concurrentIdenticalRetries_returnOneCommittedJournalAndApplyBalancesOnce() throws Exception {
        PostLedgerRequest request = ledgerTestFixture.transfer("duplicate", source, destination, "100000");
        List<PostingOutcome> outcomes = concurrently(request, request);

        assertThat(outcomes).allSatisfy(result -> assertThat(result.error()).isNull());
        assertThat(outcomes.getFirst().response()).isEqualTo(outcomes.getLast().response());
        assertThat(ledgerTestFixture.entryCount(outcomes.getFirst().response().id())).isEqualTo(2L);
        assertThat(ledgerTestFixture.receiptCount(actor, "duplicate")).isEqualTo(1L);
        assertThat(ledgerTestFixture.balance(source)).isZero();
        assertThat(ledgerTestFixture.balance(destination)).isEqualTo(100000L);
        ledgerTestFixture.assertReconciled(source, destination);
    }

    @Test
    void conflictingConcurrentRetries_commitOneAndRejectTheOther() throws Exception {
        List<PostingOutcome> outcomes = concurrently(
                ledgerTestFixture.transfer("conflicting", source, destination, "1"),
                ledgerTestFixture.transfer("conflicting", source, destination, "2"));

        assertThat(outcomes.stream().filter(result -> result.response() != null).count()).isEqualTo(1);
        assertThat(outcomes.stream().map(PostingOutcome::error).filter(error -> error != null).toList())
                .containsExactly("IDEMPOTENCY_CONFLICT");
        assertThat(ledgerTestFixture.receiptCount(actor, "conflicting")).isEqualTo(1L);
        assertThat(ledgerTestFixture.balance(destination)).isBetween(1L, 2L);
        ledgerTestFixture.assertReconciled(source, destination);
    }

    @Test
    void oppositeDirectionRequests_completeWithoutAccountLockDeadlock() throws Exception {
        ledgerTestFixture.fund(destination, "VND", "100000");
        List<PostingOutcome> outcomes = concurrently(
                ledgerTestFixture.transfer("forward", source, destination, "100000"),
                ledgerTestFixture.transfer("backward", destination, source, "100000"));

        assertThat(outcomes).allSatisfy(result -> assertThat(result.error()).isNull());
        assertThat(ledgerTestFixture.balance(source)).isEqualTo(100000L);
        assertThat(ledgerTestFixture.balance(destination)).isEqualTo(100000L);
        ledgerTestFixture.assertReconciled(source, destination);
    }

    @Test
    void lockedAccount_timesOutWithoutPartialStateAndCanBeRetried() {
        PostLedgerRequest request = ledgerTestFixture.transfer("lock-timeout", source, destination, "100000");
        TransactionTemplate transactionTemplate = new TransactionTemplate(platformTransactionManager);
        try (var executorService = Executors.newSingleThreadExecutor()) {
            transactionTemplate.executeWithoutResult(status -> {
                assertThat(ledgerRepository.lockAccounts(List.of(source))).hasSize(1);
                Future<LedgerPostingResponse> future = executorService.submit(() -> {
                    ledgerTestFixture.authenticate(actor);
                    try {
                        return ledgerService.post(request);
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                });
                assertThatThrownBy(() -> future.get(10, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(DataAccessException.class);
            });
        }
        assertThat(ledgerTestFixture.receiptCount(actor, request.idempotencyKey())).isZero();
        assertThat(ledgerTestFixture.balance(source)).isEqualTo(100000L);
        assertThat(ledgerTestFixture.balance(destination)).isZero();
        ledgerService.post(request);
        assertThat(ledgerTestFixture.balance(source)).isZero();
        ledgerTestFixture.assertReconciled(source, destination);
    }

    @Test
    void lockedPostingKey_usesTimeoutSetWithinTheReceiptLookup() {
        String key = "advisory-timeout";
        long lockKey = UUID.randomUUID().getLeastSignificantBits();
        Duration timeout = Duration.ofMillis(200);
        TransactionTemplate transactionTemplate = new TransactionTemplate(platformTransactionManager);
        try (var executorService = Executors.newSingleThreadExecutor()) {
            transactionTemplate.executeWithoutResult(status -> {
                assertThat(ledgerRepository.lockPostingKeyAndFindReceipt(actor, key, lockKey, timeout)).isEmpty();

                var waiting = executorService.submit(() -> transactionTemplate.execute(waitingStatus ->
                        ledgerRepository.lockPostingKeyAndFindReceipt(actor, key, lockKey, timeout)));
                assertThatThrownBy(() -> waiting.get(10, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .rootCause().isInstanceOfSatisfying(SQLException.class,
                                exception -> assertThat(exception.getSQLState()).isEqualTo("55P03"));
            });
        }
    }

    @Test
    void sameKeyFromDifferentAuthorizedCallers_hasIndependentScope() {
        var first = ledgerService.post(ledgerTestFixture.transfer("caller-key", source, destination, "1"));
        ledgerTestFixture.authenticate("another-" + actor);
        var second = ledgerService.post(ledgerTestFixture.transfer("caller-key", source, destination, "1"));

        assertThat(second.id()).isNotEqualTo(first.id());
        assertThat(ledgerTestFixture.balance(destination)).isEqualTo(2L);
        ledgerTestFixture.assertReconciled(source, destination);
    }

    private List<PostingOutcome> concurrently(PostLedgerRequest first, PostLedgerRequest second) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var executorService = Executors.newFixedThreadPool(2)) {
            Future<PostingOutcome> firstFuture = executorService.submit(() -> attempt(first, ready, start));
            Future<PostingOutcome> secondFuture = executorService.submit(() -> attempt(second, ready, start));
            try {
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                start.countDown();
            }
            return List.of(firstFuture.get(20, TimeUnit.SECONDS), secondFuture.get(20, TimeUnit.SECONDS));
        }
    }

    private PostingOutcome attempt(PostLedgerRequest request, CountDownLatch ready, CountDownLatch start) throws InterruptedException {
        ledgerTestFixture.authenticate(actor);
        ready.countDown();
        try {
            if (!start.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Concurrent test did not start");
            }
            try {
                return new PostingOutcome(ledgerService.post(request), null);
            } catch (BusinessException exception) {
                return new PostingOutcome(null, exception.getErrorCode());
            }
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private record PostingOutcome(LedgerPostingResponse response, String error) {
    }
}
