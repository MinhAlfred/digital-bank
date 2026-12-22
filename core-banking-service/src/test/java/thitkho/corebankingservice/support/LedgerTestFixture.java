package thitkho.corebankingservice.support;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import thitkho.corebankingservice.common.constant.LedgerConstants;
import thitkho.corebankingservice.common.dto.ledger.LedgerEntryRequest;
import thitkho.corebankingservice.common.dto.ledger.LedgerPostingResponse;
import thitkho.corebankingservice.common.dto.ledger.PostLedgerRequest;
import thitkho.corebankingservice.domain.ledger.EntrySide;
import thitkho.corebankingservice.service.LedgerService;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

public class LedgerTestFixture {
    private final JdbcTemplate jdbcTemplate;
    private final LedgerService ledgerService;

    public LedgerTestFixture(DataSource dataSource, LedgerService ledgerService) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
        this.ledgerService = ledgerService;
    }

    public void authenticate(String actor) {
        authenticate(actor, LedgerConstants.POSTING_AUTHORITY);
    }

    public void authenticate(String actor, String authority) {
        Jwt jwt = Jwt.withTokenValue("test-only-ledger-token").header("alg", "HS256").subject(actor).build();
        var securityContext = SecurityContextHolder.createEmptyContext();
        securityContext.setAuthentication(new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority(authority))));
        SecurityContextHolder.setContext(securityContext);
    }

    public UUID customer(String currency) {
        return customer(UUID.randomUUID(), currency);
    }

    public UUID customer(UUID customerId, String currency) {
        return jdbcTemplate.queryForObject("""
                insert into accounts(account_number, customer_id, currency) values (?, ?, ?) returning id
                """, UUID.class, accountNumber(), customerId, currency);
    }

    public UUID system(String currency, String accountingClass) {
        return jdbcTemplate.queryForObject("""
                insert into accounts(account_number, account_type, accounting_class, currency)
                values (?, 'SYSTEM', ?, ?) returning id
                """, UUID.class, accountNumber(), accountingClass, currency);
    }

    public LedgerPostingResponse fund(UUID accountId, String currency, String amount) {
        UUID cash = system(currency, "ASSET");
        return ledgerService.post(request(UUID.randomUUID().toString(), currency,
                cash, EntrySide.DEBIT, accountId, EntrySide.CREDIT, amount));
    }

    public PostLedgerRequest transfer(String key, UUID source, UUID destination, String amount) {
        return request(key, "VND", source, EntrySide.DEBIT, destination, EntrySide.CREDIT, amount);
    }

    public PostLedgerRequest request(String key, String currency, UUID first, EntrySide firstSide,
                                     UUID second, EntrySide secondSide, String amount) {
        return new PostLedgerRequest(key, currency, "Test journal", List.of(
                new LedgerEntryRequest(first, firstSide, new BigDecimal(amount)),
                new LedgerEntryRequest(second, secondSide, new BigDecimal(amount))));
    }

    public long balance(UUID accountId) {
        return jdbcTemplate.queryForObject("select balance from accounts where id = ?", Long.class, accountId);
    }

    public long version(UUID accountId) {
        return jdbcTemplate.queryForObject("select version from accounts where id = ?", Long.class, accountId);
    }

    public long journalCount(String actor) {
        return jdbcTemplate.queryForObject("select count(*) from transactions where actor_id = ?", Long.class, actor);
    }

    public long entryCount(UUID journalId) {
        return jdbcTemplate.queryForObject("select count(*) from ledger_entries where transaction_id = ?", Long.class, journalId);
    }

    public long receiptCount(String actor, String key) {
        return jdbcTemplate.queryForObject("""
                select count(*) from idempotency_records where caller_id = ? and idempotency_key = ?
                """, Long.class, actor, key);
    }

    public void status(UUID accountId, String status) {
        jdbcTemplate.update("""
                update accounts set status = ?, closed_at = case when ? = 'CLOSED' then now() else null end where id = ?
                """, status, status, accountId);
    }

    public void assertReconciled(UUID... accountIds) {
        for (UUID accountId : accountIds) {
            BigDecimal calculated = jdbcTemplate.queryForObject("""
                    select coalesce(sum(case when (a.accounting_class = 'ASSET') = (e.side = 'DEBIT')
                        then e.amount else -e.amount end), 0) * power(10::numeric, c.minor_unit)
                    from accounts a join currencies c on c.code = a.currency
                    left join ledger_entries e on e.account_id = a.id where a.id = ?
                    group by a.id, c.minor_unit
                    """, BigDecimal.class, accountId);
            assertThat(calculated).isEqualByComparingTo(BigDecimal.valueOf(balance(accountId)));
        }
    }

    private String accountNumber() {
        return "P" + UUID.randomUUID().toString().replace("-", "").substring(0, 19);
    }
}
