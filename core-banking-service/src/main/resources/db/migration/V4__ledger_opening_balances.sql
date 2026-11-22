-- Run with applications stopped. Lock the snapshot and initialize history exactly once via Flyway.
LOCK TABLE accounts, currencies, transactions, ledger_entries, idempotency_records IN ACCESS EXCLUSIVE MODE;

DO $$
DECLARE
    currency_row RECORD;
    journal_id UUID;
    equity_id UUID;
    net_debit_minor NUMERIC;
BEGIN
    -- V3 leaves unknown system classes unset so a reviewed V3_1 migration can assign them.
    IF EXISTS (SELECT 1 FROM accounts WHERE accounting_class IS NULL) THEN
        RAISE EXCEPTION 'Ledger cutover requires explicit classification of every existing system account';
    END IF;
    ALTER TABLE accounts ALTER COLUMN accounting_class SET NOT NULL;

    FOR currency_row IN
        SELECT c.code, c.minor_unit FROM currencies c
        WHERE EXISTS (SELECT 1 FROM accounts a WHERE a.currency = c.code AND a.balance <> 0)
        ORDER BY c.code
    LOOP
        SELECT sum(CASE accounting_class WHEN 'ASSET' THEN balance::NUMERIC ELSE -balance::NUMERIC END)
        INTO net_debit_minor FROM accounts WHERE currency = currency_row.code;

        INSERT INTO transactions(transaction_type, currency, actor_id, reason)
        VALUES ('OPENING_BALANCE', currency_row.code, 'migration:V4', 'Ledger cutover snapshot')
        RETURNING id INTO journal_id;

        INSERT INTO ledger_entries(transaction_id, line_number, account_id, currency, side, amount)
        SELECT journal_id, row_number() OVER (ORDER BY id)::INTEGER, id, currency,
               CASE WHEN (accounting_class = 'ASSET') = (balance > 0) THEN 'DEBIT' ELSE 'CREDIT' END,
               abs(balance::NUMERIC) / power(10::NUMERIC, currency_row.minor_unit)
        FROM accounts WHERE currency = currency_row.code AND balance <> 0;

        IF net_debit_minor <> 0 THEN
            -- A cast outside BIGINT range fails cutover instead of corrupting the offset.
            INSERT INTO accounts(account_number, account_type, accounting_class, currency, balance)
            VALUES ('SYS-OPEN-' || currency_row.code, 'SYSTEM', 'EQUITY', currency_row.code, net_debit_minor::BIGINT)
            RETURNING id INTO equity_id;

            INSERT INTO ledger_entries(transaction_id, line_number, account_id, currency, side, amount)
            SELECT journal_id, max(line_number) + 1, equity_id, currency_row.code,
                   CASE WHEN net_debit_minor > 0 THEN 'CREDIT' ELSE 'DEBIT' END,
                   abs(net_debit_minor) / power(10::NUMERIC, currency_row.minor_unit)
            FROM ledger_entries WHERE transaction_id = journal_id;
        END IF;
    END LOOP;

    IF EXISTS (
        SELECT 1 FROM accounts a JOIN currencies c ON c.code = a.currency
        LEFT JOIN ledger_entries e ON e.account_id = a.id
        GROUP BY a.id, c.minor_unit
        HAVING a.balance::NUMERIC <> coalesce(sum(
            CASE WHEN (a.accounting_class = 'ASSET') = (e.side = 'DEBIT') THEN e.amount ELSE -e.amount END
        ), 0) * power(10::NUMERIC, c.minor_unit)
    ) THEN
        RAISE EXCEPTION 'Ledger opening balances do not reconcile; cutover aborted';
    END IF;
END;
$$;

-- Opening journals are only available inside the controlled migration above.
CREATE FUNCTION ledger_reject_opening_posting() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'Opening balances are restricted to ledger cutover';
END;
$$;
CREATE TRIGGER trg_transactions_no_new_opening BEFORE INSERT ON transactions
FOR EACH ROW WHEN (NEW.transaction_type = 'OPENING_BALANCE')
EXECUTE FUNCTION ledger_reject_opening_posting();
