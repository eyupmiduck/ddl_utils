CREATE OR REPLACE PROCEDURE ddl_utils.ensure_check_constraint(
    i_schema_name ddl_utils.non_null_text,
    i_table_name ddl_utils.non_null_text,
    i_constraint_name ddl_utils.non_null_text,
    i_check_expression ddl_utils.non_null_text
)
    LANGUAGE plpgsql
    SECURITY INVOKER
AS
$$
DECLARE
    l_settings       ddl_utils.lock_settings;
    l_relation       regclass;
    l_constraint_oid oid;
    l_convalidated   boolean;
BEGIN
    -- Fail immediately, before any lock or advisory lock, when called inside an
    -- explicit transaction block (2D000). In the supported autocommit CALL this
    -- is a harmless commit boundary for the implicit transaction.
    COMMIT;
    -- PostgreSQL truncates an identifier to NAMEDATALEN - 1 bytes with only a
    -- NOTICE. The catalog guards below compare conname with the untruncated
    -- argument, so an over-long name would be added under a truncated name,
    -- committed, and then fail to match on the validation/recovery path.
    IF pg_catalog.octet_length(i_constraint_name) > 63 THEN
        RAISE EXCEPTION
            'ddl_utils.ensure_check_constraint: the constraint name must be at most 63 bytes'
            USING ERRCODE = '22023';
    END IF;

    -- The resolver also casts to ddl_utils.identifier, but check here first so
    -- an over-long name names the offending argument instead of surfacing the
    -- domain's generic 23514.
    PERFORM ddl_utils_lib.assert_identifier_length(
            i_value => i_schema_name,
            i_context => 'ddl_utils.ensure_check_constraint',
            i_argument => 'i_schema_name');
    PERFORM ddl_utils_lib.assert_identifier_length(
            i_value => i_table_name,
            i_context => 'ddl_utils.ensure_check_constraint',
            i_argument => 'i_table_name');

    -- Read the lock settings once; they are reused across both steps.
    l_settings := ddl_utils_lib.table_lock_settings(
            i_schema_name => i_schema_name,
            i_table_name => i_table_name);

    l_relation := ddl_utils_lib.resolve_table_relation(
            i_schema_name => i_schema_name,
            i_table_name => i_table_name,
            i_context => 'ddl_utils.ensure_check_constraint',
            i_relation_label => 'table');

    -- A transaction-scoped advisory lock on this table serializes concurrent
    -- runs. The read-then-act guards are separated by COMMIT, so the lock is
    -- taken again before each step; it is released by that step's COMMIT and on
    -- error, so a failed run cannot leak it.
    PERFORM ddl_utils_lib.acquire_operation_lock_with_settings(
            i_context => 'ddl_utils.ensure_check_constraint',
            i_keys => ARRAY [pg_catalog.format('%I.%I', i_schema_name, i_table_name)],
            i_statement_duration => l_settings.statement_duration);

    -- A same-named constraint of another kind would make add_check_constraint
    -- fail with a generic duplicate-object error; name the conflict instead.
    -- This runs under the advisory lock so a constraint committed while the
    -- lock was being acquired is seen.
    IF ddl_utils_lib.constraint_of_other_kind_exists(
            i_relation => l_relation,
            i_constraint_name => i_constraint_name,
            i_contype => 'c') THEN
        RAISE EXCEPTION
            'ddl_utils.ensure_check_constraint: constraint % already exists on %.% as a different kind of constraint',
            i_constraint_name, i_schema_name, i_table_name
            USING ERRCODE = '42710';
    END IF;

    -- The name is the identity: a same-named CHECK is treated as the target and
    -- its expression is not re-checked. Unlike a foreign key, the definition
    -- cannot be compared exactly -- pg_get_constraintdef returns a normalized,
    -- version-dependent form of the expression -- so a same-named constraint
    -- with a different expression is not detected. Use a distinct name per
    -- expression.
    SELECT s.constraint_oid
    INTO l_constraint_oid
    FROM ddl_utils_lib.constraint_state(
                 i_relation => l_relation,
                 i_constraint_name => i_constraint_name,
                 i_contype => 'c') AS s;

    -- A NOT ENFORCED CHECK (PostgreSQL 18+) has the same contype but different
    -- semantics; treat it as a definition mismatch instead of attempting to
    -- validate it and surfacing a raw "cannot validate NOT ENFORCED constraint"
    -- error on every re-run. to_jsonb keeps this body valid on PostgreSQL 17,
    -- where conenforced does not exist.
    IF l_constraint_oid IS NOT NULL
        AND EXISTS (SELECT 1
                    FROM pg_catalog.pg_constraint AS c
                    WHERE c.oid = l_constraint_oid
                      AND NOT coalesce(
                              (pg_catalog.to_jsonb(c) ->> 'conenforced')::boolean,
                              true)) THEN
        RAISE EXCEPTION
            'ddl_utils.ensure_check_constraint: constraint % already exists on %.% with a different definition (NOT ENFORCED)',
            i_constraint_name, i_schema_name, i_table_name
            USING ERRCODE = '42710';
    END IF;

    -- Step 1: add the constraint as NOT VALID (instant; brief ACCESS
    -- EXCLUSIVE). Skipped when it already exists, which is how a re-run
    -- recovers after the add committed but validation did not.
    IF l_constraint_oid IS NULL THEN
        PERFORM ddl_utils_lib.add_check_constraint(
                i_schema_name => i_schema_name,
                i_table_name => i_table_name,
                i_constraint_name => i_constraint_name,
                i_check_expression => i_check_expression,
                i_ddl_lock_timeout => l_settings.ddl_lock_timeout,
                i_sleep_time => l_settings.sleep_time,
                i_statement_duration => l_settings.statement_duration
                );
        -- The embedded COMMIT requires the procedure to be CALLed outside a
        -- transaction block (autocommit); see procedures/README.md.
        COMMIT;
    END IF;

    PERFORM ddl_utils_lib.acquire_operation_lock_with_settings(
            i_context => 'ddl_utils.ensure_check_constraint',
            i_keys => ARRAY [pg_catalog.format('%I.%I', i_schema_name, i_table_name)],
            i_statement_duration => l_settings.statement_duration);

    -- The COMMIT released the lock. Re-resolve the relation and re-read the
    -- constraint so step 2 cannot inspect a dead relation or a constraint that
    -- was dropped/replaced in the gap (external DDL is not blocked by the
    -- advisory lock). A vanished constraint raises 42704 and a same-named
    -- constraint of another kind 42710; both fail closed, and a re-run recreates
    -- and validates the requested constraint.
    l_relation := ddl_utils_lib.resolve_table_relation(
            i_schema_name => i_schema_name,
            i_table_name => i_table_name,
            i_context => 'ddl_utils.ensure_check_constraint',
            i_relation_label => 'table');

    SELECT s.constraint_oid, s.convalidated
    INTO l_constraint_oid, l_convalidated
    FROM ddl_utils_lib.constraint_state(
                 i_relation => l_relation,
                 i_constraint_name => i_constraint_name,
                 i_contype => 'c') AS s;

    IF l_constraint_oid IS NULL THEN
        IF ddl_utils_lib.constraint_of_other_kind_exists(
                i_relation => l_relation,
                i_constraint_name => i_constraint_name,
                i_contype => 'c') THEN
            RAISE EXCEPTION
                'ddl_utils.ensure_check_constraint: constraint % changed to a different kind on %.% between steps',
                i_constraint_name, i_schema_name, i_table_name
                USING ERRCODE = '42710';
        END IF;

        RAISE EXCEPTION
            'ddl_utils.ensure_check_constraint: constraint % no longer exists on %.%',
            i_constraint_name, i_schema_name, i_table_name
            USING ERRCODE = '42704';
    END IF;

    IF EXISTS (SELECT 1
               FROM pg_catalog.pg_constraint AS c
               WHERE c.oid = l_constraint_oid
                 AND NOT coalesce(
                         (pg_catalog.to_jsonb(c) ->> 'conenforced')::boolean,
                         true)) THEN
        RAISE EXCEPTION
            'ddl_utils.ensure_check_constraint: constraint % became NOT ENFORCED on %.% between steps',
            i_constraint_name, i_schema_name, i_table_name
            USING ERRCODE = '42710';
    END IF;

    -- Step 2: validate the constraint, scanning under SHARE UPDATE EXCLUSIVE.
    IF NOT l_convalidated THEN
        PERFORM ddl_utils_lib.validate_constraint(
                i_schema_name => i_schema_name,
                i_table_name => i_table_name,
                i_constraint_name => i_constraint_name,
                i_ddl_lock_timeout => l_settings.ddl_lock_timeout,
                i_sleep_time => l_settings.sleep_time,
                i_statement_duration => l_settings.statement_duration
                );
        COMMIT;
    END IF;
END;
$$;

COMMENT ON PROCEDURE ddl_utils.ensure_check_constraint IS
    'Adds a CHECK constraint as NOT VALID (ACCESS EXCLUSIVE) and then validates '
        'it (SHARE UPDATE EXCLUSIVE), committing between steps. On a partitioned '
        'parent both steps recurse to every partition, each lock acquisition has '
        'its own ddl_lock_timeout, and one attempt''s cumulative wait can reach '
        'N * ddl_lock_timeout while holding the parent and earlier partitions. '
        'Call it outside a transaction block (autocommit).';
