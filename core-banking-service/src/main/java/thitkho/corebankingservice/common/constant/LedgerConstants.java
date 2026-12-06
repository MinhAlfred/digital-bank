package thitkho.corebankingservice.common.constant;

import java.math.BigDecimal;

public final class LedgerConstants {
    public static final String POSTING_OPERATION = "POSTING";
    public static final String POSTING_AUTHORITY = "SCOPE_ledger.post";
    public static final String FINGERPRINT_VERSION = "ledger-posting-v1";
    public static final int MAX_ENTRIES = 100;
    public static final int MAX_REASON_LENGTH = 500;
    public static final int MAX_KEY_LENGTH = 128;
    public static final int MAX_ACTOR_LENGTH = 200;
    public static final int MAX_CURRENCY_SCALE = 4;
    public static final BigDecimal AMOUNT_UPPER_BOUND = new BigDecimal("10000000000000000000");

    private LedgerConstants() {
    }
}
