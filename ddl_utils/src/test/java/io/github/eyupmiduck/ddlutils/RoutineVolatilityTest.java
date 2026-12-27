package io.github.eyupmiduck.ddlutils;

import org.junit.jupiter.api.Test;

import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies the declared volatility of routines whose body cannot honour a
 * stronger label. A routine that raises, or that calls a STABLE function, must
 * be STABLE rather than IMMUTABLE: an IMMUTABLE label lets the planner fold a
 * constant call and raise at plan time for a branch that never runs.
 */
class RoutineVolatilityTest extends PostgresTestBase {

    /**
     * {@code assert_equal_cardinality} raises 22023, so it must be STABLE, not
     * IMMUTABLE, for the same reason documented on {@code assert_one_based}.
     */
    @Test
    void assertEqualCardinalityIsStable() {
        assertStable("assert_equal_cardinality");
    }

    /**
     * {@code assert_allowed_keyword} raises 22023, so it must be STABLE, not
     * IMMUTABLE.
     */
    @Test
    void assertAllowedKeywordIsStable() {
        assertStable("assert_allowed_keyword");
    }

    /**
     * {@code quote_identifiers} calls the STABLE {@code format()} and raises
     * 22023 for a blank or over-long identifier, so it must be STABLE, not
     * IMMUTABLE.
     */
    @Test
    void quoteIdentifiersIsStable() {
        assertStable("quote_identifiers");
    }

    /**
     * Asserts that a {@code ddl_utils_lib} function is declared STABLE, reading
     * the catalog so a future edit cannot silently restore IMMUTABLE.
     *
     * @param routine the function name
     */
    private void assertStable(String routine) {
        String actual = Objects.requireNonNull(dsl.fetchOne("""
                SELECT p.provolatile::text
                FROM pg_proc AS p
                JOIN pg_namespace AS n ON n.oid = p.pronamespace
                WHERE n.nspname = ? AND p.proname = ? AND p.prokind = 'f'
                """, PostgresTestBase.DDL_UTILS_LIB_SCHEMA, routine)).get(0, String.class);
        assertEquals("s", actual,
                () -> PostgresTestBase.DDL_UTILS_LIB_SCHEMA + "." + routine + " must be declared STABLE");
    }
}
