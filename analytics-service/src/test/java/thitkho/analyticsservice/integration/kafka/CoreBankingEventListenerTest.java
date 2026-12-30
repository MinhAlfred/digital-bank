package thitkho.analyticsservice.integration.kafka;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import thitkho.analyticsservice.common.dto.external.corebanking.MoneyTransferredEvent;
import thitkho.analyticsservice.common.dto.external.corebanking.TransferFailedEvent;
import thitkho.analyticsservice.service.AnalyticsService;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class CoreBankingEventListenerTest {
    @Mock private AnalyticsService analyticsService;

    @Test
    void onMoneyTransferred_parsesCoreEnvelopeIgnoringFutureFields() {
        CoreBankingEventListener listener = new CoreBankingEventListener(analyticsService,
                JsonMapper.builder().build());
        UUID eventId = UUID.randomUUID();
        String payload = """
                {"eventId":"%s","eventType":"MoneyTransferred","schemaVersion":1,"occurredAt":"2026-12-28T10:15:00Z",
                 "aggregateId":"%s","futureField":true,
                 "data":{"transactionId":"%s","fromAccountId":"%s","toAccountId":"%s","fromCustomerId":"%s",
                         "toCustomerId":"%s","amount":"12.30","currency":"USD","extra":1}}
                """.formatted(eventId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID());

        listener.onMoneyTransferred(payload);

        ArgumentCaptor<MoneyTransferredEvent> event = ArgumentCaptor.forClass(MoneyTransferredEvent.class);
        then(analyticsService).should().handleMoneyTransferred(event.capture());
        assertThat(event.getValue().eventId()).isEqualTo(eventId);
        assertThat(event.getValue().data().amount()).isEqualTo("12.30");
    }

    @Test
    void onTransferFailed_parsesCoreEnvelopeIgnoringFutureFields() {
        CoreBankingEventListener listener = new CoreBankingEventListener(analyticsService,
                JsonMapper.builder().build());
        UUID eventId = UUID.randomUUID();
        String payload = """
                {"eventId":"%s","eventType":"TransferFailed","schemaVersion":1,"occurredAt":"2026-12-28T10:20:00Z",
                 "aggregateId":"%s","futureField":true,
                 "data":{"attemptId":"%s","customerId":"%s","fromAccountId":"%s","toAccountId":"%s",
                         "amount":"900000","currency":"VND","errorCode":"INSUFFICIENT_FUNDS"}}
                """.formatted(eventId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID());

        listener.onTransferFailed(payload);

        ArgumentCaptor<TransferFailedEvent> event = ArgumentCaptor.forClass(TransferFailedEvent.class);
        then(analyticsService).should().handleTransferFailed(event.capture());
        assertThat(event.getValue().eventId()).isEqualTo(eventId);
        assertThat(event.getValue().data().errorCode()).isEqualTo("INSUFFICIENT_FUNDS");
    }

    @Test
    void unparseablePayload_throwsJacksonExceptionForDltRouting() {
        CoreBankingEventListener listener = new CoreBankingEventListener(analyticsService,
                JsonMapper.builder().build());

        assertThatThrownBy(() -> listener.onMoneyTransferred("bad-json")).isInstanceOf(JacksonException.class);
        assertThatThrownBy(() -> listener.onTransferFailed("bad-json")).isInstanceOf(JacksonException.class);
        verifyNoInteractions(analyticsService);
    }
}
