CREATE OR REPLACE FUNCTION ddl_utils_lib.column_not_null(
    i_relation regclass,
    i_table_name ddl_utils.non_null_text,
    i_column_name ddl_utils.non_null_text,
    i_context ddl_utils.non_null_text
)
    RETURNS boolean
    LANGUAGE plpgsql
    STABLE
    SECURITY INVOKER
AS
$$
DECLARE
    l_not_null boolean;
BEGIN
    -- A column is already NOT NULL only when attnotnull is true AND no
    -- unvalidated catalogued NOT NULL constraint covers it. On PostgreSQL 18+ a
    -- NOT NULL constraint can be added NOT VALID, which sets attnotnull without
    -- checking existing rows; treating that as done would let ensure_not_null
    -- return success while NULLs remain. On older releases there are no contype
    -- 'n' rows, so the NOT EXISTS is always true.
    SELECT a.attnotnull
               AND NOT EXISTS (SELECT 1
                               FROM pg_catalog.pg_constraint AS c
                               WHERE c.conrelid = i_relation
                                 AND c.contype = 'n'
                                 AND NOT c.convalidated
                                 AND a.attnum = ANY (c.conkey))
    INTO l_not_null
    FROM pg_catalog.pg_attribute AS a
    WHERE a.attrelid = i_relation
      AND a.attname = i_column_name
      AND a.attnum > 0
      AND NOT a.attisdropped;

    IF NOT FOUND THEN
        RAISE EXCEPTION '%: column %.% does not exist',
            i_context, i_table_name, i_column_name
            USING ERRCODE = '42703';
    END IF;

    RETURN l_not_null;
END;
$$;

COMMENT ON FUNCTION ddl_utils_lib.column_not_null(
    regclass,
    ddl_utils.non_null_text,
    ddl_utils.non_null_text,
    ddl_utils.non_null_text
    ) IS
    'Returns whether a column is already NOT NULL (attnotnull and no invalid '
        'PostgreSQL 18+ NOT NULL constraint covers it), raising 42703 when the '
        'column does not exist; a renamed or dropped column never reads as NULL.';
