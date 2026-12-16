CREATE OR REPLACE FUNCTION ddl_utils_lib.lock_foreign_key_tables(
    i_schema_name ddl_utils.non_null_text,
    i_table_name ddl_utils.non_null_text,
    i_lock_mode ddl_utils.non_null_text,
    i_ddl_lock_timeout ddl_utils.non_negative_integer,
    i_sleep_time ddl_utils.non_negative_integer,
    i_statement_duration ddl_utils.non_negative_integer,
    i_referenced_schema_name ddl_utils.non_null_text,
    i_referenced_table_name ddl_utils.non_null_text,
    i_referenced_lock_mode ddl_utils.non_null_text,
    i_referenced_ddl_lock_timeout ddl_utils.non_negative_integer,
    i_referenced_sleep_time ddl_utils.non_negative_integer,
    i_referenced_statement_duration ddl_utils.non_negative_integer
)
    RETURNS void
    LANGUAGE plpgsql
    SECURITY INVOKER
AS
$$
DECLARE
    l_source_oid        oid;
    l_referenced_oid    oid;
    l_source_name       text;
    l_referenced_name   text;
    l_self_mode         text;
    l_first_name        text;
    l_first_mode        text;
    l_first_timeout     integer;
    l_second_name       text;
    l_second_mode       text;
    l_second_timeout    integer;
    l_combined_sleep    integer;
    l_combined_duration integer;
    l_pair_statement    text;
BEGIN
    -- PostgreSQL truncates an identifier to NAMEDATALEN - 1 bytes with only a
    -- NOTICE, so an over-long name could resolve to a different relation. Every
    -- name is checked before the OID lookup and the LOCK TABLE statement.
    PERFORM ddl_utils_lib.assert_identifier_length(
            i_value => i_schema_name,
            i_context => 'ddl_utils_lib.lock_foreign_key_tables',
            i_argument => 'i_schema_name');
    PERFORM ddl_utils_lib.assert_identifier_length(
            i_value => i_table_name,
            i_context => 'ddl_utils_lib.lock_foreign_key_tables',
            i_argument => 'i_table_name');
    PERFORM ddl_utils_lib.assert_identifier_length(
            i_value => i_referenced_schema_name,
            i_context => 'ddl_utils_lib.lock_foreign_key_tables',
            i_argument => 'i_referenced_schema_name');
    PERFORM ddl_utils_lib.assert_identifier_length(
            i_value => i_referenced_table_name,
            i_context => 'ddl_utils_lib.lock_foreign_key_tables',
            i_argument => 'i_referenced_table_name');

    -- The modes are SQL keyword sequences, not identifiers, so they cannot be
    -- quoted. Accept only the modes this helper uses: ADD FOREIGN KEY takes
    -- SHARE ROW EXCLUSIVE on both tables, VALIDATE CONSTRAINT takes SHARE
    -- UPDATE EXCLUSIVE on the source and ROW SHARE on the referenced table
    -- (PostgreSQL itself takes only ROW SHARE there, which does not block DML),
    -- and DROP CONSTRAINT on a foreign key takes ACCESS EXCLUSIVE on both.
    PERFORM ddl_utils_lib.assert_allowed_keyword(
            i_value => i_lock_mode,
            i_allowed => ARRAY ['row share', 'share update exclusive',
                'share row exclusive', 'access exclusive'],
            i_context => 'ddl_utils_lib.lock_foreign_key_tables: i_lock_mode');
    PERFORM ddl_utils_lib.assert_allowed_keyword(
            i_value => i_referenced_lock_mode,
            i_allowed => ARRAY ['row share', 'share update exclusive',
                'share row exclusive', 'access exclusive'],
            i_context => 'ddl_utils_lib.lock_foreign_key_tables: i_referenced_lock_mode');

    l_source_name := pg_catalog.format('%I.%I', i_schema_name, i_table_name);
    l_referenced_name := pg_catalog.format('%I.%I',
                                           i_referenced_schema_name,
                                           i_referenced_table_name);

    -- Resolve the OIDs only to choose a deterministic lock order. A missing
    -- relation leaves its OID NULL; LOCK TABLE then reports PostgreSQL's own
    -- error (3F000 for a missing schema, 42P01 for a missing table), so the
    -- pre-lock does not change the error a direct ALTER TABLE would raise.
    l_source_oid := pg_catalog.to_regclass(l_source_name)::oid;
    l_referenced_oid := pg_catalog.to_regclass(l_referenced_name)::oid;

    IF l_source_oid IS NOT NULL AND l_source_oid = l_referenced_oid THEN
        -- A self-referencing key locks its one table once. If the two requested
        -- modes differ (add, validate or drop), take the stronger mode:
        -- ACCESS EXCLUSIVE beats SHARE ROW EXCLUSIVE, which beats SHARE UPDATE
        -- EXCLUSIVE, which beats ROW SHARE. The source settings are used
        -- because both sides are the same table.
        l_self_mode := CASE
                           WHEN pg_catalog.lower(i_lock_mode) = 'access exclusive'
                               OR pg_catalog.lower(i_referenced_lock_mode) = 'access exclusive'
                               THEN 'ACCESS EXCLUSIVE'
                           WHEN pg_catalog.lower(i_lock_mode) = 'share row exclusive'
                               OR pg_catalog.lower(i_referenced_lock_mode) = 'share row exclusive'
                               THEN 'SHARE ROW EXCLUSIVE'
                           WHEN pg_catalog.lower(i_lock_mode) = 'share update exclusive'
                               OR pg_catalog.lower(i_referenced_lock_mode) = 'share update exclusive'
                               THEN 'SHARE UPDATE EXCLUSIVE'
                           ELSE 'ROW SHARE'
            END;

        PERFORM ddl_utils_lib.execute_with_lock_retry(
                i_statement => pg_catalog.format('LOCK TABLE %s IN %s MODE',
                                                 l_source_name,
                                                 l_self_mode),
                i_context => pg_catalog.format(
                        'ddl_utils_lib.lock_foreign_key_tables: could not acquire %s on %s',
                        l_self_mode, l_source_name),
                i_ddl_lock_timeout => i_ddl_lock_timeout,
                i_sleep_time => i_sleep_time,
                i_statement_duration => i_statement_duration
                );
        RETURN;
    END IF;

    -- Lock in OID order so reciprocal operations cannot deadlock on the two
    -- tables. Call this before either table is locked by the caller; the order
    -- only prevents deadlocks when both locks are taken here. If either OID is
    -- unknown (a missing relation), fall back to the quoted names; every
    -- session computes the same order.
    IF (l_source_oid IS NOT NULL AND l_referenced_oid IS NOT NULL
        AND l_source_oid < l_referenced_oid)
        OR ((l_source_oid IS NULL OR l_referenced_oid IS NULL)
            AND l_source_name <= l_referenced_name) THEN
        l_first_name := l_source_name;
        l_first_mode := pg_catalog.upper(i_lock_mode);
        l_first_timeout := i_ddl_lock_timeout;
        l_second_name := l_referenced_name;
        l_second_mode := pg_catalog.upper(i_referenced_lock_mode);
        l_second_timeout := i_referenced_ddl_lock_timeout;
    ELSE
        l_first_name := l_referenced_name;
        l_first_mode := pg_catalog.upper(i_referenced_lock_mode);
        l_first_timeout := i_referenced_ddl_lock_timeout;
        l_second_name := l_source_name;
        l_second_mode := pg_catalog.upper(i_lock_mode);
        l_second_timeout := i_ddl_lock_timeout;
    END IF;

    -- Both LOCK TABLEs run in one execute_with_lock_retry attempt, inside its
    -- exception subtransaction. Setting lock_timeout per table just before its
    -- own LOCK keeps each table's timeout; the runner's lock_timeout is
    -- replaced by the first SET LOCAL before any lock is requested, so
    -- i_ddl_lock_timeout here is only the runner's initial contract value and
    -- never bounds a wait. A timeout on the second LOCK rolls the whole attempt
    -- back and releases the first lock before the sleep: the already-locked
    -- table does not stay blocked for the other table's full retry budget. The
    -- attempt is charged against the stricter (smaller) of the two retry
    -- budgets and sleeps, so neither table's settings are exceeded and the
    -- tighter table's deadline is honoured.
    l_combined_sleep := LEAST(i_sleep_time, i_referenced_sleep_time);
    l_combined_duration := LEAST(i_statement_duration, i_referenced_statement_duration);

    l_pair_statement := pg_catalog.format(
            'SET LOCAL lock_timeout = %L; LOCK TABLE %s IN %s MODE; '
                'SET LOCAL lock_timeout = %L; LOCK TABLE %s IN %s MODE',
            pg_catalog.format('%sms', l_first_timeout),
            l_first_name,
            l_first_mode,
            pg_catalog.format('%sms', l_second_timeout),
            l_second_name,
            l_second_mode
                        );

    PERFORM ddl_utils_lib.execute_with_lock_retry(
            i_statement => l_pair_statement,
            i_context => pg_catalog.format(
                    'ddl_utils_lib.lock_foreign_key_tables: could not acquire locks on %s and %s',
                    l_source_name, l_referenced_name),
            i_ddl_lock_timeout => i_ddl_lock_timeout,
            i_sleep_time => l_combined_sleep,
            i_statement_duration => l_combined_duration
            );
END;
$$;

COMMENT ON FUNCTION ddl_utils_lib.lock_foreign_key_tables IS
    'Pre-locks the referencing and referenced tables of a foreign key with each '
        'table''s own lock_timeout and retry settings, in OID order so reciprocal '
        'calls cannot deadlock. Both table locks are taken atomically inside one '
        'retry attempt: a timeout on the second lock releases the first before the '
        'sleep, and the attempts use the stricter (smallest) retry budget and '
        'sleep from the two tables. ADD FOREIGN KEY uses SHARE ROW EXCLUSIVE on '
        'both; VALIDATE CONSTRAINT uses SHARE UPDATE EXCLUSIVE on the source and '
        'ROW SHARE on the referenced table; dropping a foreign key uses ACCESS '
        'EXCLUSIVE on both. A self-referencing key locks once.';
