package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Direct tests for {@code ddl_utils_lib.column_exists}: it reports a live
 * column, a missing column and a dropped column without raising.
 */
class ColumnExistsTest extends PostgresTestBase {

    /**
     * A present column returns true and an unknown column returns false.
     */
    @Test
    void reportsPresentAndMissingColumns() {
        String table = "column_exists_target";
        createTestTable(table, "id int, note text");
        try {
            assertTrue(columnExists(table, "note"));
            assertFalse(columnExists(table, "missing"));
        } finally {
            dropTestTable(table);
        }
    }

    /**
     * A dropped column is reported as absent even though its attribute row may
     * remain as a dropped placeholder.
     */
    @Test
    void reportsDroppedColumnAsAbsent() {
        String table = "column_exists_dropped_target";
        createTestTable(table, "id int, note text");
        try {
            dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + table + " DROP COLUMN note");
            assertFalse(columnExists(table, "note"));
        } finally {
            dropTestTable(table);
        }
    }

    private boolean columnExists(String table, String column) {
        return Routines.columnExists(dsl.configuration(), PUBLIC_SCHEMA + "." + table, column);
    }
}
