CREATE OR REPLACE PROCEDURE ddl_utils.ensure_not_null(
    i_schema_name ddl_utils.non_null_text,
    i_table_name ddl_utils.non_null_text,
    i_column_name ddl_utils.non_null_text
)
    LANGUAGE plpgsql
    SECURITY INVOKER
AS
$$
DECLARE
    l_settings         ddl_utils.lock_settings;
    l_already_not_null boolean;
    l_name_taken       boolean;
    l_proof_exists     boolean;
    l_base             text;
    l_constraint_name  text;
    l_relation         regclass;
BEGIN
    -- Fail immediately, before any lock or advisory lock, when called inside an
    -- explicit transaction block (2D000). In the supported autocommit CALL this
    -- is a harmless commit boundary for the implicit transaction.
    COMMIT;
    -- PostgreSQL truncates an over-long identifier with only a NOTICE, so each
    -- name is checked before any catalog lookup or DDL: an over-long table name
    -- could otherwise resolve to a different relation through regclass.
    PERFORM ddl_utils_lib.assert_identifier_length(
            i_value => i_schema_name,
            i_context => 'ddl_utils.ensure_not_null',
            i_argument => 'i_schema_name');
    PERFORM ddl_utils_lib.assert_identifier_length(
            i_value => i_table_name,
            i_context => 'ddl_utils.ensure_not_null',
            i_argument => 'i_table_name');
    PERFORM ddl_utils_lib.assert_identifier_length(
            i_value => i_column_name,
            i_context => 'ddl_utils.ensure_not_null',
            i_argument => 'i_column_name');

    -- Called outside an explicit transaction block (autocommit): the COMMITs
    -- below fail with 2D000 inside a transaction block.
    --
    -- Read the lock settings once; they are reused across every step.
    l_settings := ddl_utils_lib.table_lock_settings(
            i_schema_name => i_schema_name,
            i_table_name => i_table_name);

    -- A partitioned parent ('p') is accepted, but the ADD/VALIDATE/SET/DROP
    -- steps recurse to every partition. Each partition lock acquisition gets
    -- its own ddl_lock_timeout, and one attempt can hold the parent and earlier
    -- partitions while waiting on later ones, so the cumulative wait can reach
    -- N * ddl_lock_timeout; the ADD/SET/DROP steps take ACCESS EXCLUSIVE on
    -- each partition while VALIDATE takes SHARE UPDATE EXCLUSIVE there.
    l_relation := ddl_utils_lib.resolve_table_relation(
            i_schema_name => i_schema_name,
            i_table_name => i_table_name,
            i_context => 'ddl_utils.ensure_not_null',
            i_relation_label => 'table');

    -- Fail with a clear error rather than an opaque undefined_column from the
    -- generated CHECK when the column does not exist.
    PERFORM ddl_utils_lib.column_not_null(
            i_relation => l_relation,
            i_table_name => i_table_name,
            i_column_name => i_column_name,
            i_context => 'ddl_utils.ensure_not_null');

    -- A deterministic, collision-resistant name (<= 63 bytes) so a re-run after
    -- a partial failure finds the same temporary constraint instead of making a
    -- second one. Replace non-ASCII characters before truncating: left() counts
    -- characters, so a multibyte name could still exceed the 63-byte identifier
    -- limit and be truncated by ADD CONSTRAINT, breaking the re-run lookup.
    l_base := pg_catalog.regexp_replace(
            pg_catalog.format('%s_%s_not_null', i_table_name, i_column_name),
            '[^A-Za-z0-9_]', '_', 'g');
    l_constraint_name := pg_catalog.left(l_base, 45)
                             || '_' || pg_catalog.substr(pg_catalog.md5(
                                                                 pg_catalog.format('%s.%s.%s',
                                                                                   i_schema_name,
                                                                                   i_table_name,
                                                                                   i_column_name)),
                                                         1, 8);

    -- Four commit-separated steps. Every step re-acquires the advisory lock and
    -- re-reads the column/constraint state: a concurrent run may have completed
    -- one or more steps while this session had no lock. Nothing is cached
    -- across a COMMIT, so the drop in step 4 cannot target a constraint another
    -- session has already removed.
    FOR l_step IN 1..4
        LOOP
        -- The lock is released by each COMMIT, so take it again and re-read
        -- the catalog before acting. External DDL is not blocked by the
        -- advisory lock: re-resolving by name (and re-checking relkind)
        -- makes a dropped/renamed relation fail as 42P01, a non-table as
        -- 42809, and a renamed/dropped column as 42703. A same-name
        -- replacement is the target relation, because the call is
        -- name-addressed.
            PERFORM ddl_utils_lib.acquire_operation_lock_with_settings(
                    i_context => 'ddl_utils.ensure_not_null',
                    i_keys => ARRAY [
                        pg_catalog.format('%I.%I', i_schema_name, i_table_name),
                        pg_catalog.format('%I', i_column_name)
                        ],
                    i_statement_duration => l_settings.statement_duration);

            l_relation := ddl_utils_lib.resolve_table_relation(
                    i_schema_name => i_schema_name,
                    i_table_name => i_table_name,
                    i_context => 'ddl_utils.ensure_not_null',
                    i_relation_label => 'table');

            l_already_not_null := ddl_utils_lib.column_not_null(
                    i_relation => l_relation,
                    i_table_name => i_table_name,
                    i_column_name => i_column_name,
                    i_context => 'ddl_utils.ensure_not_null');

            -- The generated name is this routine's identity for its temporary
            -- proof. Refuse a same-named constraint that is not the expected
            -- <column> IS NOT NULL proof, so a pre-existing constraint is never
            -- validated, trusted as proof, or dropped.
            l_name_taken := EXISTS (SELECT 1
                                    FROM pg_catalog.pg_constraint AS c
                                    WHERE c.conname = l_constraint_name
                                      AND c.conrelid = l_relation);

            -- Identify the proof structurally (the CHECK's conkey is exactly
            -- this column) as well as by its normalized deparsed expression, so
            -- parenthesisation differences do not make a leftover proof look
            -- like a foreign constraint.
            l_proof_exists := EXISTS (SELECT 1
                                      FROM pg_catalog.pg_constraint AS c
                                      WHERE c.conname = l_constraint_name
                                        AND c.conrelid = l_relation
                                        AND c.contype = 'c'
                                        AND c.conkey::smallint[] = ARRAY [
                                          (SELECT a.attnum
                                           FROM pg_catalog.pg_attribute AS a
                                           WHERE a.attrelid = l_relation
                                             AND a.attname = i_column_name
                                             AND a.attnum > 0
                                             AND NOT a.attisdropped)
                                          ]::smallint[]
                                        AND pg_catalog.regexp_replace(
                                                    pg_catalog.btrim(pg_catalog.pg_get_expr(c.conbin, c.conrelid)),
                                                    '^\((.*)\)$', '\1') =
                                            pg_catalog.format('%I IS NOT NULL', i_column_name));

            IF l_name_taken AND NOT l_proof_exists THEN
                RAISE EXCEPTION
                    'ddl_utils.ensure_not_null: constraint % already exists on %.% with a different definition',
                    l_constraint_name, i_schema_name, i_table_name
                    USING ERRCODE = '42710';
            END IF;

            CASE l_step
                WHEN 1 THEN -- Step 1: add the proof as NOT VALID (instant; a brief ACCESS
                -- EXCLUSIVE lock). Skipped when the column is already NOT NULL
                -- or the constraint already exists, which is how a re-run
                -- recovers.
                    IF NOT l_already_not_null
                        AND NOT l_proof_exists THEN
                        PERFORM ddl_utils_lib.add_check_constraint(
                                i_schema_name => i_schema_name,
                                i_table_name => i_table_name,
                                i_constraint_name => l_constraint_name,
                                i_check_expression => pg_catalog.format('%I IS NOT NULL', i_column_name),
                                i_ddl_lock_timeout => l_settings.ddl_lock_timeout,
                                i_sleep_time => l_settings.sleep_time,
                                i_statement_duration => l_settings.statement_duration
                                );
                        COMMIT;
                    END IF;
                WHEN 2 THEN -- Step 2: validate the constraint, scanning under SHARE UPDATE
                -- EXCLUSIVE. A NOT VALID constraint with existing NULLs fails
                -- here with 23514, leaving the constraint in place so the
                -- caller can fix the data and re-run.
                    IF NOT l_already_not_null
                        AND l_proof_exists
                        AND EXISTS (SELECT 1
                                    FROM pg_catalog.pg_constraint
                                    WHERE conname = l_constraint_name
                                      AND conrelid = l_relation
                                      AND contype = 'c'
                                      AND NOT convalidated) THEN
                        PERFORM ddl_utils_lib.validate_constraint(
                                i_schema_name => i_schema_name,
                                i_table_name => i_table_name,
                                i_constraint_name => l_constraint_name,
                                i_ddl_lock_timeout => l_settings.ddl_lock_timeout,
                                i_sleep_time => l_settings.sleep_time,
                                i_statement_duration => l_settings.statement_duration
                                );
                        COMMIT;
                    END IF;
                WHEN 3 THEN -- Step 3: SET NOT NULL. The valid CHECK lets PostgreSQL skip
                -- its own scan. Fail closed if the proof vanished or is no longer
                -- valid in the gap (external DDL): SET NOT NULL would otherwise
                -- perform a full-scan under ACCESS EXCLUSIVE, breaking the
                -- procedure's scan-avoiding guarantee.
                    IF NOT l_already_not_null THEN
                        IF NOT EXISTS (SELECT 1
                                       FROM pg_catalog.pg_constraint AS c
                                       WHERE c.conname = l_constraint_name
                                         AND c.conrelid = l_relation
                                         AND c.contype = 'c'
                                         AND c.convalidated) THEN
                            RAISE EXCEPTION
                                'ddl_utils.ensure_not_null: proof constraint % is missing or not validated for %.%; re-run the call',
                                l_constraint_name, i_schema_name, i_table_name
                                USING ERRCODE = '55000';
                        END IF;
                        PERFORM ddl_utils_lib.set_not_null(
                                i_schema_name => i_schema_name,
                                i_table_name => i_table_name,
                                i_column_name => i_column_name,
                                i_ddl_lock_timeout => l_settings.ddl_lock_timeout,
                                i_sleep_time => l_settings.sleep_time,
                                i_statement_duration => l_settings.statement_duration
                                );
                        COMMIT;
                    END IF;
                WHEN 4 THEN -- Step 4: remove the temporary proof constraint. The
                -- column must still be NOT NULL: external DDL can run between the
                -- COMMITs, so a DROP NOT NULL after step 3 must fail the call
                -- rather than let this step erase the proof and return success
                -- with a nullable column.
                    IF NOT l_already_not_null THEN
                        RAISE EXCEPTION
                            'ddl_utils.ensure_not_null: column %.% became nullable between steps; re-run the call',
                            i_table_name, i_column_name
                            USING ERRCODE = '55000';
                    END IF;

                    IF l_proof_exists THEN
                        PERFORM ddl_utils_lib.drop_constraint(
                                i_schema_name => i_schema_name,
                                i_table_name => i_table_name,
                                i_constraint_name => l_constraint_name,
                                i_ddl_lock_timeout => l_settings.ddl_lock_timeout,
                                i_sleep_time => l_settings.sleep_time,
                                i_statement_duration => l_settings.statement_duration
                                );
                        COMMIT;
                    END IF;
                END CASE;
        END LOOP;
END;
$$;

COMMENT ON PROCEDURE ddl_utils.ensure_not_null IS
    'Makes a column NOT NULL without holding ACCESS EXCLUSIVE across the scan. '
        'All three identifiers must be at most 63 bytes. For a partitioned table '
        'the operation recurses to every partition: each partition lock '
        'acquisition has its own ddl_lock_timeout, so one attempt''s cumulative '
        'wait can reach N * ddl_lock_timeout while holding the parent and '
        'earlier partitions; VALIDATE uses SHARE UPDATE EXCLUSIVE on each '
        'partition, while ADD/SET/DROP use ACCESS EXCLUSIVE there.';
