package thitkho.analyticsservice.integration.kafka;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import thitkho.analyticsservice.common.constant.CoreBankingEventConstants;
import thitkho.analyticsservice.common.dto.external.corebanking.MoneyTransferredEvent;
import thitkho.analyticsservice.common.dto.external.corebanking.TransferFailedEvent;
import thitkho.analyticsservice.service.AnalyticsService;
import tools.jackson.databind.json.JsonMapper;

/** Thin adapter: parse wire events and delegate. Failures are retried and routed to DLT by KafkaErrorHandler. */
@Component
public class CoreBankingEventListener {
    private final AnalyticsService analyticsService;
    private final JsonMapper jsonMapper;

    public CoreBankingEventListener(AnalyticsService analyticsService, JsonMapper jsonMapper) {
        this.analyticsService = analyticsService;
        this.jsonMapper = jsonMapper;
    }

    @KafkaListener(topics = CoreBankingEventConstants.MONEY_TRANSFERRED_TOPIC)
    public void onMoneyTransferred(String payload) {
        analyticsService.handleMoneyTransferred(jsonMapper.readValue(payload, MoneyTransferredEvent.class));
    }

    @KafkaListener(topics = CoreBankingEventConstants.TRANSFER_FAILED_TOPIC)
    public void onTransferFailed(String payload) {
        analyticsService.handleTransferFailed(jsonMapper.readValue(payload, TransferFailedEvent.class));
    }
}
