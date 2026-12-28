package thitkho.corebankingservice.common.constant;

public final class OutboxConstants {
    public static final int EVENT_SCHEMA_VERSION = 1;
    public static final String EVENT_ID_HEADER = "event-id";
    public static final String EVENT_TYPE_HEADER = "event-type";
    public static final int MAX_ERROR_LENGTH = 500;
    public static final int MAX_BACKOFF_EXPONENT = 20;

    private OutboxConstants() {
    }
}
