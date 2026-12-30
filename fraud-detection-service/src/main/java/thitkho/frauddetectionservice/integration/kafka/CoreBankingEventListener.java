package thitkho.frauddetectionservice.integration.kafka;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import thitkho.frauddetectionservice.common.constant.CoreBankingEventConstants;
import thitkho.frauddetectionservice.common.dto.external.corebanking.MoneyTransferredEvent;
import thitkho.frauddetectionservice.service.FraudDetectionService;
import tools.jackson.databind.json.JsonMapper;

/** Thin adapter: parse the wire message and delegate. Failures are retried and routed to DLT by KafkaErrorHandler. */
@Component
public class CoreBankingEventListener {
    private final FraudDetectionService fraudDetectionService;
    private final JsonMapper jsonMapper;

    public CoreBankingEventListener(FraudDetectionService fraudDetectionService, JsonMapper jsonMapper) {
        this.fraudDetectionService = fraudDetectionService;
        this.jsonMapper = jsonMapper;
    }

    @KafkaListener(topics = CoreBankingEventConstants.MONEY_TRANSFERRED_TOPIC)
    public void onMoneyTransferred(String payload) {
        fraudDetectionService.evaluateMoneyTransferred(jsonMapper.readValue(payload, MoneyTransferredEvent.class));
    }
}
