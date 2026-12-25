CREATE OR REPLACE FUNCTION ddl_utils_lib.assert_allowed_keyword(
    i_value ddl_utils.non_null_text,
    i_allowed text[],
    i_context ddl_utils.non_null_text
)
    RETURNS void
    LANGUAGE plpgsql
    STABLE
    SECURITY INVOKER
AS
$$
BEGIN
    -- STABLE, not IMMUTABLE: like ddl_utils_lib.assert_one_based, this routine
    -- raises, and an IMMUTABLE label would let the planner fold a constant call
    -- and raise 22023 at plan time for a branch that never runs.
    --
    -- The comparison is case-insensitive on both sides, and EXISTS (rather than
    -- = ANY) makes a NULL or empty allow-list (and NULL elements) reject the
    -- value instead of making the predicate NULL and skipping the check. The
    -- message echoes the allow-list: RAISE formats a % argument with the type's
    -- output function instead of calling a SQL-language helper.
    IF NOT EXISTS (SELECT 1
                   FROM pg_catalog.unnest(i_allowed) AS allowed(keyword)
                   WHERE pg_catalog.lower(allowed.keyword) = pg_catalog.lower(i_value)) THEN
        RAISE EXCEPTION '%: % is not an allowed keyword (allowed: %)',
            i_context, i_value, i_allowed
            USING ERRCODE = '22023';
    END IF;
END;
$$;

COMMENT ON FUNCTION ddl_utils_lib.assert_allowed_keyword IS
    'Raises 22023 when a value is not one of a case-insensitive keyword allow-list.';
