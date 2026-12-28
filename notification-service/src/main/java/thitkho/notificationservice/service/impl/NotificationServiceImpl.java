package thitkho.notificationservice.service.impl;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import thitkho.notificationservice.common.constant.CoreBankingEventConstants;
import thitkho.notificationservice.common.constant.NotificationConstants;
import thitkho.notificationservice.common.dto.external.corebanking.MoneyTransferredEvent;
import thitkho.notificationservice.repository.InboxRepository;
import thitkho.notificationservice.repository.NotificationRepository;
import thitkho.notificationservice.service.NotificationService;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

@Slf4j
@Service
public class NotificationServiceImpl implements NotificationService {
    private final InboxRepository inboxRepository;
    private final NotificationRepository notificationRepository;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    public NotificationServiceImpl(InboxRepository inboxRepository, NotificationRepository notificationRepository,
                                   PlatformTransactionManager platformTransactionManager, Clock clock) {
        this.inboxRepository = inboxRepository;
        this.notificationRepository = notificationRepository;
        this.transactionTemplate = new TransactionTemplate(platformTransactionManager);
        this.clock = clock;
    }

    @Override
    public boolean handleMoneyTransferred(MoneyTransferredEvent event) {
        validate(event);
        // Inbox row and notifications commit together: a crash can never leave an event marked done without effect.
        boolean processed = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            Instant now = clock.instant();
            if (!inboxRepository.recordIfNew(event.eventId(), event.eventType(), now)) {
                return false;
            }
            MoneyTransferredEvent.Data data = event.data();
            String money = data.amount() + " " + data.currency();
            notificationRepository.insert(event.eventId(), data.fromCustomerId(),
                    NotificationConstants.TRANSFER_SENT, "You sent " + money, now);
            notificationRepository.insert(event.eventId(), data.toCustomerId(),
                    NotificationConstants.TRANSFER_RECEIVED, "You received " + money, now);
            return true;
        }));
        if (processed) {
            log.info("Transfer notifications created eventId={}", event.eventId());
        } else {
            log.info("Duplicate event ignored eventId={} eventType={}", event.eventId(), event.eventType());
        }
        return processed;
    }

    private void validate(MoneyTransferredEvent event) {
        if (event == null || event.eventId() == null || event.data() == null
                || !CoreBankingEventConstants.MONEY_TRANSFERRED_EVENT.equals(event.eventType())
                || event.schemaVersion() != CoreBankingEventConstants.SUPPORTED_SCHEMA_VERSION
                || Objects.isNull(event.data().fromCustomerId()) || Objects.isNull(event.data().toCustomerId())
                || event.data().amount() == null || event.data().currency() == null) {
            throw new IllegalArgumentException("Malformed or unsupported MoneyTransferred event");
        }
    }
}
