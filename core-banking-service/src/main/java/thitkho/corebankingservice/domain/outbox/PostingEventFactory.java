package thitkho.corebankingservice.domain.outbox;

import thitkho.corebankingservice.domain.ledger.LedgerAccount;
import thitkho.corebankingservice.domain.ledger.PostedJournal;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Builds the events for a newly posted journal; runs inside the posting transaction, so it must not do I/O. */
@FunctionalInterface
public interface PostingEventFactory {
    PostingEventFactory NONE = (journal, accounts) -> List.of();

    List<OutboxEventDraft> create(PostedJournal journal, Map<UUID, LedgerAccount> lockedAccounts);
}
