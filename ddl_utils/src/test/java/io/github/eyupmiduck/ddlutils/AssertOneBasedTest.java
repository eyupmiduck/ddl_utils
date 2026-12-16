package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code ddl_utils_lib.assert_one_based}: it rejects a NULL, empty,
 * multidimensional or non-1-based array, so helpers that loop from subscript 1
 * cannot read NULL out of range. The argument is polymorphic, so any element
 * type is accepted.
 */
class AssertOneBasedTest extends PostgresTestBase {

    /**
     * A 1-based text array is accepted.
     */
    @Test
    void acceptsOneBasedTextArray() {
        assertDoesNotThrow(() -> assertOneBased(new String[]{"a", "b"}));
    }

    /**
     * A 1-based array of another element type is accepted.
     */
    @Test
    void acceptsOneBasedBooleanArray() {
        assertDoesNotThrow(() -> assertOneBased(new Boolean[]{true, false}));
    }

    /**
     * A 0-based array is rejected with an invalid-parameter error.
     */
    @Test
    void rejectsZeroBasedArray() {
        assertSqlState("22023", this::assertZeroBased);
    }

    /**
     * A 2-based array is rejected too; the check pins the lower bound to
     * exactly 1 rather than merely requiring a non-negative bound.
     */
    @Test
    void rejectsTwoBasedArray() {
        assertSqlState("22023", this::assertTwoBased);
    }

    /**
     * An empty array has no lower bound and is rejected with its own message.
     */
    @Test
    void rejectsEmptyArray() {
        assertSqlState("22023", () -> assertOneBased(new String[0]));
    }

    /**
     * A NULL array is rejected: {@code array_lower} is NULL, so a plain
     * {@code <> 1} test would skip the check entirely.
     */
    @Test
    void rejectsNullArray() {
        // jOOQ renders a NULL Object[] for a polymorphic anyarray parameter as
        // the invalid cast any[], so the NULL case supplies a typed SQL NULL.
        assertSqlState("22023", () -> dsl.fetchOne(
                "SELECT ddl_utils_lib.assert_one_based(NULL::text[], ?)", "ctx"));
    }

    /**
     * A multidimensional array is rejected: helpers index a single subscript,
     * so they cannot address such an array's elements.
     */
    @Test
    void rejectsMultidimensionalArray() {
        assertSqlState("22023", () -> assertOneBased(new String[][]{{"a"}, {"b"}}));
    }

    /**
     * A non-empty multidimensional array reports the dimensionality defect, not
     * the lower-bound check.
     */
    @Test
    void multidimensionalArrayReportsItsShape() {
        assertMessageContains(new String[][]{{"a"}, {"b"}}, "array must be one-dimensional");
    }

    /**
     * An empty array literal written with an inner empty array is still just an
     * empty array: PostgreSQL collapses a zero-length dimension, so
     * {@code array_ndims} is NULL and the value is indistinguishable from
     * {@code '{}'}. It therefore reports emptiness; there is no observable
     * empty-but-multidimensional array to report a shape for.
     */
    @Test
    void emptyMultidimensionalLiteralCollapsesToEmpty() {
        assertMessageContains(new String[][]{{}}, "array must not be empty");
    }

    /**
     * An empty one-dimensional array still reports that it is empty:
     * {@code array_ndims} is NULL for it, so the dimensionality check must not
     * swallow this case.
     */
    @Test
    void emptyOneDimensionalArrayReportsEmptiness() {
        assertMessageContains(new String[0], "array must not be empty");
    }

    /**
     * A 0-based array reports the lower-bound defect.
     */
    @Test
    void zeroBasedArrayReportsTheLowerBound() {
        DataAccessException failure = assertThrows(DataAccessException.class, this::assertZeroBased);
        assertEquals("22023", failure.sqlState());
        assertTrue(failure.getMessage().contains("array must be 1-based"),
                () -> "expected the lower-bound defect in: " + failure.getMessage());
    }

    /**
     * Asserts that the call fails with 22023 and the expected message fragment.
     */
    private void assertMessageContains(Object[] values, String expected) {
        DataAccessException failure = assertThrows(DataAccessException.class,
                () -> assertOneBased(values));

        assertEquals("22023", failure.sqlState());
        assertTrue(failure.getMessage().contains(expected),
                () -> "expected \"" + expected + "\" in: " + failure.getMessage());
    }

    private void assertOneBased(Object[] values) {
        Routines.assertOneBased(dsl.configuration(), values, "ctx");
    }

    /**
     * Calls the function with a 0-based array literal, which a Java array cannot
     * express.
     */
    private void assertZeroBased() {
        dsl.fetchOne("SELECT ddl_utils_lib.assert_one_based('[0:1]={a,b}'::text[], ?)", "ctx");
    }

    /**
     * Calls the function with a 2-based array literal, which jOOQ's array
     * binding cannot express (Java arrays are always 1-based).
     */
    private void assertTwoBased() {
        dsl.fetchOne("SELECT ddl_utils_lib.assert_one_based('[2:3]={a,b}'::text[], ?)", "ctx");
    }
}
