package thitkho.corebankingservice.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import thitkho.corebankingservice.config.LedgerConfiguration;
import thitkho.corebankingservice.mapper.LedgerMapperImpl;
import thitkho.corebankingservice.repository.LedgerRepository;
import thitkho.corebankingservice.repository.OutboxRepository;
import thitkho.corebankingservice.security.LedgerPostingAuthorization;
import thitkho.corebankingservice.service.LedgerService;
import thitkho.corebankingservice.service.impl.LedgerPostingEngine;
import thitkho.corebankingservice.service.impl.LedgerServiceImpl;
import thitkho.corebankingservice.service.impl.OutboxEventFactory;
import thitkho.corebankingservice.service.impl.TransferFailurePublisher;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

@TestConfiguration(proxyBeanMethods = false)
@Import({LedgerConfiguration.class, LedgerMapperImpl.class, LedgerRepository.class,
        OutboxRepository.class, LedgerPostingAuthorization.class, LedgerPostingEngine.class, LedgerServiceImpl.class, OutboxEventFactory.class,
        TransferFailurePublisher.class})
public class LedgerPostingTestConfiguration {
    @Bean
    Clock clock() {
        return Clock.fixed(Instant.parse("2026-11-22T00:00:00Z"), ZoneOffset.UTC);
    }

    @Bean
    LedgerTestFixture ledgerTestFixture(DataSource dataSource, LedgerService ledgerService) {
        return new LedgerTestFixture(dataSource, ledgerService);
    }
}
