package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code ddl_utils_lib.drop_expression}: it builds an
 * {@code ALTER COLUMN ... DROP EXPRESSION} fragment that turns a generated
 * column into a plain base column.
 */
class DropExpressionTest extends SingleTableTest {

    DropExpressionTest() {
        super("drop_expression_target", "a int, b int GENERATED ALWAYS AS (a * 2) STORED");
    }

    /**
     * Turns a generated column into a plain column whose value can be written
     * directly.
     */
    @Test
    void dropsExpression() {
        assertTrue(isGenerated(PUBLIC_SCHEMA, target(), "b"));

        dropExpression("b");

        assertFalse(isGenerated(PUBLIC_SCHEMA, target(), "b"));
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (a, b) VALUES (1, 99)");
        Integer value = dsl.fetchOne("SELECT b FROM " + PUBLIC_SCHEMA + "." + target()).get(0, Integer.class);
        assertEquals(99, value);
    }

    /**
     * Dropping the expression of a non-generated column raises the
     * object-not-in-prerequisite-state error from PostgreSQL.
     */
    @Test
    void rejectsNonGeneratedColumn() {
        assertSqlState("55000", () -> dropExpression("a"));
    }

    /**
     * On PostgreSQL 18+, a virtual generated column (GENERATED ALWAYS AS
     * without STORED) cannot drop its expression: the helper reports a
     * controlled 0A000 rather than the raw server error, and leaves the column
     * generated.
     */
    @Test
    void rejectsVirtualGeneratedColumnOnPg18() {
        Integer version = dsl.fetchOne("SELECT current_setting('server_version_num')::int")
                .get(0, Integer.class);
        if (version == null || version < 180000) {
            return;
        }
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + target()
                + " ADD COLUMN virtual_b int GENERATED ALWAYS AS (a * 2)");

        DataAccessException failure = assertThrows(DataAccessException.class,
                () -> dropExpression("virtual_b"));
        assertEquals("0A000", failure.sqlState(),
                () -> "expected the controlled 0A000, got: " + failure.getMessage());
        assertTrue(failure.getMessage() != null
                        && failure.getMessage().contains("ddl_utils_lib.drop_expression: column virtual_b")
                        && failure.getMessage().contains("virtual"),
                () -> "the raw server error must be replaced by the helper's context: "
                        + failure.getMessage());
        assertTrue(hasColumn(PUBLIC_SCHEMA, target(), "virtual_b"));
        assertTrue(isGenerated(PUBLIC_SCHEMA, target(), "virtual_b"));
    }

    /**
     * Rejects null arguments through their domains before the body runs.
     */
    @Test
    void rejectsNullArguments() {
        assertDomainViolation(() -> dropExpression(null));
        assertDomainViolation(() -> dropExpression("b", null, SLEEP_TIME, STATEMENT_DURATION));
        assertDomainViolation(() -> dropExpression("b", DDL_LOCK_TIMEOUT, null, STATEMENT_DURATION));
        assertDomainViolation(() -> dropExpression("b", DDL_LOCK_TIMEOUT, SLEEP_TIME, null));
    }

    /**
     * An over-long column name is rejected with 22023 before the ALTER; a
     * 63-byte name passes the length guard and fails later only because no such
     * column exists (42703).
     */
    @Test
    void boundsColumnNameLength() {
        assertSqlState("22023", () -> dropExpression("c".repeat(64)));
        assertSqlState("42703", () -> dropExpression("c".repeat(63)));
    }

    private void dropExpression(String column) {
        dropExpression(column, DDL_LOCK_TIMEOUT, SLEEP_TIME, STATEMENT_DURATION);
    }

    private void dropExpression(String column, Integer lockTimeout, Integer sleepTime, Integer duration) {
        Routines.dropExpression(dsl.configuration(), PUBLIC_SCHEMA, target(), column,
                lockTimeout, sleepTime, duration);
    }
}
