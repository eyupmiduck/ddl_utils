package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.Test;

import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code ddl_utils_lib.quote_identifiers}: it joins identifiers into a
 * comma-separated list, quoting each with {@code %I} and applying an optional
 * clause prefix to every element.
 */
class QuoteIdentifiersTest extends PostgresTestBase {

    /**
     * Identifiers are joined in order, separated by a comma and a space.
     */
    @Test
    void joinsIdentifiersInOrder() {
        assertEquals("b, a, c",
                quoteIdentifiers(new String[]{"b", "a", "c"}));
    }

    /**
     * An identifier that needs quoting is quoted, so a spaced name survives.
     */
    @Test
    void quotesIdentifiersThatNeedIt() {
        assertEquals("\"weird name\"",
                quoteIdentifiers(new String[]{"weird name"}));
    }

    /**
     * The prefix is applied to every element, so a repeated clause keyword such
     * as {@code DROP COLUMN} is emitted once per identifier.
     */
    @Test
    void appliesPrefixToEveryElement() {
        assertEquals("DROP COLUMN a, DROP COLUMN b",
                quoteIdentifiers(new String[]{"a", "b"}, "DROP COLUMN "));
    }

    /**
     * A blank element would become an empty identifier {@code ""}, which is not
     * a valid PostgreSQL identifier; it is rejected.
     */
    @Test
    void rejectsBlankElement() {
        assertSqlState("22023", () -> quoteIdentifiers(new String[]{"a", "  "}));
        assertSqlState("22023", () -> quoteIdentifiers(new String[]{"a", "\t\n"}));
    }

    /**
     * An element longer than NAMEDATALEN - 1 (63) bytes would be emitted in full
     * by {@code %I} but silently truncated by PostgreSQL, so it is rejected.
     */
    @Test
    void rejectsOverlongElement() {
        assertSqlState("22023", () -> quoteIdentifiers(new String[]{"a".repeat(64)}));
        assertSqlState("22023", () -> quoteIdentifiers(
                new String[]{"a".repeat(63), "b".repeat(64)}));
    }

    /**
     * Exactly NAMEDATALEN - 1 bytes is legal and is not rejected by the
     * {@code > 63} boundary check.
     */
    @Test
    void acceptsExactly63Bytes() {
        String value = "a".repeat(63);

        assertEquals(value, quoteIdentifiers(new String[]{value}));
    }

    /**
     * The limit is measured in bytes, not characters: 32 two-byte characters
     * are 64 bytes and would be truncated by PostgreSQL.
     */
    @Test
    void rejectsMultibyteOverlongElement() {
        assertSqlState("22023", () -> quoteIdentifiers(
                new String[]{"é".repeat(32)}));
    }

    /**
     * The prefix and the per-element quoting compose correctly (a prefix +
     * quoted identifier, not a quoted prefix or an unquoted name).
     */
    @Test
    void appliesPrefixAndQuotes() {
        assertEquals("DROP COLUMN \"Mixed Name\"",
                quoteIdentifiers(new String[]{"Mixed Name"}, "DROP COLUMN "));
    }

    /**
     * The SQL default for i_prefix (an empty string) is usable; this is the
     * path {@code add_foreign_key} relies on when it passes only the identifier
     * arrays (the other callers pass an explicit prefix).
     */
    @Test
    void appliesDefaultEmptyPrefix() {
        // The generated jOOQ routine requires every parameter, so omitting the
        // prefix to exercise the SQL default needs a direct query.
        assertEquals("a, b", Objects.requireNonNull(dsl.fetchOne(
                        "SELECT ddl_utils_lib.quote_identifiers("
                                + "ARRAY['a', 'b']::ddl_utils.non_empty_non_null_text_array)"))
                .get(0, String.class));
    }

    /**
     * An actually empty identifier is rejected even though the array domain
     * only requires one non-NULL element.
     */
    @Test
    void rejectsEmptyIdentifier() {
        assertSqlState("22023", () -> quoteIdentifiers(new String[]{""}));
    }

    /**
     * All characters in the shared trim set are blank, including a carriage
     * return and a form feed.
     */
    @Test
    void rejectsAllTrimCharacters() {
        assertSqlState("22023", () -> quoteIdentifiers(new String[]{"\r"}));
        assertSqlState("22023", () -> quoteIdentifiers(new String[]{"\f"}));
        assertSqlState("22023", () -> quoteIdentifiers(new String[]{"\u000b"}));
    }

    /**
     * A NULL prefix is rejected by the sql_prefix domain: format() is strict, so
     * the function would otherwise return NULL instead of an identifier list.
     */
    @Test
    void rejectsNullPrefixThroughTheDomain() {
        assertSqlState("23502", () -> quoteIdentifiers(new String[]{"a"}, null));
    }

    /**
     * The over-long error names the first offending identifier and its byte
     * length, so a long column list is diagnosable.
     */
    @Test
    void overlongErrorNamesTheOffenderAndLength() {
        DataAccessException failure = assertThrows(DataAccessException.class,
                () -> quoteIdentifiers(new String[]{"a".repeat(63), "b".repeat(64)}));

        assertEquals("22023", failure.sqlState());
        assertTrue(failure.getMessage().contains("b".repeat(64)),
                () -> "the message should name the offending identifier: " + failure.getMessage());
        assertTrue(failure.getMessage().contains("(64 bytes)"),
                () -> "the message should state the byte length: " + failure.getMessage());
    }

    /**
     * The blank error names the first offending element.
     */
    @Test
    void blankErrorNamesTheOffender() {
        DataAccessException failure = assertThrows(DataAccessException.class,
                () -> quoteIdentifiers(new String[]{"a", "\t "}));

        assertEquals("22023", failure.sqlState());
        assertTrue(failure.getMessage().contains("<\t >"),
                () -> "the message should name the offending element: " + failure.getMessage());
    }

    private String quoteIdentifiers(String[] values) {
        return quoteIdentifiers(values, "");
    }

    private String quoteIdentifiers(String[] values, String prefix) {
        return Routines.quoteIdentifiers(dsl.configuration(), values, prefix);
    }
}
