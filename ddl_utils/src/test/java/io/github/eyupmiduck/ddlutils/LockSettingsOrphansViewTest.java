package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils.tables.records.LockSettingsOrphansRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static io.github.eyupmiduck.ddlutils.jooq.ddl_utils.tables.LockSettingsOrphans.LOCK_SETTINGS_ORPHANS;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Direct tests for the {@code ddl_utils.lock_settings_orphans} view: missing
 * tables and schemas are reported with existence flags, live tables are
 * excluded, and non-table relations are reported with their relation kind.
 */
class LockSettingsOrphansViewTest extends PostgresTestBase {

    private static final String MISSING_TABLE = "orphan_view_missing";
    private static final String MISSING_SCHEMA = "orphan_view_missing_schema";
    private static final String LIVE_TABLE = "orphan_view_live";
    private static final String VIEW_NAME = "orphan_view_relation";

    @AfterEach
    void cleanUp() {
        clearTableLockSettings(PUBLIC_SCHEMA, MISSING_TABLE);
        clearTableLockSettings(MISSING_SCHEMA, "t");
        clearSchemaLockSettings(MISSING_SCHEMA);
        clearTableLockSettings(PUBLIC_SCHEMA, LIVE_TABLE);
        clearTableLockSettings(PUBLIC_SCHEMA, VIEW_NAME);
        dsl.execute("DROP VIEW IF EXISTS " + PUBLIC_SCHEMA + "." + VIEW_NAME);
        dropTestTable(LIVE_TABLE);
    }

    /**
     * A table settings row for a missing table in an existing schema is
     * reported with schema_exists true and relation_exists false.
     */
    @Test
    void reportsMissingTableInExistingSchema() {
        setTableLockSettings(PUBLIC_SCHEMA, MISSING_TABLE, 111, 222, 333);

        LockSettingsOrphansRecord row = tableRow(MISSING_TABLE);
        assertNotNull(row);
        assertEquals(true, row.getSchemaExists());
        assertEquals(false, row.getRelationExists());
        assertNull(row.getRelationKind());
        assertEquals(111, row.getDdlLockTimeout());
        assertEquals(222, row.getSleepTime());
        assertEquals(333, row.getStatementDuration());
    }

    /**
     * Missing-schema table and schema settings are both reported with
     * schema_exists false; the schema row has no table name or relation flag.
     */
    @Test
    void reportsMissingSchemaSettingsAndTables() {
        setSchemaLockSettings(MISSING_SCHEMA, 1, 2, 3);
        setTableLockSettings(MISSING_SCHEMA, "t", 4, 5, 6);

        LockSettingsOrphansRecord schema = dsl.selectFrom(LOCK_SETTINGS_ORPHANS)
                .where(LOCK_SETTINGS_ORPHANS.LEVEL.eq("schema"))
                .and(LOCK_SETTINGS_ORPHANS.SCHEMA_NAME.eq(MISSING_SCHEMA))
                .fetchOne();
        assertNotNull(schema);
        assertNull(schema.getTableName());
        assertEquals(false, schema.getSchemaExists());
        assertNull(schema.getRelationExists());

        LockSettingsOrphansRecord table = tableRow(MISSING_SCHEMA, "t");
        assertNotNull(table);
        assertEquals(false, table.getSchemaExists());
        assertEquals(false, table.getRelationExists());
    }

    /**
     * A live table is excluded, while a view with settings is reported as a
     * non-table relation with relation_kind 'v'.
     */
    @Test
    void excludesLiveTableAndReportsNonTableRelation() {
        createTestTable(LIVE_TABLE, "id int");
        setTableLockSettings(PUBLIC_SCHEMA, LIVE_TABLE, 1, 2, 3);
        assertNull(tableRow(LIVE_TABLE));

        dsl.execute("CREATE VIEW " + PUBLIC_SCHEMA + "." + VIEW_NAME + " AS SELECT 1 AS id");
        setTableLockSettings(PUBLIC_SCHEMA, VIEW_NAME, 4, 5, 6);

        LockSettingsOrphansRecord view = tableRow(VIEW_NAME);
        assertNotNull(view);
        assertEquals(true, view.getSchemaExists());
        assertEquals(true, view.getRelationExists());
        assertEquals("v", view.getRelationKind());
    }

    private LockSettingsOrphansRecord tableRow(String table) {
        return tableRow(PUBLIC_SCHEMA, table);
    }

    private LockSettingsOrphansRecord tableRow(String schema, String table) {
        return dsl.selectFrom(LOCK_SETTINGS_ORPHANS)
                .where(LOCK_SETTINGS_ORPHANS.LEVEL.eq("table"))
                .and(LOCK_SETTINGS_ORPHANS.SCHEMA_NAME.eq(schema))
                .and(LOCK_SETTINGS_ORPHANS.TABLE_NAME.eq(table))
                .fetchOne();
    }
}
