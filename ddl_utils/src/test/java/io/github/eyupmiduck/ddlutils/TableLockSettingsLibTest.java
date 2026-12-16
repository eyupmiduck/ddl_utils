package io.github.eyupmiduck.ddlutils;

import org.jooq.Record;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Direct tests for {@code ddl_utils_lib.table_lock_settings}: it returns the
 * effective table, schema or database settings as one composite and projects
 * each field by name, so a swapped timeout, sleep and budget is detectable.
 */
class TableLockSettingsLibTest extends PostgresTestBase {

    private static final String SCHEMA = "table_lock_settings_lib_schema";
    private static final String TABLE = "table_lock_settings_lib_table";
    private static final int DEFAULT_LOCK_TIMEOUT = 111;
    private static final int DEFAULT_SLEEP_TIME = 222;
    private static final int DEFAULT_STATEMENT_DURATION = 333;
    private static final int SCHEMA_LOCK_TIMEOUT = 444;
    private static final int SCHEMA_SLEEP_TIME = 555;
    private static final int SCHEMA_STATEMENT_DURATION = 666;
    private static final int TABLE_LOCK_TIMEOUT = 777;
    private static final int TABLE_SLEEP_TIME = 888;
    private static final int TABLE_STATEMENT_DURATION = 999;

    @BeforeEach
    void resetBefore() {
        resetLockSettings();
    }

    @AfterEach
    void resetAfter() {
        resetLockSettings();
    }

    /**
     * The direct lib function returns table settings over schema settings over
     * database settings, with every field preserved in its own column.
     */
    @Test
    void projectsEachFieldThroughTheSettingsCascade() {
        restoreDatabaseDefaults(DEFAULT_LOCK_TIMEOUT, DEFAULT_SLEEP_TIME, DEFAULT_STATEMENT_DURATION);
        setSchemaLockSettings(SCHEMA, SCHEMA_LOCK_TIMEOUT, SCHEMA_SLEEP_TIME, SCHEMA_STATEMENT_DURATION);
        setTableLockSettings(SCHEMA, TABLE, TABLE_LOCK_TIMEOUT, TABLE_SLEEP_TIME, TABLE_STATEMENT_DURATION);

        assertLockSettings(settings(SCHEMA, TABLE),
                TABLE_LOCK_TIMEOUT, TABLE_SLEEP_TIME, TABLE_STATEMENT_DURATION);

        clearTableLockSettings(SCHEMA, TABLE);
        assertLockSettings(settings(SCHEMA, TABLE),
                SCHEMA_LOCK_TIMEOUT, SCHEMA_SLEEP_TIME, SCHEMA_STATEMENT_DURATION);

        clearSchemaLockSettings(SCHEMA);
        assertLockSettings(settings(SCHEMA, TABLE),
                DEFAULT_LOCK_TIMEOUT, DEFAULT_SLEEP_TIME, DEFAULT_STATEMENT_DURATION);
    }

    /**
     * With no settings row anywhere, the direct lib function raises the same
     * no_data_found error as {@code get_lock_settings}.
     */
    @Test
    void raisesWhenNoSettingsExist() {
        deleteDatabaseDefaults();
        try {
            assertSqlState("P0002", () -> settings(SCHEMA, TABLE));
        } finally {
            restoreDatabaseDefaults(DEFAULT_LOCK_TIMEOUT, DEFAULT_SLEEP_TIME, DEFAULT_STATEMENT_DURATION);
        }
    }

    private Record settings(String schema, String table) {
        // The composite return type ddl_utils.lock_settings is not generated as a
        // UDT, so jOOQ cannot project its fields from the generated routine.
        Record row = dsl.fetchOne("""
                SELECT ddl_lock_timeout, sleep_time, statement_duration
                FROM ddl_utils_lib.table_lock_settings(?, ?)
                """, schema, table);
        assertNotNull(row, () -> "no settings row returned for " + schema + "." + table);
        return row;
    }

    private void resetLockSettings() {
        restoreDatabaseDefaults(DEFAULT_LOCK_TIMEOUT, DEFAULT_SLEEP_TIME, DEFAULT_STATEMENT_DURATION);
        clearSchemaLockSettings(SCHEMA);
        clearTableLockSettings(SCHEMA, TABLE);
    }
}
