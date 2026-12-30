package thitkho.corebankingservice.domain.outbox;

/** Published event contracts: the name travels in the envelope, the topic is versioned with the schema. */
public enum OutboxEventType {
    MONEY_DEPOSITED("MoneyDeposited", "core-banking.money-deposited.v1", "TRANSACTION"),
    MONEY_TRANSFERRED("MoneyTransferred", "core-banking.money-transferred.v1", "TRANSACTION"),
    TRANSFER_FAILED("TransferFailed", "core-banking.transfer-failed.v1", "TRANSFER_ATTEMPT"),
    ACCOUNT_FROZEN("AccountFrozen", "core-banking.account-frozen.v1", "ACCOUNT"),
    TRANSACTION_REVERSED("TransactionReversed", "core-banking.transaction-reversed.v1", "TRANSACTION");

    private final String eventName;
    private final String topic;
    private final String aggregateType;

    OutboxEventType(String eventName, String topic, String aggregateType) {
        this.eventName = eventName;
        this.topic = topic;
        this.aggregateType = aggregateType;
    }

    public String eventName() {
        return eventName;
    }

    public String topic() {
        return topic;
    }

    public String aggregateType() {
        return aggregateType;
    }
}
