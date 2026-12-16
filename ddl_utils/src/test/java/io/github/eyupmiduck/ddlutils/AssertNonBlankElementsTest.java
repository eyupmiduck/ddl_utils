package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/**
 * Verifies {@code ddl_utils_lib.assert_non_blank_elements}: it rejects blank
 * elements (using the same trim set as the {@code non_null_text} domain) while
 * allowing NULL elements, so a NULL default is not mistaken for a blank one.
 */
class AssertNonBlankElementsTest extends PostgresTestBase {

    /**
     * Non-blank elements are accepted.
     */
    @Test
    void acceptsNonBlankElements() {
        assertDoesNotThrow(() -> assertNonBlank(new String[]{"a", "b"}));
    }

    /**
     * NULL elements are allowed (a NULL default means no DEFAULT clause).
     */
    @Test
    void acceptsNullElements() {
        assertDoesNotThrow(() -> assertNonBlank(new String[]{"a", null}));
    }

    /**
     * A blank element is rejected with an invalid-parameter error.
     */
    @Test
    void rejectsBlankElement() {
        assertSqlState("22023", () -> assertNonBlank(new String[]{"a", "   "}));
    }

    /**
     * Tabs, newlines and vertical tabs are blank. Vertical tab is the character
     * the buggy {@code E'\v'} literal was meant to represent (regression for the
     * trim set shared with the {@code non_null_text} domain).
     */
    @Test
    void rejectsNonSpaceWhitespace() {
        assertSqlState("22023", () -> assertNonBlank(new String[]{"\t"}));
        assertSqlState("22023", () -> assertNonBlank(new String[]{"\n"}));
        assertSqlState("22023", () -> assertNonBlank(new String[]{"\r"}));
        assertSqlState("22023", () -> assertNonBlank(new String[]{"\f"}));
        assertSqlState("22023", () -> assertNonBlank(new String[]{"\u000b"}));
    }

    /**
     * A 0-based array is rejected, so element 0 is not silently skipped; the
     * helper enforces its 1-based precondition.
     */
    @Test
    void rejectsZeroBasedArray() {
        assertSqlState("22023", () -> dsl.fetchOne("""
                SELECT ddl_utils_lib.assert_non_blank_elements(
                    '[0:1]={a,b}'::ddl_utils.non_empty_text_array, ?, ?)
                """, "ctx", "label"));
    }

    private void assertNonBlank(String[] values) {
        Routines.assertNonBlankElements(dsl.configuration(), values, "ctx", "label");
    }
}
