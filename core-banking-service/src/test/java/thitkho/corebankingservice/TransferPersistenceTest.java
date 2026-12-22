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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import thitkho.corebankingservice.common.dto.external.customer.CustomerInfo;
import thitkho.corebankingservice.common.dto.transfer.CreateTransferRequest;
import thitkho.corebankingservice.common.dto.transfer.TransferResponse;
import thitkho.corebankingservice.common.exception.BusinessException;
import thitkho.corebankingservice.common.exception.ErrorCode;
import thitkho.corebankingservice.config.JpaAuditingConfiguration;
import thitkho.corebankingservice.domain.transfer.TransferStatus;
import thitkho.corebankingservice.integration.customer.CustomerGateway;
import thitkho.corebankingservice.mapper.TransferMapperImpl;
import thitkho.corebankingservice.service.TransferService;
import thitkho.corebankingservice.service.impl.TransferServiceImpl;
import thitkho.corebankingservice.support.LedgerPostingTestConfiguration;
import thitkho.corebankingservice.support.LedgerTestFixture;
import thitkho.corebankingservice.support.PostgresTestConfiguration;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=validate", "spring.jpa.open-in-view=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({JpaAuditingConfiguration.class, PostgresTestConfiguration.class, LedgerPostingTestConfiguration.class,
        TransferMapperImpl.class, TransferServiceImpl.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class TransferPersistenceTest {
    @Autowired private TransferService transferService;
    @Autowired private LedgerTestFixture ledgerTestFixture;
    @Autowired private PlatformTransactionManager platformTransactionManager;
    @Autowired private DataSource dataSource;
    @Autowired private Clock clock;
    @MockitoBean private CustomerGateway customerGateway;

    private JdbcTemplate jdbcTemplate;
    private UUID senderCustomerId;
    private UUID receiverCustomerId;
    private String senderToken;
    private String senderActor;
    private UUID source;
    private UUID destination;

    @BeforeEach
    void setUp() {
        jdbcTemplate = new JdbcTemplate(dataSource);
        senderCustomerId = UUID.randomUUID();
        receiverCustomerId = UUID.randomUUID();
        senderToken = "token-" + senderCustomerId;
        senderActor = "customer:" + senderCustomerId;
        ledgerTestFixture.authenticate("setup-" + UUID.randomUUID());
        source = ledgerTestFixture.customer(senderCustomerId, "VND");
        destination = ledgerTestFixture.customer(receiverCustomerId, "VND");
        given(customerGateway.findCurrentCustomer(senderToken)).willAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return Optional.of(new CustomerInfo(senderCustomerId, "ACTIVE"));
        });
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void vndTransfer_postsBalancedJournalAndUpdatesCachedBalancesVersionsAndAuditTime() {
        ledgerTestFixture.fund(source, "VND", "150000");
        ledgerTestFixture.fund(destination, "VND", "20000");
        long oldSourceVersion = ledgerTestFixture.version(source);
        long oldDestVersion = ledgerTestFixture.version(destination);
        String key = "vnd-" + UUID.randomUUID();

        TransferResponse response = transferService.transfer(key,
                new CreateTransferRequest(source, destination, new BigDecimal("100000"), "VND", "Invoice #42"),
                senderToken);

        assertThat(response).isEqualTo(new TransferResponse(response.id(), source, destination,
                "100000", "VND", "Invoice #42", TransferStatus.COMPLETED, clock.instant()));
        assertThat(ledgerTestFixture.balance(source)).isEqualTo(50000L);
        assertThat(ledgerTestFixture.balance(destination)).isEqualTo(120000L);
        assertThat(ledgerTestFixture.version(source)).isEqualTo(oldSourceVersion + 1);
        assertThat(ledgerTestFixture.version(destination)).isEqualTo(oldDestVersion + 1);
        assertThat(ledgerTestFixture.journalCount(senderActor)).isEqualTo(1L);
        assertThat(ledgerTestFixture.entryCount(response.id())).isEqualTo(2L);
        assertThat(ledgerTestFixture.receiptCount(senderActor, key)).isEqualTo(1L);
        assertThat(jdbcTemplate.queryForObject("select updated_at from accounts where id = ?",
                java.sql.Timestamp.class, source).toInstant()).isEqualTo(clock.instant());
        ledgerTestFixture.assertReconciled(source, destination);
    }

    @Test
    void usdTransfer_preservesCentsAndRejectsFractionalMinorUnits() {
        UUID usdSource = ledgerTestFixture.customer(senderCustomerId, "USD");
        UUID usdDestination = ledgerTestFixture.customer(receiverCustomerId, "USD");
        ledgerTestFixture.fund(usdSource, "USD", "50.00");

        TransferResponse response = transferService.transfer("usd-" + UUID.randomUUID(),
                new CreateTransferRequest(usdSource, usdDestination, new BigDecimal("12.3000"), "USD", "USD transfer"),
                senderToken);

        assertThat(response.amount()).isEqualTo("12.30");
        assertThat(ledgerTestFixture.balance(usdSource)).isEqualTo(3770L);
        assertThat(ledgerTestFixture.balance(usdDestination)).isEqualTo(1230L);
        assertBusinessFailure("usd-frac",
                new CreateTransferRequest(usdSource, usdDestination, new BigDecimal("0.001"), "USD", "Bad"),
                ErrorCode.INVALID_TRANSFER_AMOUNT);
        assertBusinessFailure("vnd-frac",
                new CreateTransferRequest(source, destination, new BigDecimal("0.01"), "VND", "Bad"),
                ErrorCode.INVALID_TRANSFER_AMOUNT);
        ledgerTestFixture.assertReconciled(usdSource, usdDestination);
    }

    @Test
    void ownDifferentAccounts_succeedsWhileSameAccountFails() {
        UUID secondOwnAccount = ledgerTestFixture.customer(senderCustomerId, "VND");
        ledgerTestFixture.fund(source, "VND", "50000");

        TransferResponse response = transferService.transfer("own-transfer",
                new CreateTransferRequest(source, secondOwnAccount, new BigDecimal("20000"), "VND", "Savings"),
                senderToken);

        assertThat(response.fromAccountId()).isEqualTo(source);
        assertThat(response.toAccountId()).isEqualTo(secondOwnAccount);
        assertThat(ledgerTestFixture.balance(source)).isEqualTo(30000L);
        assertThat(ledgerTestFixture.balance(secondOwnAccount)).isEqualTo(20000L);

        assertBusinessFailure("same-account",
                new CreateTransferRequest(source, source, new BigDecimal("1000"), "VND", "Self"),
                ErrorCode.SAME_ACCOUNT_TRANSFER);
        ledgerTestFixture.assertReconciled(source, secondOwnAccount);
    }

    @Test
    void insufficientFunds_rejectsWithoutWritingJournalOrChangingBalances() {
        ledgerTestFixture.fund(source, "VND", "50000");
        long oldVersion = ledgerTestFixture.version(source);

        assertBusinessFailure("overdraft",
                new CreateTransferRequest(source, destination, new BigDecimal("50001"), "VND", "Too much"),
                ErrorCode.INSUFFICIENT_FUNDS);

        assertThat(ledgerTestFixture.balance(source)).isEqualTo(50000L);
        assertThat(ledgerTestFixture.balance(destination)).isZero();
        assertThat(ledgerTestFixture.version(source)).isEqualTo(oldVersion);
        assertThat(ledgerTestFixture.journalCount(senderActor)).isZero();
        assertThat(ledgerTestFixture.receiptCount(senderActor, "overdraft")).isZero();
        ledgerTestFixture.assertReconciled(source, destination);
    }

    @ParameterizedTest
    @ValueSource(strings = {"FROZEN", "CLOSED"})
    void inactiveSourceOrDestination_rejectsEvenWhenInsufficientFunds(String inactiveStatus) {
        ledgerTestFixture.status(destination, inactiveStatus);
        assertBusinessFailure("inactive-dest-" + inactiveStatus,
                new CreateTransferRequest(source, destination, new BigDecimal("1000"), "VND", "Test"),
                ErrorCode.LEDGER_ACCOUNT_NOT_ACTIVE);

        ledgerTestFixture.status(destination, "ACTIVE");
        ledgerTestFixture.status(source, inactiveStatus);
        assertBusinessFailure("inactive-src-" + inactiveStatus,
                new CreateTransferRequest(source, destination, new BigDecimal("1000"), "VND", "Test"),
                ErrorCode.LEDGER_ACCOUNT_NOT_ACTIVE);

        assertThat(ledgerTestFixture.journalCount(senderActor)).isZero();
    }

    @Test
    void currencyMismatchAndUnsupportedCurrency_rejectCleanly() {
        UUID usdDestination = ledgerTestFixture.customer(receiverCustomerId, "USD");
        ledgerTestFixture.fund(source, "VND", "10000");

        assertBusinessFailure("currency-mismatch-dest",
                new CreateTransferRequest(source, usdDestination, new BigDecimal("1000"), "VND", "Mismatch"),
                ErrorCode.LEDGER_CURRENCY_MISMATCH);
        assertBusinessFailure("currency-mismatch-req",
                new CreateTransferRequest(source, destination, new BigDecimal("10"), "USD", "Mismatch"),
                ErrorCode.LEDGER_CURRENCY_MISMATCH);
        assertBusinessFailure("currency-unsupported",
                new CreateTransferRequest(source, destination, new BigDecimal("10"), "EUR", "Unsupported"),
                ErrorCode.UNSUPPORTED_CURRENCY);

        assertThat(ledgerTestFixture.journalCount(senderActor)).isZero();
    }

    @Test
    void ownershipAndSystemAccountGuards_returnNotFoundWithoutLeakingAccountState() {
        UUID otherCustomerSource = ledgerTestFixture.customer(receiverCustomerId, "USD");
        ledgerTestFixture.status(otherCustomerSource, "FROZEN");
        UUID systemAccount = ledgerTestFixture.system("VND", "ASSET");
        ledgerTestFixture.fund(source, "VND", "100000");

        assertBusinessFailure("not-owner",
                new CreateTransferRequest(otherCustomerSource, destination, new BigDecimal("1000"), "VND", "IDOR"),
                ErrorCode.ACCOUNT_NOT_FOUND);
        assertBusinessFailure("to-system",
                new CreateTransferRequest(source, systemAccount, new BigDecimal("1000"), "VND", "To system"),
                ErrorCode.ACCOUNT_NOT_FOUND);
        assertBusinessFailure("from-system",
                new CreateTransferRequest(systemAccount, destination, new BigDecimal("1000"), "VND", "From system"),
                ErrorCode.ACCOUNT_NOT_FOUND);
        assertBusinessFailure("missing-dest",
                new CreateTransferRequest(source, UUID.randomUUID(), new BigDecimal("1000"), "VND", "Missing"),
                ErrorCode.ACCOUNT_NOT_FOUND);
        assertBusinessFailure("missing-src",
                new CreateTransferRequest(UUID.randomUUID(), destination, new BigDecimal("1000"), "VND", "Missing"),
                ErrorCode.ACCOUNT_NOT_FOUND);

        assertThat(ledgerTestFixture.balance(source)).isEqualTo(100000L);
        assertThat(ledgerTestFixture.journalCount(senderActor)).isZero();
    }

    @Test
    void sequentialRetry_returnsOriginalResultOnceAndConflictsOnDifferentPayload() {
        ledgerTestFixture.fund(source, "VND", "100000");
        String key = "retry-" + UUID.randomUUID();
        CreateTransferRequest original = new CreateTransferRequest(source, destination,
                new BigDecimal("100000"), "VND", "Monthly rent");

        TransferResponse first = transferService.transfer(key, original, senderToken);
        long versionAfterFirst = ledgerTestFixture.version(source);
        ledgerTestFixture.status(source, "FROZEN");

        TransferResponse replay = transferService.transfer(key,
                new CreateTransferRequest(source, destination, new BigDecimal("100000.00"), "VND", "Monthly rent"),
                senderToken);

        assertThat(replay).isEqualTo(first);
        assertThat(ledgerTestFixture.version(source)).isEqualTo(versionAfterFirst);
        assertThat(ledgerTestFixture.balance(source)).isZero();
        assertThat(ledgerTestFixture.balance(destination)).isEqualTo(100000L);
        assertThat(ledgerTestFixture.journalCount(senderActor)).isEqualTo(1L);

        assertBusinessFailure(key,
                new CreateTransferRequest(source, destination, new BigDecimal("99999"), "VND", "Monthly rent"),
                ErrorCode.IDEMPOTENCY_CONFLICT);
        assertBusinessFailure(key,
                new CreateTransferRequest(source, UUID.randomUUID(), new BigDecimal("100000"), "VND", "Monthly rent"),
                ErrorCode.IDEMPOTENCY_CONFLICT);
        assertBusinessFailure(key,
                new CreateTransferRequest(destination, source, new BigDecimal("100000"), "VND", "Monthly rent"),
                ErrorCode.IDEMPOTENCY_CONFLICT);
        assertBusinessFailure(key,
                new CreateTransferRequest(source, destination, new BigDecimal("100000"), "USD", "Monthly rent"),
                ErrorCode.IDEMPOTENCY_CONFLICT);
        assertBusinessFailure(key,
                new CreateTransferRequest(source, destination, new BigDecimal("100000"), "VND", "Different reason"),
                ErrorCode.IDEMPOTENCY_CONFLICT);
        ledgerTestFixture.assertReconciled(source, destination);
    }

    @Test
    void sameIdempotencyKeyAcrossDifferentCustomers_isScopedPerCustomer() {
        ledgerTestFixture.fund(source, "VND", "50000");
        ledgerTestFixture.fund(destination, "VND", "50000");
        String receiverToken = "token-" + receiverCustomerId;
        given(customerGateway.findCurrentCustomer(receiverToken))
                .willReturn(Optional.of(new CustomerInfo(receiverCustomerId, "ACTIVE")));
        String sharedKey = "shared-key-" + UUID.randomUUID();

        TransferResponse first = transferService.transfer(sharedKey,
                new CreateTransferRequest(source, destination, new BigDecimal("10000"), "VND", "A to B"),
                senderToken);
        TransferResponse second = transferService.transfer(sharedKey,
                new CreateTransferRequest(destination, source, new BigDecimal("5000"), "VND", "B to A"),
                receiverToken);

        assertThat(second.id()).isNotEqualTo(first.id());
        assertThat(ledgerTestFixture.balance(source)).isEqualTo(45000L);
        assertThat(ledgerTestFixture.balance(destination)).isEqualTo(55000L);
        ledgerTestFixture.assertReconciled(source, destination);
    }

    @Test
    void databaseFailureOnSecondEntry_rollsBackJournalEntriesBalancesVersionsAndReceipt() {
        ledgerTestFixture.fund(source, "VND", "100000");
        long sourceVersion = ledgerTestFixture.version(source);
        long destVersion = ledgerTestFixture.version(destination);
        String key = "db-fail-entry-" + UUID.randomUUID();
        UUID secondAccount = Collections.max(List.of(source, destination), Comparator.comparing(UUID::toString));

        jdbcTemplate.execute("""
                alter table ledger_entries add constraint reject_test_transfer_second_entry
                check (line_number <> 2 or account_id <> '%s'::uuid) not valid
                """.formatted(secondAccount));
        try {
            assertThatThrownBy(() -> transferService.transfer(key,
                    new CreateTransferRequest(source, destination, new BigDecimal("100000"), "VND", "Mid failure"),
                    senderToken))
                    .isInstanceOf(DataAccessException.class)
                    .hasStackTraceContaining("reject_test_transfer_second_entry");
        } finally {
            jdbcTemplate.execute("alter table ledger_entries drop constraint reject_test_transfer_second_entry");
        }

        assertThat(ledgerTestFixture.journalCount(senderActor)).isZero();
        assertThat(ledgerTestFixture.receiptCount(senderActor, key)).isZero();
        assertThat(ledgerTestFixture.balance(source)).isEqualTo(100000L);
        assertThat(ledgerTestFixture.balance(destination)).isZero();
        assertThat(ledgerTestFixture.version(source)).isEqualTo(sourceVersion);
        assertThat(ledgerTestFixture.version(destination)).isEqualTo(destVersion);
        ledgerTestFixture.assertReconciled(source, destination);

        // Retry with the same idempotency key succeeds once the database fault is resolved.
        TransferResponse retried = transferService.transfer(key,
                new CreateTransferRequest(source, destination, new BigDecimal("100000"), "VND", "Mid failure"),
                senderToken);
        assertThat(ledgerTestFixture.entryCount(retried.id())).isEqualTo(2L);
        assertThat(ledgerTestFixture.balance(source)).isZero();
        assertThat(ledgerTestFixture.balance(destination)).isEqualTo(100000L);
        ledgerTestFixture.assertReconciled(source, destination);
    }

    @Test
    void databaseFailureAtReceipt_rollsBackEveryPriorWrite() {
        ledgerTestFixture.fund(source, "VND", "100000");
        String key = "rejected-transfer-receipt";
        jdbcTemplate.execute("alter table idempotency_records add constraint reject_test_transfer_receipt check (idempotency_key <> 'rejected-transfer-receipt')");
        try {
            assertThatThrownBy(() -> transferService.transfer(key,
                    new CreateTransferRequest(source, destination, new BigDecimal("100000"), "VND", "Receipt fail"),
                    senderToken))
                    .isInstanceOf(DataAccessException.class)
                    .hasStackTraceContaining("reject_test_transfer_receipt");
        } finally {
            jdbcTemplate.execute("alter table idempotency_records drop constraint reject_test_transfer_receipt");
        }

        assertThat(ledgerTestFixture.journalCount(senderActor)).isZero();
        assertThat(ledgerTestFixture.receiptCount(senderActor, key)).isZero();
        assertThat(ledgerTestFixture.balance(source)).isEqualTo(100000L);
        assertThat(ledgerTestFixture.balance(destination)).isZero();
        ledgerTestFixture.assertReconciled(source, destination);
    }

    @Test
    void ambientTransaction_isRejectedBeforeRemoteLookupOrPosting() {
        TransactionTemplate transactionTemplate = new TransactionTemplate(platformTransactionManager);
        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> transferService.transfer(
                "ambient-key",
                new CreateTransferRequest(source, destination, new BigDecimal("1"), "VND", "Ambient"),
                senderToken)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("outside an existing transaction");
        assertThat(ledgerTestFixture.journalCount(senderActor)).isZero();
    }

    private void assertBusinessFailure(String key, CreateTransferRequest request, ErrorCode expected) {
        assertThatThrownBy(() -> transferService.transfer(key, request, senderToken))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode()).isEqualTo(expected.name()));
    }
}
