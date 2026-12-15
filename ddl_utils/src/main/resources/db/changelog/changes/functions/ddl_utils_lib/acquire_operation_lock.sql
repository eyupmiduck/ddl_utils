CREATE OR REPLACE FUNCTION ddl_utils_lib.acquire_operation_lock(
    i_context ddl_utils.non_null_text,
    i_keys ddl_utils.non_empty_non_null_text_array
)
    RETURNS void
    LANGUAGE plpgsql
    VOLATILE
    SECURITY INVOKER
AS
$$
DECLARE
    l_statement_duration integer;
BEGIN
    -- Backwards-compatible two-argument entry point: use the database-level
    -- lock settings as the advisory wait bound, falling back to the documented
    -- seeded default if the singleton row is missing. Callers with table
    -- settings should call acquire_operation_lock_with_settings directly.
    SELECT dls.statement_duration
    INTO l_statement_duration
    FROM ddl_utils.database_lock_settings AS dls
    WHERE dls.id = 1;

    IF NOT FOUND THEN
        l_statement_duration := 30000;
    END IF;

    PERFORM ddl_utils_lib.acquire_operation_lock_with_settings(
            i_context => i_context,
            i_keys => i_keys,
            i_statement_duration => l_statement_duration
            );
END;
$$;

COMMENT ON FUNCTION ddl_utils_lib.acquire_operation_lock(
    ddl_utils.non_null_text,
    ddl_utils.non_empty_non_null_text_array
    ) IS
    'Takes the transaction-scoped advisory lock for operation_lock_key(i_context, '
        'i_keys), bounding the wait with the database-level statement_duration '
        '(or the seeded 30000 ms default when the singleton row is missing); '
        'released by COMMIT and re-taken per step.';
