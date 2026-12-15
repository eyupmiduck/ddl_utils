CREATE OR REPLACE FUNCTION ddl_utils.drop_constraint(
    i_schema_name ddl_utils.non_null_text,
    i_table_name ddl_utils.non_null_text,
    i_constraint_name ddl_utils.non_null_text
)
    RETURNS void
    LANGUAGE plpgsql
    SECURITY INVOKER
AS
$$
DECLARE
    l_settings            ddl_utils.lock_settings;
    l_referenced_settings ddl_utils.lock_settings;
    l_referenced_schema   text;
    l_referenced_table    text;
BEGIN
    -- Lock-aware wrapper: resolves the settings for the table and delegates to
    -- the generic helper. When the target is a foreign key, also resolve the
    -- referenced table's settings and pre-lock both tables in ACCESS EXCLUSIVE
    -- (which dropping an FK takes on both sides) before the ALTER.
    l_settings := ddl_utils_lib.table_lock_settings(
            i_schema_name => i_schema_name,
            i_table_name => i_table_name);

    IF pg_catalog.octet_length(i_schema_name) <= 63
        AND pg_catalog.octet_length(i_table_name) <= 63
        AND pg_catalog.octet_length(i_constraint_name) <= 63 THEN
        SELECT rn.nspname::text, rc.relname::text
        INTO l_referenced_schema, l_referenced_table
        FROM pg_catalog.pg_constraint AS c
                 JOIN pg_catalog.pg_class AS sc ON sc.oid = c.conrelid
                 JOIN pg_catalog.pg_namespace AS sn ON sn.oid = sc.relnamespace
                 JOIN pg_catalog.pg_class AS rc ON rc.oid = c.confrelid
                 JOIN pg_catalog.pg_namespace AS rn ON rn.oid = rc.relnamespace
        WHERE sn.nspname = i_schema_name
          AND sc.relname = i_table_name
          AND c.conname = i_constraint_name
          AND c.contype = 'f'
          AND c.confrelid <> c.conrelid;

        IF FOUND THEN
            l_referenced_settings := ddl_utils_lib.table_lock_settings(
                    i_schema_name => l_referenced_schema,
                    i_table_name => l_referenced_table);
            PERFORM ddl_utils_lib.lock_foreign_key_tables(
                    i_schema_name => i_schema_name,
                    i_table_name => i_table_name,
                    i_lock_mode => 'access exclusive',
                    i_ddl_lock_timeout => l_settings.ddl_lock_timeout,
                    i_sleep_time => l_settings.sleep_time,
                    i_statement_duration => l_settings.statement_duration,
                    i_referenced_schema_name => l_referenced_schema,
                    i_referenced_table_name => l_referenced_table,
                    i_referenced_lock_mode => 'access exclusive',
                    i_referenced_ddl_lock_timeout => l_referenced_settings.ddl_lock_timeout,
                    i_referenced_sleep_time => l_referenced_settings.sleep_time,
                    i_referenced_statement_duration => l_referenced_settings.statement_duration
                    );
        END IF;
    END IF;

    PERFORM ddl_utils_lib.drop_constraint(
            i_schema_name => i_schema_name,
            i_table_name => i_table_name,
            i_constraint_name => i_constraint_name,
            i_ddl_lock_timeout => l_settings.ddl_lock_timeout,
            i_sleep_time => l_settings.sleep_time,
            i_statement_duration => l_settings.statement_duration
            );
END;
$$;

COMMENT ON FUNCTION ddl_utils.drop_constraint IS
    'Lock-aware wrapper: drops a constraint; for a foreign key, pre-locks both '
        'tables in ACCESS EXCLUSIVE with each table''s own settings.';
