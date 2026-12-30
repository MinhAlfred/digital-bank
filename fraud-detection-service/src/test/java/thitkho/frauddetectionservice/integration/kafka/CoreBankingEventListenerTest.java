package thitkho.frauddetectionservice.integration.kafka;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import thitkho.frauddetectionservice.common.dto.external.corebanking.MoneyTransferredEvent;
import thitkho.frauddetectionservice.service.FraudDetectionService;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class CoreBankingEventListenerTest {
    @Mock private FraudDetectionService fraudDetectionService;

    @Test
    void onMoneyTransferred_parsesCoreEnvelopeIgnoringFutureFields() {
        CoreBankingEventListener listener = new CoreBankingEventListener(fraudDetectionService,
                JsonMapper.builder().build());
        UUID eventId = UUID.randomUUID();
        UUID fromCustomerId = UUID.randomUUID();
        String payload = """
                {"eventId":"%s","eventType":"MoneyTransferred","schemaVersion":1,"occurredAt":"2026-12-28T10:00:00Z",
                 "aggregateId":"%s","futureField":true,
                 "data":{"transactionId":"%s","fromAccountId":"%s","toAccountId":"%s","fromCustomerId":"%s",
                         "toCustomerId":"%s","amount":"60000000","currency":"VND","newDataField":1}}
                """.formatted(eventId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                fromCustomerId, UUID.randomUUID());

        listener.onMoneyTransferred(payload);

        ArgumentCaptor<MoneyTransferredEvent> event = ArgumentCaptor.forClass(MoneyTransferredEvent.class);
        then(fraudDetectionService).should().evaluateMoneyTransferred(event.capture());
        assertThat(event.getValue().eventId()).isEqualTo(eventId);
        assertThat(event.getValue().data().amount()).isEqualTo("60000000");
        assertThat(event.getValue().data().fromCustomerId()).isEqualTo(fromCustomerId);
    }

    @Test
    void onMoneyTransferred_unparseablePayload_throwsJacksonExceptionForDltRouting() {
        CoreBankingEventListener listener = new CoreBankingEventListener(fraudDetectionService,
                JsonMapper.builder().build());

        assertThatThrownBy(() -> listener.onMoneyTransferred("not json")).isInstanceOf(JacksonException.class);
        verifyNoInteractions(fraudDetectionService);
    }
}
