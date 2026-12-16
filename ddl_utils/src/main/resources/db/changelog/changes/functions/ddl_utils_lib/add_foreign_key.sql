CREATE OR REPLACE FUNCTION ddl_utils_lib.add_foreign_key(
    i_schema_name ddl_utils.non_null_text,
    i_table_name ddl_utils.non_null_text,
    i_constraint_name ddl_utils.non_null_text,
    i_column_names ddl_utils.non_empty_non_null_text_array,
    i_referenced_schema_name ddl_utils.non_null_text,
    i_referenced_table_name ddl_utils.non_null_text,
    i_referenced_column_names ddl_utils.non_empty_non_null_text_array,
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
    l_columns            text;
    l_referenced_columns text;
    l_source_relation    regclass;
    l_relkind            text;
BEGIN
    -- PostgreSQL truncates an identifier to NAMEDATALEN - 1 bytes with only a
    -- NOTICE, so an over-long constraint name would be added under a truncated
    -- name and a later validate/drop by the requested name would fail.
    IF pg_catalog.octet_length(i_constraint_name) > 63 THEN
        RAISE EXCEPTION
            'ddl_utils_lib.add_foreign_key: the constraint name must be at most 63 bytes'
            USING ERRCODE = '22023';
    END IF;

    -- The referenced schema and table are emitted with %I in the fragment, not
    -- routed through alter_table's own guard; the source names are checked here
    -- too so the early partitioned-table probe below cannot see a truncated
    -- relation.
    PERFORM ddl_utils_lib.assert_identifier_length(
            i_value => i_schema_name,
            i_context => 'ddl_utils_lib.add_foreign_key',
            i_argument => 'i_schema_name');
    PERFORM ddl_utils_lib.assert_identifier_length(
            i_value => i_table_name,
            i_context => 'ddl_utils_lib.add_foreign_key',
            i_argument => 'i_table_name');
    PERFORM ddl_utils_lib.assert_identifier_length(
            i_value => i_referenced_schema_name,
            i_context => 'ddl_utils_lib.add_foreign_key',
            i_argument => 'i_referenced_schema_name');
    PERFORM ddl_utils_lib.assert_identifier_length(
            i_value => i_referenced_table_name,
            i_context => 'ddl_utils_lib.add_foreign_key',
            i_argument => 'i_referenced_table_name');

    -- PostgreSQL supports NOT VALID foreign keys on a partitioned source only
    -- from version 18. Fail up front with 0A000 instead of a raw server error
    -- after taking table locks on 17 and earlier.
    IF pg_catalog.current_setting('server_version_num')::integer < 180000 THEN
        l_source_relation := pg_catalog.to_regclass(
                pg_catalog.format('%I.%I', i_schema_name, i_table_name));
        IF l_source_relation IS NOT NULL THEN
            SELECT c.relkind::text
            INTO l_relkind
            FROM pg_catalog.pg_class AS c
            WHERE c.oid = l_source_relation;
            IF l_relkind = 'p' THEN
                RAISE EXCEPTION
                    'ddl_utils_lib.add_foreign_key: cannot add a NOT VALID foreign key to partitioned table %.% before PostgreSQL 18',
                    i_schema_name, i_table_name
                    USING ERRCODE = '0A000';
            END IF;
        END IF;
    END IF;

    PERFORM ddl_utils_lib.assert_equal_cardinality(
            i_a => i_column_names,
            i_b => i_referenced_column_names,
            i_context => 'ddl_utils_lib.add_foreign_key: column lists');

    -- The array domains allow blank elements and a non-1 lower bound;
    -- assert_non_blank_elements rejects both before the identifier lists.
    PERFORM ddl_utils_lib.assert_non_blank_elements(
            i_values => i_column_names,
            i_context => 'ddl_utils_lib.add_foreign_key',
            i_label => 'column name');
    PERFORM ddl_utils_lib.assert_non_blank_elements(
            i_values => i_referenced_column_names,
            i_context => 'ddl_utils_lib.add_foreign_key',
            i_label => 'referenced column name');

    -- PostgreSQL requires a foreign key's column lists to name distinct
    -- columns. Reject a repeat here, where the routine can be named, rather
    -- than letting ADD CONSTRAINT fail with a generic duplicate-column error;
    -- ddl_utils.ensure_foreign_key raises the same 22023.
    IF pg_catalog.cardinality(i_column_names) <> (SELECT pg_catalog.count(DISTINCT name)
                                                  FROM pg_catalog.unnest(i_column_names) AS t(name))
        OR pg_catalog.cardinality(i_referenced_column_names) <>
           (SELECT pg_catalog.count(DISTINCT name)
            FROM pg_catalog.unnest(i_referenced_column_names) AS t(name)) THEN
        RAISE EXCEPTION 'ddl_utils_lib.add_foreign_key: column lists must not contain duplicates'
            USING ERRCODE = '22023';
    END IF;

    l_columns := ddl_utils_lib.quote_identifiers(i_values => i_column_names);
    l_referenced_columns := ddl_utils_lib.quote_identifiers(
            i_values => i_referenced_column_names);

    -- ADD FOREIGN KEY takes SHARE ROW EXCLUSIVE on both tables. Pre-lock both in
    -- a deterministic order so reciprocal keys cannot deadlock and so the lock
    -- is acquired before the ALTER builds its statement. This helper has one
    -- settings set, so it applies the same settings to both tables; the
    -- ddl_utils.add_foreign_key wrapper resolves each table's own settings and
    -- may already hold both locks, making this call a no-op for direct callers
    -- that went through the wrapper.
    PERFORM ddl_utils_lib.lock_foreign_key_tables(
            i_schema_name => i_schema_name,
            i_table_name => i_table_name,
            i_lock_mode => 'share row exclusive',
            i_ddl_lock_timeout => i_ddl_lock_timeout,
            i_sleep_time => i_sleep_time,
            i_statement_duration => i_statement_duration,
            i_referenced_schema_name => i_referenced_schema_name,
            i_referenced_table_name => i_referenced_table_name,
            i_referenced_lock_mode => 'share row exclusive',
            i_referenced_ddl_lock_timeout => i_ddl_lock_timeout,
            i_referenced_sleep_time => i_sleep_time,
            i_referenced_statement_duration => i_statement_duration
            );

    -- NOT VALID makes the constraint metadata-only (no scan of either table);
    -- call validate_constraint separately to enforce it.
    PERFORM ddl_utils_lib.alter_table(
            i_schema_name => i_schema_name,
            i_table_name => i_table_name,
            i_alter_table_fragment => pg_catalog.format(
                    'ADD CONSTRAINT %I FOREIGN KEY (%s) REFERENCES %I.%I (%s) NOT VALID',
                    i_constraint_name,
                    l_columns,
                    i_referenced_schema_name,
                    i_referenced_table_name,
                    l_referenced_columns
                                      ),
            i_ddl_lock_timeout => i_ddl_lock_timeout,
            i_sleep_time => i_sleep_time,
            i_statement_duration => i_statement_duration
            );
END;
$$;

COMMENT ON FUNCTION ddl_utils_lib.add_foreign_key IS
    'Adds a foreign key as NOT VALID, taking the lock settings explicitly. '
        'Pre-locks both tables in a deterministic order with the same settings '
        '(use ddl_utils.add_foreign_key for per-table settings). The constraint '
        'name must be at most 63 bytes.';
