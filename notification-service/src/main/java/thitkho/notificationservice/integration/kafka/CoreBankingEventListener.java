package thitkho.notificationservice.integration.kafka;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import thitkho.notificationservice.common.constant.CoreBankingEventConstants;
import thitkho.notificationservice.common.dto.external.corebanking.MoneyTransferredEvent;
import thitkho.notificationservice.service.NotificationService;
import tools.jackson.databind.json.JsonMapper;

/** Thin adapter: parse the wire message and delegate. Failures are retried and then skipped by the container. */
@Component
public class CoreBankingEventListener {
    private final NotificationService notificationService;
    private final JsonMapper jsonMapper;

    public CoreBankingEventListener(NotificationService notificationService, JsonMapper jsonMapper) {
        this.notificationService = notificationService;
        this.jsonMapper = jsonMapper;
    }

    @KafkaListener(topics = CoreBankingEventConstants.MONEY_TRANSFERRED_TOPIC)
    public void onMoneyTransferred(String payload) {
        notificationService.handleMoneyTransferred(jsonMapper.readValue(payload, MoneyTransferredEvent.class));
    }
}
