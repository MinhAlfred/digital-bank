package thitkho.notificationservice.integration.kafka;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import thitkho.notificationservice.common.dto.external.corebanking.MoneyTransferredEvent;
import thitkho.notificationservice.service.NotificationService;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class CoreBankingEventListenerTest {
    @Mock private NotificationService notificationService;

    @Test
    void onMoneyTransferred_parsesCoreEnvelopeIgnoringFieldsAddedLater() {
        CoreBankingEventListener listener = new CoreBankingEventListener(notificationService,
                JsonMapper.builder().build());
        UUID eventId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        String payload = """
                {"eventId":"%s","eventType":"MoneyTransferred","schemaVersion":1,"occurredAt":"2026-12-23T00:00:00Z",
                 "aggregateId":"%s","futureField":true,
                 "data":{"transactionId":"%s","fromAccountId":"%s","toAccountId":"%s","fromCustomerId":"%s",
                         "toCustomerId":"%s","amount":"12.30","currency":"USD","newDataField":1}}
                """.formatted(eventId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                customerId, customerId);

        listener.onMoneyTransferred(payload);

        ArgumentCaptor<MoneyTransferredEvent> event = ArgumentCaptor.forClass(MoneyTransferredEvent.class);
        then(notificationService).should().handleMoneyTransferred(event.capture());
        assertThat(event.getValue().eventId()).isEqualTo(eventId);
        assertThat(event.getValue().data().amount()).isEqualTo("12.30");
        assertThat(event.getValue().data().fromCustomerId()).isEqualTo(customerId);
    }

    @Test
    void onMoneyTransferred_unparseablePayload_failsSoTheContainerCanRetryOrSkipIt() {
        CoreBankingEventListener listener = new CoreBankingEventListener(notificationService,
                JsonMapper.builder().build());

        assertThatThrownBy(() -> listener.onMoneyTransferred("not json")).isInstanceOf(JacksonException.class);
        verifyNoInteractions(notificationService);
    }
}
