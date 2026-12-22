package thitkho.corebankingservice.common.constant;

public final class TransferApiConstants {
    public static final String BASE_PATH = "/api/transfers";
    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    public static final String CURRENCY_PATTERN = "^[A-Z]{3}$";
    public static final String CUSTOMER_ACTOR_PREFIX = "customer:";
    public static final String ACTIVE_CUSTOMER_STATUS = "ACTIVE";
    public static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;
    public static final int MAX_DESCRIPTION_LENGTH = 500;

    private TransferApiConstants() {
    }
}
