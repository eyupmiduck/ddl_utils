CREATE OR REPLACE FUNCTION ddl_utils_lib.drop_constraint(
    i_schema_name ddl_utils.non_null_text,
    i_table_name ddl_utils.non_null_text,
    i_constraint_name ddl_utils.non_null_text,
    i_ddl_lock_timeout ddl_utils.non_negative_integer,
    i_sleep_time ddl_utils.non_negative_integer,
    i_statement_duration ddl_utils.non_negative_integer
)
    RETURNS void
    LANGUAGE plpgsql
    SECURITY INVOKER
AS
$$
DECLARE
    l_relation          regclass;
    l_referenced_oid    oid;
    l_referenced_schema text;
    l_referenced_table  text;
    l_tables_prelocked  boolean;
BEGIN
    -- PostgreSQL truncates an over-long identifier with only a NOTICE, so the
    -- emitted constraint name could silently differ from the requested one.
    PERFORM ddl_utils_lib.assert_identifier_length(
            i_value => i_constraint_name,
            i_context => 'ddl_utils_lib.drop_constraint',
            i_argument => 'i_constraint_name');

    -- Dropping a foreign key takes ACCESS EXCLUSIVE on the referenced table in
    -- addition to the altered table. When this helper is called directly (with
    -- one settings set), pre-lock both tables atomically so the referenced
    -- table's wait is bounded too; ddl_utils.drop_constraint resolves each
    -- table's own settings and pre-locks them before delegating. Skip the
    -- second pre-lock when this transaction already holds ACCESS EXCLUSIVE on
    -- both tables (as the wrapper does).
    IF pg_catalog.octet_length(i_schema_name) <= 63
        AND pg_catalog.octet_length(i_table_name) <= 63 THEN
        l_relation := pg_catalog.to_regclass(
                pg_catalog.format('%I.%I', i_schema_name, i_table_name));
        IF l_relation IS NOT NULL THEN
            -- PostgreSQL 18+ catalogues NOT NULL constraints as pg_constraint
            -- rows (contype 'n'); the generic DROP CONSTRAINT would silently make
            -- the column nullable. Point the caller at drop_not_null instead.
            IF EXISTS (SELECT 1
                       FROM pg_catalog.pg_constraint AS c
                       WHERE c.conrelid = l_relation
                         AND c.conname = i_constraint_name
                         AND c.contype = 'n') THEN
                RAISE EXCEPTION
                    'ddl_utils_lib.drop_constraint: constraint % on %.% is a NOT NULL constraint; use ddl_utils.drop_not_null instead',
                    i_constraint_name, i_schema_name, i_table_name
                    USING ERRCODE = '0A000';
            END IF;

            SELECT rc.oid, rn.nspname::text, rc.relname::text
            INTO l_referenced_oid, l_referenced_schema, l_referenced_table
            FROM pg_catalog.pg_constraint AS c
                     JOIN pg_catalog.pg_class AS rc ON rc.oid = c.confrelid
                     JOIN pg_catalog.pg_namespace AS rn ON rn.oid = rc.relnamespace
            WHERE c.conrelid = l_relation
              AND c.conname = i_constraint_name
              AND c.contype = 'f'
              AND c.confrelid <> c.conrelid;

            IF FOUND THEN
                l_tables_prelocked := (SELECT count(DISTINCT l.relation) = 2
                                       FROM pg_catalog.pg_locks AS l
                                       WHERE l.pid = pg_catalog.pg_backend_pid()
                                         AND l.locktype = 'relation'
                                         AND l.granted
                                         AND l.mode = 'AccessExclusiveLock'
                                         AND l.relation IN (l_relation::oid, l_referenced_oid));
                IF NOT l_tables_prelocked THEN
                    PERFORM ddl_utils_lib.lock_foreign_key_tables(
                            i_schema_name => i_schema_name,
                            i_table_name => i_table_name,
                            i_lock_mode => 'access exclusive',
                            i_ddl_lock_timeout => i_ddl_lock_timeout,
                            i_sleep_time => i_sleep_time,
                            i_statement_duration => i_statement_duration,
                            i_referenced_schema_name => l_referenced_schema,
                            i_referenced_table_name => l_referenced_table,
                            i_referenced_lock_mode => 'access exclusive',
                            i_referenced_ddl_lock_timeout => i_ddl_lock_timeout,
                            i_referenced_sleep_time => i_sleep_time,
                            i_referenced_statement_duration => i_statement_duration
                            );
                END IF;
            END IF;
        END IF;
    END IF;

    -- Metadata-only. IF EXISTS is deliberately not used so a wrong name fails
    -- fast rather than silently doing nothing. RESTRICT (the default) makes
    -- dropping a primary key or unique constraint that a foreign key references
    -- fail with 2BP01; there is no CASCADE option.
    PERFORM ddl_utils_lib.alter_table(
            i_schema_name => i_schema_name,
            i_table_name => i_table_name,
            i_alter_table_fragment => pg_catalog.format('DROP CONSTRAINT %I', i_constraint_name),
            i_ddl_lock_timeout => i_ddl_lock_timeout,
            i_sleep_time => i_sleep_time,
            i_statement_duration => i_statement_duration
            );
END;
$$;

COMMENT ON FUNCTION ddl_utils_lib.drop_constraint IS
    'Drops a constraint, taking the lock settings explicitly. Emits RESTRICT '
        '(the default), so dropping a primary key or unique constraint that a '
        'foreign key references raises 2BP01; drop the dependent foreign keys '
        'first. There is no CASCADE option. Dropping a foreign key pre-locks '
        'both tables in ACCESS EXCLUSIVE with the same settings. On PostgreSQL '
        '18+, a not-null constraint (contype n) is rejected with 0A000 and '
        'callers are pointed to ddl_utils.drop_not_null.';
