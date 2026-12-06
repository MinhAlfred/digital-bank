package thitkho.corebankingservice;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import thitkho.corebankingservice.common.dto.ledger.LedgerEntryRequest;
import thitkho.corebankingservice.common.dto.ledger.PostLedgerRequest;
import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.common.exception.ErrorCode;
import thitkho.corebankingservice.config.JpaAuditingConfiguration;
import thitkho.corebankingservice.domain.ledger.EntrySide;
import thitkho.corebankingservice.repository.LedgerRepository;
import thitkho.corebankingservice.service.LedgerService;
import thitkho.corebankingservice.support.LedgerPostingTestConfiguration;
import thitkho.corebankingservice.support.LedgerTestFixture;
import thitkho.corebankingservice.support.PostgresTestConfiguration;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=validate", "spring.jpa.open-in-view=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({JpaAuditingConfiguration.class, PostgresTestConfiguration.class, LedgerPostingTestConfiguration.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LedgerPostingPersistenceTest {
    @Autowired private LedgerService ledgerService;
    @Autowired private LedgerTestFixture ledgerTestFixture;
    @Autowired private PlatformTransactionManager platformTransactionManager;
    @Autowired private DataSource dataSource;
    @Autowired private Clock clock;
    @MockitoSpyBean private LedgerRepository ledgerRepository;
    private JdbcTemplate jdbcTemplate;
    private String actor;
    private UUID source;
    private UUID destination;

    @BeforeEach
    void setUp() {
        jdbcTemplate = new JdbcTemplate(dataSource);
        actor = "posting-" + UUID.randomUUID();
        ledgerTestFixture.authenticate(actor);
        source = ledgerTestFixture.customer("VND");
        destination = ledgerTestFixture.customer("VND");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void transfer_postsBalancedJournalAndUpdatesBalancesVersionsAndAuditTime() {
        ledgerTestFixture.fund(source, "VND", "150000");
        ledgerTestFixture.fund(destination, "VND", "20000");
        long oldVersion = ledgerTestFixture.version(source);
        String key = UUID.randomUUID().toString();

        var response = ledgerService.post(ledgerTestFixture.transfer(key, source, destination, "100000"));

        assertThat(ledgerTestFixture.balance(source)).isEqualTo(50000L);
        assertThat(ledgerTestFixture.balance(destination)).isEqualTo(120000L);
        assertThat(ledgerTestFixture.version(source)).isEqualTo(oldVersion + 1);
        assertThat(response.createdAt()).isEqualTo(clock.instant());
        assertThat(response.currency()).isEqualTo("VND");
        assertThat(response.entries()).hasSize(2);
        assertThat(ledgerTestFixture.entryCount(response.id())).isEqualTo(2);
        assertThat(ledgerTestFixture.receiptCount(actor, key)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("select updated_at from accounts where id = ?",
                java.sql.Timestamp.class, source).toInstant()).isEqualTo(clock.instant());
        ledgerTestFixture.assertReconciled(source, destination);
        assertThatThrownBy(() -> response.entries().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void cashAndEquity_followTheirDifferentNormalSides() {
        UUID cash = ledgerTestFixture.system("VND", "ASSET");
        UUID equity = ledgerTestFixture.system("VND", "EQUITY");
        ledgerService.post(ledgerTestFixture.request("cash-equity", "VND", cash, EntrySide.DEBIT,
                equity, EntrySide.CREDIT, "100000"));

        assertThat(ledgerTestFixture.balance(cash)).isEqualTo(100000L);
        assertThat(ledgerTestFixture.balance(equity)).isEqualTo(100000L);
        ledgerTestFixture.assertReconciled(cash, equity);
    }

    @Test
    void usdPosting_preservesCentsAndRejectsFractionalCents() {
        UUID usdCustomer = ledgerTestFixture.customer("USD");
        UUID usdCash = ledgerTestFixture.system("USD", "ASSET");
        var response = ledgerService.post(ledgerTestFixture.request("usd-exact", "USD", usdCash, EntrySide.DEBIT,
                usdCustomer, EntrySide.CREDIT, "12.3400"));

        assertThat(ledgerTestFixture.balance(usdCustomer)).isEqualTo(1234L);
        assertThat(response.entries()).allSatisfy(entry -> assertThat(entry.amount()).isEqualByComparingTo("12.34"));
        assertBusinessFailure(ledgerTestFixture.request("usd-fraction", "USD", usdCash, EntrySide.DEBIT,
                usdCustomer, EntrySide.CREDIT, "0.001"), ErrorCode.INVALID_LEDGER_POSTING);
        assertThat(ledgerTestFixture.balance(usdCustomer)).isEqualTo(1234L);
        ledgerTestFixture.assertReconciled(usdCash, usdCustomer);
    }

    @Test
    void insufficientFunds_leavesNoPostingAndTheKeyCanBeRetriedAfterFunding() {
        var request = ledgerTestFixture.transfer("retry-after-funds", source, destination, "100000");
        assertBusinessFailure(request, ErrorCode.INSUFFICIENT_FUNDS);
        assertThat(ledgerTestFixture.journalCount(actor)).isZero();
        assertThat(ledgerTestFixture.receiptCount(actor, request.idempotencyKey())).isZero();

        ledgerTestFixture.fund(source, "VND", "100000");
        ledgerService.post(request);
        assertThat(ledgerTestFixture.balance(source)).isZero();
        assertThat(ledgerTestFixture.balance(destination)).isEqualTo(100000L);
        ledgerTestFixture.assertReconciled(source, destination);
    }

    @ParameterizedTest
    @ValueSource(strings = {"FROZEN", "CLOSED"})
    void inactiveDebitOrCreditAccount_isRejectedWithoutChanges(String status) {
        ledgerTestFixture.fund(source, "VND", "100000");
        ledgerTestFixture.status(destination, status);
        assertBusinessFailure(ledgerTestFixture.transfer("inactive-credit", source, destination, "100000"),
                ErrorCode.LEDGER_ACCOUNT_NOT_ACTIVE);
        ledgerTestFixture.status(destination, "ACTIVE");
        ledgerTestFixture.status(source, status);
        assertBusinessFailure(ledgerTestFixture.transfer("inactive-debit", source, destination, "100000"),
                ErrorCode.LEDGER_ACCOUNT_NOT_ACTIVE);
        assertThat(ledgerTestFixture.balance(source)).isEqualTo(100000L);
        assertThat(ledgerTestFixture.balance(destination)).isZero();
    }

    @Test
    void missingAccountUnsupportedCurrencyAndCurrencyMismatch_areRejected() {
        assertBusinessFailure(ledgerTestFixture.transfer("missing", UUID.randomUUID(), destination, "1"), ErrorCode.ACCOUNT_NOT_FOUND);
        assertBusinessFailure(ledgerTestFixture.request("unknown-currency", "EUR", source, EntrySide.DEBIT,
                destination, EntrySide.CREDIT, "1"), ErrorCode.UNSUPPORTED_CURRENCY);
        UUID usd = ledgerTestFixture.customer("USD");
        assertBusinessFailure(ledgerTestFixture.transfer("currency-mismatch", source, usd, "1"), ErrorCode.LEDGER_CURRENCY_MISMATCH);
        assertThat(ledgerTestFixture.journalCount(actor)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "0.01", "1.00001", "10000000000000000000"})
    void invalidAmounts_areRejectedBeforeAnyPersistence(String amount) {
        assertBusinessFailure(ledgerTestFixture.transfer("invalid-amount", source, destination, amount), ErrorCode.INVALID_LEDGER_POSTING);
        assertThat(ledgerTestFixture.journalCount(actor)).isZero();
    }

    @Test
    void journalShapeAndBalance_areValidatedAtServiceBoundary() {
        assertBusinessFailure(null, ErrorCode.INVALID_LEDGER_POSTING);
        assertBusinessFailure(new PostLedgerRequest("empty", "VND", "Test", List.of()), ErrorCode.INVALID_LEDGER_POSTING);
        assertBusinessFailure(new PostLedgerRequest("null-entry", "VND", "Test", Collections.singletonList(null)), ErrorCode.INVALID_LEDGER_POSTING);
        var withNull = new ArrayList<LedgerEntryRequest>();
        withNull.add(new LedgerEntryRequest(source, EntrySide.DEBIT, BigDecimal.ONE));
        withNull.add(null);
        assertBusinessFailure(new PostLedgerRequest("null-element", "VND", "Test", withNull), ErrorCode.INVALID_LEDGER_POSTING);
        assertBusinessFailure(ledgerTestFixture.transfer("same-account", source, source, "1"), ErrorCode.INVALID_LEDGER_POSTING);
        assertBusinessFailure(new PostLedgerRequest("unbalanced", "VND", "Test", List.of(
                new LedgerEntryRequest(source, EntrySide.DEBIT, BigDecimal.TEN),
                new LedgerEntryRequest(destination, EntrySide.CREDIT, BigDecimal.ONE))), ErrorCode.UNBALANCED_LEDGER_POSTING);
        assertThat(ledgerTestFixture.journalCount(actor)).isZero();
    }

    @Test
    void multiLegJournal_aggregatesEachAccountDeltaAndUpdatesItOnce() {
        ledgerTestFixture.fund(source, "VND", "100000");
        UUID third = ledgerTestFixture.customer("VND");
        long version = ledgerTestFixture.version(source);
        var request = new PostLedgerRequest("multi-leg", "VND", "Split payment", List.of(
                new LedgerEntryRequest(source, EntrySide.DEBIT, new BigDecimal("30000")),
                new LedgerEntryRequest(source, EntrySide.DEBIT, new BigDecimal("70000")),
                new LedgerEntryRequest(destination, EntrySide.CREDIT, new BigDecimal("40000")),
                new LedgerEntryRequest(third, EntrySide.CREDIT, new BigDecimal("60000"))));

        var response = ledgerService.post(request);

        assertThat(response.entries()).hasSize(4);
        assertThat(ledgerTestFixture.balance(source)).isZero();
        assertThat(ledgerTestFixture.balance(destination)).isEqualTo(40000L);
        assertThat(ledgerTestFixture.balance(third)).isEqualTo(60000L);
        assertThat(ledgerTestFixture.version(source)).isEqualTo(version + 1);
        ledgerTestFixture.assertReconciled(source, destination, third);
    }

    @Test
    void positiveAndNegativeBalanceOverflow_areRejectedAtomically() {
        ledgerTestFixture.fund(destination, "VND", Long.toString(Long.MAX_VALUE));
        UUID cash = ledgerTestFixture.system("VND", "ASSET");
        assertBusinessFailure(ledgerTestFixture.request("positive-overflow", "VND", cash, EntrySide.DEBIT,
                destination, EntrySide.CREDIT, "1"), ErrorCode.LEDGER_BALANCE_OVERFLOW);
        UUID debitNormal = ledgerTestFixture.system("VND", "ASSET");
        UUID secondDebitNormal = ledgerTestFixture.system("VND", "ASSET");
        ledgerService.post(ledgerTestFixture.request("negative-limit", "VND", secondDebitNormal, EntrySide.DEBIT,
                debitNormal, EntrySide.CREDIT, Long.toString(Long.MAX_VALUE)));
        ledgerService.post(ledgerTestFixture.request("negative-min", "VND", cash, EntrySide.DEBIT,
                debitNormal, EntrySide.CREDIT, "1"));
        assertThat(ledgerTestFixture.balance(debitNormal)).isEqualTo(Long.MIN_VALUE);
        assertBusinessFailure(ledgerTestFixture.request("negative-overflow", "VND", cash, EntrySide.DEBIT,
                debitNormal, EntrySide.CREDIT, "1"), ErrorCode.LEDGER_BALANCE_OVERFLOW);
        assertThat(ledgerTestFixture.balance(destination)).isEqualTo(Long.MAX_VALUE);
        ledgerTestFixture.assertReconciled(debitNormal, destination, cash, secondDebitNormal);
    }

    @Test
    void replay_normalizesOrderAndTrailingZerosAndDoesNotReapplyBalances() {
        ledgerTestFixture.fund(source, "VND", "100000");
        var request = ledgerTestFixture.transfer("replay", source, destination, "100000");
        var first = ledgerService.post(request);
        long version = ledgerTestFixture.version(source);
        var reversed = new ArrayList<>(ledgerTestFixture.transfer("replay", source, destination, "100000.0000").entries());
        Collections.reverse(reversed);
        ledgerTestFixture.status(source, "FROZEN");

        var replay = ledgerService.post(new PostLedgerRequest("replay", "VND", request.reason(), reversed));

        assertThat(replay).isEqualTo(first);
        assertThat(ledgerTestFixture.version(source)).isEqualTo(version);
        assertThat(ledgerTestFixture.balance(source)).isZero();
        assertThat(ledgerTestFixture.balance(destination)).isEqualTo(100000L);
        assertBusinessFailure(ledgerTestFixture.transfer("replay", source, destination, "1"), ErrorCode.IDEMPOTENCY_CONFLICT);
    }

    @Test
    void failureAfterFirstEntry_rollsBackJournalBalancesVersionsAndReceipt() {
        ledgerTestFixture.fund(source, "VND", "100000");
        long version = ledgerTestFixture.version(source);
        long journals = ledgerTestFixture.journalCount(actor);
        doAnswer(invocation -> {
            if (invocation.<Integer>getArgument(1) == 2) {
                assertThat(ledgerTestFixture.entryCount(invocation.getArgument(0))).isEqualTo(1);
                throw new IllegalStateException("Injected second-entry failure");
            }
            return invocation.callRealMethod();
        }).when(ledgerRepository).insertEntry(any(), anyInt(), anyString(), any(), any());

        try {
            assertThatThrownBy(() -> ledgerService.post(ledgerTestFixture.transfer("first-entry-failure", source, destination, "100000")))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("second-entry failure");
        } finally {
            reset(ledgerRepository);
        }
        assertThat(ledgerTestFixture.journalCount(actor)).isEqualTo(journals);
        assertThat(ledgerTestFixture.balance(source)).isEqualTo(100000L);
        assertThat(ledgerTestFixture.balance(destination)).isZero();
        assertThat(ledgerTestFixture.version(source)).isEqualTo(version);
        assertThat(ledgerTestFixture.receiptCount(actor, "first-entry-failure")).isZero();
        ledgerTestFixture.assertReconciled(source, destination);
    }

    @Test
    void databaseFailureAtFinalReceipt_rollsBackEveryPriorWrite() {
        ledgerTestFixture.fund(source, "VND", "100000");
        long journals = ledgerTestFixture.journalCount(actor);
        jdbcTemplate.execute("alter table idempotency_records add constraint reject_test_receipt check (idempotency_key <> 'rejected-receipt')");
        try {
            assertThatThrownBy(() -> ledgerService.post(ledgerTestFixture.transfer("rejected-receipt", source, destination, "100000")))
                    .isInstanceOf(DataAccessException.class).hasStackTraceContaining("reject_test_receipt");
        } finally {
            jdbcTemplate.execute("alter table idempotency_records drop constraint reject_test_receipt");
        }
        assertThat(ledgerTestFixture.journalCount(actor)).isEqualTo(journals);
        assertThat(ledgerTestFixture.balance(source)).isEqualTo(100000L);
        assertThat(ledgerTestFixture.balance(destination)).isZero();
        ledgerTestFixture.assertReconciled(source, destination);
    }

    @Test
    void callerWithoutPostingPermission_isDeniedIncludingOnReplay() {
        ledgerTestFixture.fund(source, "VND", "100000");
        var request = ledgerTestFixture.transfer("permission-replay", source, destination, "100000");
        ledgerService.post(request);
        ledgerTestFixture.authenticate(actor, "SCOPE_accounts.read");
        assertBusinessFailure(request, ErrorCode.ACCESS_DENIED);
        SecurityContextHolder.clearContext();
        assertBusinessFailure(request, ErrorCode.UNAUTHENTICATED);
    }

    @Test
    void ambientTransaction_isRejectedBeforePosting() {
        TransactionTemplate transactionTemplate = new TransactionTemplate(platformTransactionManager);
        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status ->
                ledgerService.post(ledgerTestFixture.transfer("ambient", source, destination, "1"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("outside an existing transaction");
        assertThat(ledgerTestFixture.journalCount(actor)).isZero();
    }

    private void assertBusinessFailure(PostLedgerRequest request, ErrorCode expected) {
        assertThatThrownBy(() -> ledgerService.post(request)).isInstanceOfSatisfying(BusinessException.class,
                exception -> assertThat(exception.getErrorCode()).isEqualTo(expected.name()));
    }
}
