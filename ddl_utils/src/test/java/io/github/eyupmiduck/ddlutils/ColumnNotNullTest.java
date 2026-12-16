package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Direct tests for {@code ddl_utils_lib.column_not_null}: it reports whether a
 * live column is already NOT NULL (including PostgreSQL 18+ validation state)
 * and raises for a missing one.
 */
class ColumnNotNullTest extends PostgresTestBase {

    private static final String TABLE = "column_not_null_target";

    @BeforeEach
    void createTable() {
        createTestTable(TABLE, "id int, note text NOT NULL");
    }

    @AfterEach
    void dropTable() {
        dropTestTable(TABLE);
    }

    /**
     * A NOT NULL column returns true and a nullable column returns false.
     */
    @Test
    void reportsNullability() {
        assertEquals(true, notNull("note"));
        assertEquals(false, notNull("id"));
    }

    /**
     * On PostgreSQL 18+, a NOT NULL constraint added NOT VALID sets attnotnull
     * without validating existing rows; the helper must report false until the
     * constraint is validated.
     */
    @Test
    void reportsInvalidNotNullConstraintAsNotYetNotNullOnPg18() {
        Integer serverVersion = dsl.fetchOne("SELECT current_setting('server_version_num')::int")
                .get(0, Integer.class);
        if (serverVersion == null || serverVersion < 180000) {
            return;
        }
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE + " ADD COLUMN note2 text");
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + TABLE
                + " (id, note, note2) VALUES (1, 'a', 'x')");
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE
                + " ADD CONSTRAINT column_not_null_target_note2_nn NOT NULL note2 NOT VALID");

        assertEquals(true, dsl.fetchOne("""
                        SELECT attnotnull
                        FROM pg_attribute
                        WHERE attrelid = '%s.%s'::regclass AND attname = 'note2'
                        """.formatted(PUBLIC_SCHEMA, TABLE)).get("attnotnull", Boolean.class),
                "the fixture must really have attnotnull = true");
        assertEquals(false, notNull("note2"),
                "an unvalidated NOT NULL constraint is not already NOT NULL");

        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE
                + " VALIDATE CONSTRAINT column_not_null_target_note2_nn");
        assertEquals(true, notNull("note2"));
    }

    /**
     * A missing column raises undefined_column rather than reading as nullable.
     */
    @Test
    void rejectsMissingColumn() {
        assertSqlState("42703", () -> notNull("missing"));
    }

    private boolean notNull(String column) {
        return Routines.columnNotNull(dsl.configuration(), PUBLIC_SCHEMA + "." + TABLE,
                TABLE, column, "test");
    }
}
