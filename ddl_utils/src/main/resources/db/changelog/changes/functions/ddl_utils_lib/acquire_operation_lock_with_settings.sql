CREATE OR REPLACE FUNCTION ddl_utils_lib.acquire_operation_lock_with_settings(
    i_context ddl_utils.non_null_text,
    i_keys ddl_utils.non_empty_non_null_text_array,
    i_statement_duration ddl_utils.non_negative_integer
)
    RETURNS void
    LANGUAGE plpgsql
    VOLATILE
    SECURITY INVOKER
AS
$$
DECLARE
    l_key                   bigint;
    l_started_at            timestamptz;
    l_previous_lock_timeout text;
    l_elapsed_ms            integer;
BEGIN
    -- Bound the blocking advisory-lock wait by the caller's retry budget: set
    -- lock_timeout to the remaining budget around pg_advisory_xact_lock, so a
    -- held key or cycle fails closed with 55P03 instead of waiting forever
    -- while the blocked attempt still appears in pg_locks. A budget of 0 makes
    -- one non-blocking attempt instead of an unbounded wait.
    l_key := ddl_utils_lib.operation_lock_key(i_context, i_keys);
    l_started_at := pg_catalog.clock_timestamp();

    IF i_statement_duration = 0 THEN
        IF pg_catalog.pg_try_advisory_xact_lock(l_key) THEN
            RETURN;
        END IF;
        RAISE EXCEPTION
            '% after 1 attempt(s) in 0 ms (retry budget 0 ms): could not acquire the advisory operation lock',
            i_context
            USING ERRCODE = '55P03';
    END IF;

    l_previous_lock_timeout := pg_catalog.current_setting('lock_timeout');
    PERFORM pg_catalog.set_config(
            'lock_timeout',
            pg_catalog.format('%sms', i_statement_duration),
            true
            );
    BEGIN
        PERFORM pg_catalog.pg_advisory_xact_lock(l_key);
        PERFORM pg_catalog.set_config('lock_timeout', l_previous_lock_timeout, true);
        RETURN;
    EXCEPTION
        WHEN lock_not_available THEN
            l_elapsed_ms := pg_catalog.round(
                    pg_catalog.date_part('epoch',
                                         pg_catalog.clock_timestamp() - l_started_at) * 1000)::integer;
            RAISE EXCEPTION
                '% after 1 attempt(s) in % ms (retry budget % ms): could not acquire the advisory operation lock',
                i_context,
                l_elapsed_ms,
                i_statement_duration
                USING ERRCODE = '55P03';
    END;
END;
$$;

COMMENT ON FUNCTION ddl_utils_lib.acquire_operation_lock_with_settings IS
    'Takes the transaction-scoped advisory lock for operation_lock_key(i_context, '
        'i_keys), bounding the blocking wait with the caller''s retry budget '
        '(i_statement_duration) and raising 55P03 on exhaustion (a zero budget '
        'makes one non-blocking attempt). Blocked attempts remain visible in '
        'pg_locks; the lock is released by COMMIT or rollback.';
