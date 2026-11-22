package thitkho.corebankingservice;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import thitkho.corebankingservice.config.JpaAuditingConfiguration;
import thitkho.corebankingservice.support.PostgresTestConfiguration;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=validate", "spring.jpa.open-in-view=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({JpaAuditingConfiguration.class, PostgresTestConfiguration.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LedgerMigrationTest {
    @Autowired private DataSource dataSource;
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        jdbcTemplate = new JdbcTemplate(dataSource);
    }

    @Test
    void freshDatabase_keepsSeededAccountAndCreatesNoZeroValueJournal() throws SQLException {
        try (UpgradeDatabase upgradeDatabase = new UpgradeDatabase()) {
            upgradeDatabase.migrateToLatest();

            assertThat(upgradeDatabase.jdbcTemplate.queryForObject("select count(*) from transactions", Long.class)).isZero();
            assertThat(upgradeDatabase.jdbcTemplate.queryForObject("select count(*) from accounts", Long.class)).isEqualTo(1L);
            assertThat(upgradeDatabase.jdbcTemplate.queryForObject(
                    "select accounting_class from accounts where account_number = 'SYS-CASH-VND'", String.class))
                    .isEqualTo("ASSET");
        }
    }

    @Test
    void existingBalances_initializeExactOpeningJournalsWithoutDoubleApplyingSnapshot() throws SQLException {
        try (UpgradeDatabase upgradeDatabase = new UpgradeDatabase()) {
            UUID frozen = upgradeDatabase.customer("VND", 150000L, "FROZEN");
            UUID closed = upgradeDatabase.customer("VND", 20000L, "CLOSED");
            UUID usd = upgradeDatabase.customer("USD", 1234L, "ACTIVE");
            upgradeDatabase.jdbcTemplate.update("update accounts set balance = 50000 where account_number = 'SYS-CASH-VND'");

            upgradeDatabase.migrateToLatest();

            assertThat(upgradeDatabase.balance(frozen)).isEqualTo(150000L);
            assertThat(upgradeDatabase.balance(closed)).isEqualTo(20000L);
            assertThat(upgradeDatabase.balance(usd)).isEqualTo(1234L);
            assertThat(upgradeDatabase.jdbcTemplate.queryForObject(
                    "select balance from accounts where account_number = 'SYS-OPEN-VND'", Long.class)).isEqualTo(-120000L);
            assertThat(upgradeDatabase.jdbcTemplate.queryForObject(
                    "select balance from accounts where account_number = 'SYS-OPEN-USD'", Long.class)).isEqualTo(-1234L);
            assertThat(upgradeDatabase.jdbcTemplate.queryForObject("select amount from ledger_entries where account_id = ?",
                    BigDecimal.class, usd)).isEqualByComparingTo("12.34");
            assertThat(upgradeDatabase.jdbcTemplate.queryForObject("select count(*) from transactions", Long.class)).isEqualTo(2L);
            upgradeDatabase.assertReconciled();

            long entryCount = upgradeDatabase.jdbcTemplate.queryForObject("select count(*) from ledger_entries", Long.class);
            upgradeDatabase.migrateToLatest();
            assertThat(upgradeDatabase.jdbcTemplate.queryForObject("select count(*) from ledger_entries", Long.class)).isEqualTo(entryCount);
            upgradeDatabase.assertReconciled();
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {Long.MIN_VALUE, Long.MAX_VALUE})
    void signedSystemBoundaryBalance_isConvertedExactly(long balance) throws SQLException {
        try (UpgradeDatabase upgradeDatabase = new UpgradeDatabase()) {
            upgradeDatabase.jdbcTemplate.update("update accounts set balance = ? where account_number = 'SYS-CASH-VND'", balance);

            upgradeDatabase.migrateToLatest();

            assertThat(upgradeDatabase.jdbcTemplate.queryForObject(
                    "select balance from accounts where account_number = 'SYS-CASH-VND'", Long.class)).isEqualTo(balance);
            assertThat(upgradeDatabase.jdbcTemplate.queryForObject(
                    "select balance from accounts where account_number = 'SYS-OPEN-VND'", Long.class)).isEqualTo(balance);
            upgradeDatabase.assertReconciled();
        }
    }

    @Test
    void alreadyBalancedSnapshot_needsNoEquityOffset() throws SQLException {
        try (UpgradeDatabase upgradeDatabase = new UpgradeDatabase()) {
            upgradeDatabase.customer("VND", 150000L, "ACTIVE");
            upgradeDatabase.jdbcTemplate.update("update accounts set balance = 150000 where account_number = 'SYS-CASH-VND'");

            upgradeDatabase.migrateToLatest();

            assertThat(upgradeDatabase.jdbcTemplate.queryForObject(
                    "select count(*) from accounts where accounting_class = 'EQUITY'", Long.class)).isZero();
            assertThat(upgradeDatabase.jdbcTemplate.queryForObject("select count(*) from ledger_entries", Long.class)).isEqualTo(2L);
            upgradeDatabase.assertReconciled();
        }
    }

    @Test
    void unclassifiedLegacySystemAccount_blocksCutoverUntilExplicitlyClassified() throws SQLException {
        try (UpgradeDatabase upgradeDatabase = new UpgradeDatabase()) {
            upgradeDatabase.jdbcTemplate.update("""
                    insert into accounts(account_number, account_type, currency, balance)
                    values ('LEGACY-SYSTEM', 'SYSTEM', 'VND', -100)
                    """);

            assertThatThrownBy(upgradeDatabase::migrateToLatest)
                    .hasStackTraceContaining("requires explicit classification");

            assertThat(upgradeDatabase.jdbcTemplate.queryForObject("select count(*) from transactions", Long.class)).isZero();
            assertThat(upgradeDatabase.jdbcTemplate.queryForObject(
                    "select balance from accounts where account_number = 'LEGACY-SYSTEM'", Long.class)).isEqualTo(-100L);

            // Simulate the explicitly reviewed classification change before retrying V4.
            upgradeDatabase.jdbcTemplate.update(
                    "update accounts set accounting_class = 'ASSET' where account_number = 'LEGACY-SYSTEM'");
            upgradeDatabase.migrateToLatest();
            upgradeDatabase.assertReconciled();
        }
    }

    @Test
    void equityOffsetOverflow_abortsOpeningMigrationWithoutPartialJournals() throws SQLException {
        try (UpgradeDatabase upgradeDatabase = new UpgradeDatabase()) {
            upgradeDatabase.customer("VND", Long.MAX_VALUE, "ACTIVE");
            upgradeDatabase.customer("VND", Long.MAX_VALUE, "ACTIVE");
            upgradeDatabase.migrateTo("3");

            assertThatThrownBy(upgradeDatabase::migrateToLatest).hasStackTraceContaining("bigint out of range");

            assertThat(upgradeDatabase.jdbcTemplate.queryForObject("select count(*) from transactions", Long.class)).isZero();
            assertThat(upgradeDatabase.jdbcTemplate.queryForObject("select count(*) from ledger_entries", Long.class)).isZero();
            assertThat(upgradeDatabase.jdbcTemplate.queryForObject(
                    "select count(*) from accounts where accounting_class = 'EQUITY'", Long.class)).isZero();
            assertThat(upgradeDatabase.jdbcTemplate.queryForObject(
                    "select count(*) from accounts where balance = ?", Long.class, Long.MAX_VALUE)).isEqualTo(2L);
        }
    }

    private class UpgradeDatabase implements AutoCloseable {
        private final String schema = "ledger_" + UUID.randomUUID().toString().replace("-", "");
        private final Connection connection;
        private final String originalSchema;
        private final JdbcTemplate jdbcTemplate;

        UpgradeDatabase() throws SQLException {
            LedgerMigrationTest.this.jdbcTemplate.execute("create schema " + schema);
            connection = dataSource.getConnection();
            originalSchema = connection.getSchema();
            connection.setSchema(schema);
            jdbcTemplate = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            migrateTo("2");
        }

        void migrateTo(String target) {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                    .target(target).load().migrate();
        }

        void migrateToLatest() {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).load().migrate();
        }

        UUID customer(String currency, long balance, String status) {
            return jdbcTemplate.queryForObject("""
                    insert into accounts(account_number, customer_id, currency, balance, status, closed_at)
                    values (?, ?, ?, ?, ?, case when ? = 'CLOSED' then now() else null end) returning id
                    """, UUID.class, "M" + UUID.randomUUID().toString().replace("-", "").substring(0, 19),
                    UUID.randomUUID(), currency, balance, status, status);
        }

        long balance(UUID accountId) {
            return jdbcTemplate.queryForObject("select balance from accounts where id = ?", Long.class, accountId);
        }

        void assertReconciled() {
            assertThat(jdbcTemplate.queryForObject("""
                    select count(*) from (
                        select a.id from accounts a join currencies c on c.code = a.currency
                        left join ledger_entries e on e.account_id = a.id
                        group by a.id, c.minor_unit
                        having a.balance::numeric <> coalesce(sum(case
                            when (a.accounting_class = 'ASSET') = (e.side = 'DEBIT') then e.amount else -e.amount
                        end), 0) * power(10::numeric, c.minor_unit)
                    ) mismatches
                    """, Long.class)).isZero();
            assertThat(jdbcTemplate.queryForObject("""
                    select count(*) from (
                        select transaction_id from ledger_entries group by transaction_id
                        having sum(case side when 'DEBIT' then amount else -amount end) <> 0
                    ) unbalanced
                    """, Long.class)).isZero();
        }

        @Override
        public void close() throws SQLException {
            connection.setSchema(originalSchema);
            connection.close();
            LedgerMigrationTest.this.jdbcTemplate.execute("drop schema " + schema + " cascade");
        }
    }
}
