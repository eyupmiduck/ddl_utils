CREATE OR REPLACE FUNCTION ddl_utils_lib.drop_expression(
    i_schema_name ddl_utils.non_null_text,
    i_table_name ddl_utils.non_null_text,
    i_column_name ddl_utils.non_null_text,
    i_ddl_lock_timeout ddl_utils.non_negative_integer,
    i_sleep_time ddl_utils.non_negative_integer,
    i_statement_duration ddl_utils.non_negative_integer
)
    RETURNS void
    LANGUAGE plpgsql
    SECURITY INVOKER
AS
$$
BEGIN
    -- PostgreSQL truncates an over-long identifier with only a NOTICE, so the
    -- emitted column name could silently differ from the requested one.
    PERFORM ddl_utils_lib.assert_identifier_length(
            i_value => i_column_name,
            i_context => 'ddl_utils_lib.drop_expression',
            i_argument => 'i_column_name');

    -- PostgreSQL 18+ defaults GENERATED ALWAYS AS (expr) to a virtual column
    -- (attgenerated = 'v'), for which DROP EXPRESSION raises 0A000. Pre-check so
    -- the documented error is a controlled 0A000 with this helper's context;
    -- on older releases no column has attgenerated = 'v'.
    IF pg_catalog.octet_length(i_schema_name) <= 63
        AND pg_catalog.octet_length(i_table_name) <= 63 THEN
        IF EXISTS (SELECT 1
                   FROM pg_catalog.pg_attribute AS a
                   WHERE a.attrelid = pg_catalog.to_regclass(
                                   pg_catalog.format('%I.%I', i_schema_name, i_table_name))
                     AND a.attname = i_column_name
                     AND a.attnum > 0
                     AND NOT a.attisdropped
                     AND a.attgenerated = 'v') THEN
            RAISE EXCEPTION
                'ddl_utils_lib.drop_expression: column % of %.% is virtual; DROP EXPRESSION is not supported for virtual generated columns',
                i_column_name, i_schema_name, i_table_name
                USING ERRCODE = '0A000';
        END IF;
    END IF;

    -- Turns a generated column into a plain base column. Metadata-only, but the
    -- ALTER TABLE still takes ACCESS EXCLUSIVE, so it uses the lock/retry loop.
    -- A column that is not a stored generated column raises 55000, a missing
    -- column 42703, and a PostgreSQL 18+ virtual generated column 0A000;
    -- alter_table only retries lock_not_available, so none is retried.
    PERFORM ddl_utils_lib.alter_table(
            i_schema_name => i_schema_name,
            i_table_name => i_table_name,
            i_alter_table_fragment => pg_catalog.format('ALTER COLUMN %I DROP EXPRESSION',
                                                        i_column_name),
            i_ddl_lock_timeout => i_ddl_lock_timeout,
            i_sleep_time => i_sleep_time,
            i_statement_duration => i_statement_duration
            );
END;
$$;

COMMENT ON FUNCTION ddl_utils_lib.drop_expression IS
    'Drops a generated column expression, taking the lock settings explicitly. '
        'Metadata-only, but ALTER TABLE still takes ACCESS EXCLUSIVE. A '
        'PostgreSQL 18+ virtual generated column is rejected with 0A000.';
