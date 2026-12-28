package thitkho.notificationservice.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

@Repository
public class NotificationRepository {
    private final JdbcTemplate jdbcTemplate;

    public NotificationRepository(DataSource dataSource) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    public void insert(UUID eventId, UUID customerId, String notificationType, String message, Instant createdAt) {
        jdbcTemplate.update("""
                insert into notifications(id, event_id, customer_id, notification_type, message, created_at)
                values (?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), eventId, customerId, notificationType, message, Timestamp.from(createdAt));
    }
}
