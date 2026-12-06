CREATE FUNCTION ledger_lock_and_find_posting_receipt(
    p_actor_id TEXT, p_key TEXT, p_lock_key BIGINT, p_lock_timeout TEXT
) RETURNS TABLE (transaction_id UUID, request_fingerprint VARCHAR)
LANGUAGE plpgsql VOLATILE AS $$
BEGIN
    PERFORM set_config('lock_timeout', p_lock_timeout, true);
    PERFORM pg_advisory_xact_lock(p_lock_key);

    -- Under READ COMMITTED, this separate statement takes a fresh snapshot after any lock wait.
    RETURN QUERY
        SELECT receipt.transaction_id, receipt.request_fingerprint
        FROM idempotency_records receipt
        WHERE receipt.caller_id = p_actor_id AND receipt.operation = 'POSTING'
          AND receipt.idempotency_key = p_key;
END;
$$;

CREATE FUNCTION ledger_persist_posting(
    p_journal_id UUID, p_currency TEXT, p_actor_id TEXT, p_reason TEXT,
    p_key TEXT, p_fingerprint TEXT, p_created_at TIMESTAMPTZ,
    p_account_ids UUID[], p_account_versions BIGINT[], p_balances BIGINT[],
    p_entry_account_ids UUID[], p_entry_sides TEXT[], p_entry_amounts NUMERIC[]
) RETURNS TIMESTAMPTZ
LANGUAGE plpgsql VOLATILE AS $$
DECLARE
    persisted_created_at TIMESTAMPTZ;
    updated_accounts BIGINT;
BEGIN
    -- Keep these as ordered statements so ledger triggers can read the earlier writes.
    INSERT INTO transactions(id, transaction_type, currency, actor_id, reason, created_at)
    VALUES (p_journal_id, 'POSTING', p_currency, p_actor_id, p_reason, p_created_at)
    RETURNING created_at INTO persisted_created_at;

    UPDATE accounts AS account
    SET balance = changes.balance, version = account.version + 1, updated_at = p_created_at
    FROM unnest(p_account_ids, p_account_versions, p_balances) AS changes(id, version, balance)
    WHERE account.id = changes.id AND account.version = changes.version;

    GET DIAGNOSTICS updated_accounts = ROW_COUNT;
    IF updated_accounts <> cardinality(p_account_ids) THEN
        RAISE EXCEPTION USING ERRCODE = '40001', MESSAGE = 'Account changed while posting ledger';
    END IF;

    INSERT INTO ledger_entries(transaction_id, line_number, account_id, currency, side, amount, created_at)
    SELECT p_journal_id, line_number, account_id, p_currency, side, amount, p_created_at
    FROM unnest(p_entry_account_ids, p_entry_sides, p_entry_amounts) WITH ORDINALITY
        AS entry(account_id, side, amount, line_number)
    ORDER BY line_number;

    INSERT INTO idempotency_records(caller_id, operation, idempotency_key, request_fingerprint, transaction_id, created_at)
    VALUES (p_actor_id, 'POSTING', p_key, p_fingerprint, p_journal_id, p_created_at);

    RETURN persisted_created_at;
END;
$$;
