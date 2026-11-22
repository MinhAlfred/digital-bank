-- Flyway runs this migration transactionally. Stop application writes during cutover.
LOCK TABLE accounts, currencies IN ACCESS EXCLUSIVE MODE;

ALTER TABLE accounts ADD COLUMN accounting_class VARCHAR(20);
UPDATE accounts SET accounting_class = 'LIABILITY' WHERE account_type = 'CUSTOMER';
UPDATE accounts SET accounting_class = 'ASSET'
WHERE account_number = 'SYS-CASH-VND' AND account_type = 'SYSTEM';

ALTER TABLE accounts
    ADD CONSTRAINT ck_accounts_accounting_class CHECK (accounting_class IN ('ASSET', 'LIABILITY', 'EQUITY')),
    ADD CONSTRAINT ck_accounts_customer_liability CHECK (account_type <> 'CUSTOMER' OR accounting_class = 'LIABILITY'),
    ADD CONSTRAINT uq_accounts_id_currency UNIQUE (id, currency);

-- Existing customer-account INSERTs need no new API/JPA field. System callers must specify a class.
CREATE FUNCTION ledger_default_customer_class() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.account_type = 'CUSTOMER' AND NEW.accounting_class IS NULL THEN
        NEW.accounting_class := 'LIABILITY';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_accounts_default_class BEFORE INSERT ON accounts
FOR EACH ROW EXECUTE FUNCTION ledger_default_customer_class();

CREATE TABLE transactions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    transaction_type VARCHAR(20) NOT NULL,
    currency VARCHAR(3) NOT NULL REFERENCES currencies(code),
    reversal_of UUID REFERENCES transactions(id),
    actor_id VARCHAR(200) NOT NULL CHECK (btrim(actor_id) <> ''),
    reason VARCHAR(500) NOT NULL CHECK (btrim(reason) <> ''),
    created_at TIMESTAMPTZ NOT NULL DEFAULT transaction_timestamp(),
    insert_xid xid8 NOT NULL DEFAULT pg_current_xact_id(),
    CONSTRAINT ck_transactions_type CHECK (transaction_type IN ('POSTING', 'REVERSAL', 'OPENING_BALANCE')),
    CONSTRAINT ck_transactions_reversal CHECK (
        (transaction_type = 'REVERSAL') = (reversal_of IS NOT NULL) AND reversal_of IS DISTINCT FROM id),
    CONSTRAINT uq_transactions_reversal UNIQUE (reversal_of),
    CONSTRAINT uq_transactions_id_currency UNIQUE (id, currency)
);
CREATE INDEX idx_transactions_currency_created_at ON transactions(currency, created_at, id);
CREATE UNIQUE INDEX uq_transactions_opening_currency ON transactions(currency)
WHERE transaction_type = 'OPENING_BALANCE';

CREATE TABLE ledger_entries (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    transaction_id UUID NOT NULL,
    line_number INTEGER NOT NULL CHECK (line_number > 0),
    account_id UUID NOT NULL,
    currency VARCHAR(3) NOT NULL,
    side VARCHAR(6) NOT NULL CHECK (side IN ('DEBIT', 'CREDIT')),
    -- Unconstrained numeric plus explicit bounds rejects excess precision BEFORE any rounding.
    amount NUMERIC NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT transaction_timestamp(),
    CONSTRAINT ck_ledger_entries_amount CHECK (
        amount > 0 AND amount < 10000000000000000000 AND amount = trunc(amount, 4)),
    CONSTRAINT uq_ledger_entries_transaction_line UNIQUE (transaction_id, line_number),
    CONSTRAINT fk_ledger_entries_transaction_currency FOREIGN KEY (transaction_id, currency)
        REFERENCES transactions(id, currency),
    CONSTRAINT fk_ledger_entries_account_currency FOREIGN KEY (account_id, currency)
        REFERENCES accounts(id, currency)
);
CREATE INDEX idx_ledger_entries_account_created_at ON ledger_entries(account_id, created_at, id);

CREATE TABLE idempotency_records (
    caller_id VARCHAR(200) NOT NULL CHECK (btrim(caller_id) <> ''),
    operation VARCHAR(20) NOT NULL CHECK (operation IN ('POSTING', 'REVERSAL')),
    idempotency_key VARCHAR(128) NOT NULL CHECK (btrim(idempotency_key) <> ''),
    request_fingerprint VARCHAR(64) NOT NULL CHECK (request_fingerprint ~ '^[0-9a-f]{64}$'),
    transaction_id UUID NOT NULL REFERENCES transactions(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT transaction_timestamp(),
    CONSTRAINT pk_idempotency_records PRIMARY KEY (caller_id, operation, idempotency_key),
    CONSTRAINT uq_idempotency_records_transaction UNIQUE (transaction_id)
);

CREATE FUNCTION ledger_prepare_transaction() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    -- Never trust a supplied xid; it gates later additions to this journal.
    NEW.insert_xid := pg_current_xact_id();
    IF NEW.transaction_type = 'REVERSAL' AND NOT EXISTS (
        SELECT 1 FROM transactions
        WHERE id = NEW.reversal_of AND transaction_type = 'POSTING' AND currency = NEW.currency
          AND insert_xid <> pg_current_xact_id()
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'Reversal requires an existing committed normal journal';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_transactions_prepare BEFORE INSERT ON transactions
FOR EACH ROW EXECUTE FUNCTION ledger_prepare_transaction();

CREATE FUNCTION ledger_validate_entry() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    journal transactions%ROWTYPE;
    entry_account accounts%ROWTYPE;
    currency_scale SMALLINT;
BEGIN
    SELECT * INTO STRICT journal FROM transactions WHERE id = NEW.transaction_id;
    IF journal.insert_xid <> pg_current_xact_id() THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'Cannot append to a committed journal';
    END IF;
    -- Serialize eligibility against account status/classification changes.
    SELECT * INTO STRICT entry_account FROM accounts WHERE id = NEW.account_id FOR SHARE;
    IF journal.transaction_type <> 'OPENING_BALANCE' AND entry_account.status <> 'ACTIVE' THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'Ledger posting requires ACTIVE accounts';
    END IF;
    SELECT minor_unit INTO STRICT currency_scale FROM currencies WHERE code = NEW.currency FOR SHARE;
    IF NEW.amount <> trunc(NEW.amount, currency_scale) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'Ledger amount has fractional minor units';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_ledger_entries_validate BEFORE INSERT ON ledger_entries
FOR EACH ROW EXECUTE FUNCTION ledger_validate_entry();

CREATE FUNCTION ledger_validate_idempotency() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM transactions WHERE id = NEW.transaction_id AND insert_xid = pg_current_xact_id()
          AND actor_id = NEW.caller_id AND transaction_type = NEW.operation
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'Idempotency result must belong to this caller and posting transaction';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_idempotency_records_validate BEFORE INSERT ON idempotency_records
FOR EACH ROW EXECUTE FUNCTION ledger_validate_idempotency();

CREATE FUNCTION ledger_check_journal() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    journal_id UUID;
    journal transactions%ROWTYPE;
BEGIN
    -- Branch before accessing NEW: these trigger tables have different record shapes.
    IF TG_TABLE_NAME = 'transactions' THEN
        journal_id := NEW.id;
    ELSE
        journal_id := NEW.transaction_id;
    END IF;
    SELECT * INTO STRICT journal FROM transactions WHERE id = journal_id;
    IF NOT EXISTS (
        SELECT 1 FROM ledger_entries WHERE transaction_id = journal_id
        HAVING count(*) >= 2 AND count(DISTINCT account_id) >= 2
           AND sum(CASE WHEN side = 'DEBIT' THEN amount ELSE -amount END) = 0
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'Journal must contain balanced debit and credit entries on distinct accounts';
    END IF;
    IF journal.transaction_type <> 'OPENING_BALANCE' AND NOT EXISTS (
        SELECT 1 FROM idempotency_records WHERE transaction_id = journal_id
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'Journal requires an atomic idempotency result';
    END IF;
    IF journal.transaction_type = 'REVERSAL' AND EXISTS (
        (SELECT account_id, side, amount FROM ledger_entries WHERE transaction_id = journal_id
         EXCEPT ALL
         SELECT account_id, CASE side WHEN 'DEBIT' THEN 'CREDIT' ELSE 'DEBIT' END, amount
         FROM ledger_entries WHERE transaction_id = journal.reversal_of)
        UNION ALL
        (SELECT account_id, CASE side WHEN 'DEBIT' THEN 'CREDIT' ELSE 'DEBIT' END, amount
         FROM ledger_entries WHERE transaction_id = journal.reversal_of
         EXCEPT ALL
         SELECT account_id, side, amount FROM ledger_entries WHERE transaction_id = journal_id)
    ) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'Reversal must exactly invert every original entry';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER ck_transactions_complete AFTER INSERT ON transactions
DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_check_journal();
-- Check entry inserts too: SET CONSTRAINTS IMMEDIATE must not allow later unbalancing.
CREATE CONSTRAINT TRIGGER ck_ledger_entries_complete AFTER INSERT ON ledger_entries
DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_check_journal();

CREATE FUNCTION ledger_reject_mutation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'Ledger history is immutable; post a reversal';
END;
$$;
CREATE TRIGGER trg_transactions_immutable BEFORE UPDATE OR DELETE ON transactions
FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER trg_ledger_entries_immutable BEFORE UPDATE OR DELETE ON ledger_entries
FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER trg_idempotency_records_immutable BEFORE UPDATE OR DELETE ON idempotency_records
FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER trg_transactions_no_truncate BEFORE TRUNCATE ON transactions
FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER trg_ledger_entries_no_truncate BEFORE TRUNCATE ON ledger_entries
FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER trg_idempotency_records_no_truncate BEFORE TRUNCATE ON idempotency_records
FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

CREATE FUNCTION ledger_protect_account_history() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.accounting_class, NEW.currency, NEW.account_type, NEW.customer_id)
        IS DISTINCT FROM (OLD.accounting_class, OLD.currency, OLD.account_type, OLD.customer_id)
        AND EXISTS (SELECT 1 FROM ledger_entries WHERE account_id = OLD.id) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'Cannot reinterpret an account with ledger history';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_accounts_protect_ledger BEFORE UPDATE ON accounts
FOR EACH ROW EXECUTE FUNCTION ledger_protect_account_history();

CREATE FUNCTION ledger_protect_currency_scale() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.minor_unit <> OLD.minor_unit AND EXISTS (SELECT 1 FROM accounts WHERE currency = OLD.code) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'Cannot change currency scale while accounts depend on it';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_currencies_protect_scale BEFORE UPDATE ON currencies
FOR EACH ROW EXECUTE FUNCTION ledger_protect_currency_scale();
