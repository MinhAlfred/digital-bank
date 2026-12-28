package thitkho.corebankingservice.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import thitkho.corebankingservice.common.constant.OutboxConstants;
import thitkho.corebankingservice.domain.outbox.OutboxEventDraft;
import thitkho.corebankingservice.domain.outbox.OutboxMessage;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** JDBC access to {@code outbox_events}; {@link #append} shares the caller's transaction, the rest do not need one. */
@Repository
public class OutboxRepository {
    private final JdbcTemplate jdbcTemplate;

    public OutboxRepository(DataSource dataSource) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    public void append(List<OutboxEventDraft> drafts, Instant createdAt) {
        if (drafts.isEmpty()) {
            return;
        }
        Timestamp timestamp = Timestamp.from(createdAt);
        jdbcTemplate.batchUpdate("""
                insert into outbox_events(id, aggregate_type, aggregate_id, event_type, topic, event_key, payload,
                                          created_at, next_attempt_at)
                values (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?)
                """, drafts, drafts.size(), (statement, draft) -> {
            statement.setObject(1, draft.id());
            statement.setString(2, draft.aggregateType());
            statement.setObject(3, draft.aggregateId());
            statement.setString(4, draft.eventType());
            statement.setString(5, draft.topic());
            statement.setString(6, draft.eventKey());
            statement.setString(7, draft.payload());
            statement.setTimestamp(8, timestamp);
            statement.setTimestamp(9, timestamp);
        });
    }

    /**
     * Atomically leases due rows. {@code skip locked} lets several relays run side by side, and moving
     * {@code next_attempt_at} to {@code leaseUntil} hides the rows without holding a database lock while publishing.
     */
    public List<OutboxMessage> claimDue(Instant now, Instant leaseUntil, int limit) {
        return jdbcTemplate.query("""
                update outbox_events as event
                set attempts = event.attempts + 1, next_attempt_at = ?
                where event.id in (
                    select candidate.id from outbox_events candidate
                    where candidate.published_at is null and candidate.next_attempt_at <= ?
                    order by candidate.created_at, candidate.id
                    limit ?
                    for update skip locked)
                returning event.id, event.topic, event.event_key, event.event_type, event.payload::text as payload,
                          event.attempts, event.created_at
                """, (row, index) -> new OutboxMessage(row.getObject("id", UUID.class), row.getString("topic"),
                row.getString("event_key"), row.getString("event_type"), row.getString("payload"),
                row.getInt("attempts"), row.getTimestamp("created_at").toInstant()),
                Timestamp.from(leaseUntil), Timestamp.from(now), limit).stream()
                .sorted(Comparator.comparing(OutboxMessage::createdAt).thenComparing(OutboxMessage::id))
                .toList();
    }

    public void markPublished(UUID id, Instant publishedAt) {
        jdbcTemplate.update("""
                update outbox_events set published_at = ?, last_error = null
                where id = ? and published_at is null
                """, Timestamp.from(publishedAt), id);
    }

    public void markFailed(UUID id, Instant nextAttemptAt, String error) {
        jdbcTemplate.update("""
                update outbox_events set next_attempt_at = ?, last_error = ?
                where id = ? and published_at is null
                """, Timestamp.from(nextAttemptAt), truncate(error), id);
    }

    /** Returns claimed-but-unsent rows so the next poll picks them up immediately and the attempt is not counted. */
    public void release(List<UUID> ids, Instant now) {
        if (ids.isEmpty()) {
            return;
        }
        jdbcTemplate.update("""
                update outbox_events set next_attempt_at = ?, attempts = greatest(attempts - 1, 0)
                where id = any (?) and published_at is null
                """, Timestamp.from(now), new SqlArrayValue("uuid", ids.toArray()));
    }

    private String truncate(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= OutboxConstants.MAX_ERROR_LENGTH
                ? error : error.substring(0, OutboxConstants.MAX_ERROR_LENGTH);
    }
}
