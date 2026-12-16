package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/**
 * Verifies {@code ddl_utils_lib.assert_equal_cardinality}: it accepts arrays of
 * equal cardinality, including two empty arrays, and rejects a mismatch, a
 * single NULL array and two NULL arrays.
 */
class AssertEqualCardinalityTest extends PostgresTestBase {

    /**
     * Arrays of equal length are accepted.
     */
    @Test
    void acceptsEqualLengths() {
        assertDoesNotThrow(() -> assertEqualCardinality(
                new String[]{"a", "b"}, new String[]{"c", "d"}));
    }

    /**
     * Arrays of different length are rejected with an invalid-parameter error.
     */
    @Test
    void rejectsDifferentLengths() {
        assertSqlState("22023", () -> assertEqualCardinality(
                new String[]{"a", "b"}, new String[]{"c"}));
    }

    /**
     * A NULL array is rejected: its cardinality is NULL, so it is not equal to
     * the other array's length.
     */
    @Test
    void rejectsNullArray() {
        // jOOQ renders a NULL Object[] for a polymorphic anyarray parameter as
        // the invalid cast any[], so the NULL case supplies a typed SQL NULL.
        assertSqlState("22023", () -> dsl.fetchOne(
                "SELECT ddl_utils_lib.assert_equal_cardinality(NULL::text[], ARRAY['c']::text[], ?)",
                "ctx"));
    }

    /**
     * Two NULL arrays are rejected: both cardinalities are NULL, so
     * {@code IS DISTINCT FROM} alone would treat them as equal.
     */
    @Test
    void rejectsBothNullArrays() {
        // A typed SQL NULL is needed for the polymorphic anyarray parameter.
        assertSqlState("22023", () -> dsl.fetchOne(
                "SELECT ddl_utils_lib.assert_equal_cardinality(NULL::text[], NULL::text[], ?)",
                "ctx"));
    }

    /**
     * Two empty arrays have the same cardinality (0) and are accepted.
     */
    @Test
    void acceptsTwoEmptyArrays() {
        assertDoesNotThrow(() -> assertEqualCardinality(new String[0], new String[0]));
    }

    /**
     * An empty array and a NULL array do not have equal cardinality.
     */
    @Test
    void rejectsEmptyAgainstNull() {
        // A typed SQL NULL is needed for the polymorphic anyarray parameter.
        assertSqlState("22023", () -> dsl.fetchOne(
                "SELECT ddl_utils_lib.assert_equal_cardinality(ARRAY[]::text[], NULL::text[], ?)",
                "ctx"));
    }

    /**
     * Cardinality is the total element count, so equal-size multidimensional
     * arrays are accepted.
     */
    @Test
    void acceptsEqualCardinalityMultidimensionalArrays() {
        assertDoesNotThrow(() -> assertEqualCardinality(
                new String[][]{{"a", "b"}}, new String[][]{{"c", "d"}}));
    }

    /**
     * Cardinality is the total element count, not the length of the first
     * dimension: a 2x2 array and a 1x4 array both have cardinality 4 and are
     * accepted, while their first dimensions differ.
     */
    @Test
    void acceptsDifferentShapesWithTheSameTotalElementCount() {
        assertDoesNotThrow(() -> assertEqualCardinality(
                new String[][]{{"a", "b"}, {"c", "d"}},
                new String[][]{{"e", "f", "g", "h"}}));
    }

    /**
     * The same first dimension is not enough: a 2x2 array and a 2x3 array both
     * have first dimension 2 but cardinalities 4 and 6, so the mismatch is
     * rejected.
     */
    @Test
    void rejectsMismatchedTotalElementCountWithTheSameFirstDimension() {
        assertSqlState("22023", () -> assertEqualCardinality(
                new String[][]{{"a", "b"}, {"c", "d"}},
                new String[][]{{"e", "f", "g"}, {"h", "i", "j"}}));
    }

    private void assertEqualCardinality(Object[] a, Object[] b) {
        Routines.assertEqualCardinality(dsl.configuration(), a, b, "ctx");
    }
}
