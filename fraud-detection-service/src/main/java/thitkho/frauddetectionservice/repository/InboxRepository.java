package thitkho.frauddetectionservice.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

@Repository
public class InboxRepository {
    private final JdbcTemplate jdbcTemplate;

    public InboxRepository(DataSource dataSource) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    public boolean recordIfNew(UUID eventId, String eventType, Instant receivedAt) {
        return jdbcTemplate.update("""
                insert into inbox_events(event_id, event_type, received_at) values (?, ?, ?)
                on conflict (event_id) do nothing
                """, eventId, eventType, Timestamp.from(receivedAt)) == 1;
    }
}
