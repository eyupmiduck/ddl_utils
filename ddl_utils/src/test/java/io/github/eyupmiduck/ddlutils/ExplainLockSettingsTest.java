package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines;
import io.github.eyupmiduck.ddlutils.jooq.ddl_utils.tables.records.ExplainLockSettingsRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Direct tests for {@code ddl_utils.explain_lock_settings}: it reports the
 * effective timings, the winning table/schema/database source, and the health
 * warnings for those timings.
 */
class ExplainLockSettingsTest extends PostgresTestBase {

    private static final String TABLE = "explain_lock_target";
    private static final String MISSING_TABLE = "explain_lock_missing";

    @AfterEach
    void cleanUp() {
        clearTableLockSettings(PUBLIC_SCHEMA, TABLE);
        clearTableLockSettings(PUBLIC_SCHEMA, MISSING_TABLE);
        clearSchemaLockSettings(PUBLIC_SCHEMA);
    }

    /**
     * A table override wins and supplies the table source.
     */
    @Test
    void tableOverrideWins() {
        setTableLockSettings(PUBLIC_SCHEMA, TABLE, 1000, 1500, 3000);

        ExplainLockSettingsRecord row = explain(TABLE);
        assertNotNull(row);
        assertEquals(1000, row.getDdlLockTimeout());
        assertEquals(1500, row.getSleepTime());
        assertEquals(3000, row.getStatementDuration());
        assertEquals("table", row.getSource());
        assertEquals("", warnings(row));
    }

    /**
     * Without a table row, a schema row is the source.
     */
    @Test
    void schemaOverrideWinsOverDatabase() {
        setSchemaLockSettings(PUBLIC_SCHEMA, 444, 555, 666);

        ExplainLockSettingsRecord row = explain(MISSING_TABLE);
        assertNotNull(row);
        assertEquals(444, row.getDdlLockTimeout());
        assertEquals(555, row.getSleepTime());
        assertEquals(666, row.getStatementDuration());
        assertEquals("schema", row.getSource());
    }

    /**
     * Without table or schema rows, the database defaults are the source.
     */
    @Test
    void databaseDefaultsAreTheFallback() {
        ExplainLockSettingsRecord row = explain(MISSING_TABLE);
        assertNotNull(row);
        assertEquals(100, row.getDdlLockTimeout());
        assertEquals(1000, row.getSleepTime());
        assertEquals(30000, row.getStatementDuration());
        assertEquals("database", row.getSource());
    }

    /**
     * A table override can be pre-provisioned for a missing table, and its
     * risky timings produce warnings without rejecting the settings.
     */
    @Test
    void reportsWarningsForPreProvisionedTable() {
        setTableLockSettings(PUBLIC_SCHEMA, MISSING_TABLE, 0, 0, 0);

        ExplainLockSettingsRecord row = explain(MISSING_TABLE);
        assertNotNull(row);
        assertEquals("table", row.getSource());
        assertEquals(0, row.getDdlLockTimeout());
        String warnings = warnings(row);
        assertTrue(warnings.contains("timeout is disabled"));
        assertTrue(warnings.contains("busy-wait"));
        assertTrue(warnings.contains("no retry"));
    }

    private ExplainLockSettingsRecord explain(String table) {
        var rows = Routines.explainLockSettings(dsl.configuration(), PUBLIC_SCHEMA, table);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private static String warnings(ExplainLockSettingsRecord row) {
        return String.join("|", row.getWarnings());
    }
}
