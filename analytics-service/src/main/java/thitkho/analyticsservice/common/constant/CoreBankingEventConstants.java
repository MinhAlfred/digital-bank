package thitkho.analyticsservice.common.constant;

public final class CoreBankingEventConstants {
    public static final String MONEY_TRANSFERRED_TOPIC = "core-banking.money-transferred.v1";
    public static final String MONEY_TRANSFERRED_EVENT = "MoneyTransferred";
    public static final String TRANSFER_FAILED_TOPIC = "core-banking.transfer-failed.v1";
    public static final String TRANSFER_FAILED_EVENT = "TransferFailed";
    public static final int SUPPORTED_SCHEMA_VERSION = 1;

    private CoreBankingEventConstants() {
    }
}
