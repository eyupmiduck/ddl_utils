package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils.tables.records.ExplainLockSettingsRecord;
import io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.Objects;

import static io.github.eyupmiduck.ddlutils.jooq.ddl_utils.tables.TableLockSettings.TABLE_LOCK_SETTINGS;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code ddl_utils_lib.rename_table}: it builds a
 * {@code RENAME TO} fragment and applies it through
 * {@code ddl_utils_lib.alter_table}.
 */
class RenameTableTest extends PostgresTestBase {

    private static final String TARGET = "rename_table_target";
    private static final String NEW_NAME = "rename_table_renamed";
    private static final String SWAP_NEW = "rename_table_swap_new";
    private static final String NAME_AT_LIMIT = "n".repeat(63);

    @BeforeEach
    void createTargetTable() {
        createTestTable(TARGET, "id int");
    }

    @AfterEach
    void cleanUp() {
        clearTableLockSettings(PUBLIC_SCHEMA, TARGET);
        clearTableLockSettings(PUBLIC_SCHEMA, NEW_NAME);
        clearTableLockSettings(PUBLIC_SCHEMA, SWAP_NEW);
        clearTableLockSettings(PUBLIC_SCHEMA, NAME_AT_LIMIT);
        dropTestTable(TARGET);
        dropTestTable(NEW_NAME);
        dropTestTable(SWAP_NEW);
        dropTestTable(NAME_AT_LIMIT);
    }

    /**
     * Renames the table; data is preserved.
     */
    @Test
    void renamesTable() {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + TARGET + " (id) VALUES (1)");

        renameTable(TARGET, NEW_NAME);

        assertFalse(tableExists(TARGET));
        assertTrue(tableExists(NEW_NAME));
        Record row = dsl.fetchOne("SELECT id FROM " + PUBLIC_SCHEMA + "." + NEW_NAME);
        assertNotNull(row);
        assertEquals(1, row.get(0, Integer.class), "the renamed table must preserve the original rows");
    }

    /**
     * A table-level lock-settings override moves with the table to the new name,
     * instead of being orphaned under the old name.
     */
    @Test
    void movesTableLockSettingsToNewName() {
        setTableLockSettings(PUBLIC_SCHEMA, TARGET, 10, 20, 30);

        // The lock-aware wrapper (ddl_utils.rename_table) moves the settings;
        // the generic ddl_utils_lib.rename_table tested above does not.
        io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines.renameTable(
                dsl.configuration(), PUBLIC_SCHEMA, TARGET, NEW_NAME);

        assertNull(getTableLockSettings(PUBLIC_SCHEMA, TARGET),
                "the old name must not keep a stale settings row");
        Record settings = getTableLockSettings(PUBLIC_SCHEMA, NEW_NAME);
        assertNotNull(settings);
        assertLockSettings(settings, 10, 20, 30);
        assertFalse(tableExists(TARGET));
        assertTrue(tableExists(NEW_NAME));
    }

    /**
     * A pre-existing settings row for the destination is replaced by the moved
     * values (the procedure raises a NOTICE so the caller can see the collision).
     */
    @Test
    void movesTableLockSettingsToNewNameReplacingDestination() {
        setTableLockSettings(PUBLIC_SCHEMA, TARGET, 10, 20, 30);
        setTableLockSettings(PUBLIC_SCHEMA, NEW_NAME, 100, 200, 300);

        io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines.renameTable(
                dsl.configuration(), PUBLIC_SCHEMA, TARGET, NEW_NAME);

        assertNull(getTableLockSettings(PUBLIC_SCHEMA, TARGET),
                "the old name must not keep a stale settings row");
        Record settings = getTableLockSettings(PUBLIC_SCHEMA, NEW_NAME);
        assertNotNull(settings);
        assertLockSettings(settings, 10, 20, 30);
        assertFalse(tableExists(TARGET));
        assertTrue(tableExists(NEW_NAME));
    }

    /**
     * Renaming a table that has no lock-settings override onto a name with a
     * pre-provisioned row leaves that row untouched: a missing source row makes
     * the settings move a no-op.
     */
    @Test
    void leavesDestinationSettingsWhenSourceHasNone() {
        setTableLockSettings(PUBLIC_SCHEMA, NEW_NAME, 100, 200, 300);

        io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines.renameTable(
                dsl.configuration(), PUBLIC_SCHEMA, TARGET, NEW_NAME);

        assertFalse(tableExists(TARGET));
        assertTrue(tableExists(NEW_NAME));
        assertNull(getTableLockSettings(PUBLIC_SCHEMA, TARGET),
                "a table without an override must not gain a settings row on rename");
        Record settings = getTableLockSettings(PUBLIC_SCHEMA, NEW_NAME);
        assertNotNull(settings);
        assertLockSettings(settings, 100, 200, 300);
    }

    /**
     * A rename-swap moves the tuned settings with the retired table name:
     * after orders -> orders_old and orders_new -> orders, the live orders name
     * falls back to the database defaults while orders_old keeps the override.
     * This pins the documented behaviour (the settings are keyed by name).
     */
    @Test
    void renameSwapLeavesTheLiveNameOnDatabaseDefaults() {
        createTestTable(SWAP_NEW, "id int");
        setTableLockSettings(PUBLIC_SCHEMA, TARGET, 10, 20, 30);

        io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines.renameTable(
                dsl.configuration(), PUBLIC_SCHEMA, TARGET, NEW_NAME);
        io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines.renameTable(
                dsl.configuration(), PUBLIC_SCHEMA, SWAP_NEW, TARGET);

        assertTrue(tableExists(TARGET));
        assertTrue(tableExists(NEW_NAME));
        assertNull(getTableLockSettings(PUBLIC_SCHEMA, TARGET),
                "the live name must not inherit the retired table's override");
        Record retired = getTableLockSettings(PUBLIC_SCHEMA, NEW_NAME);
        assertNotNull(retired);
        assertLockSettings(retired, 10, 20, 30);
        ExplainLockSettingsRecord explained =
                io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines
                        .explainLockSettings(dsl.configuration(), PUBLIC_SCHEMA, TARGET)
                        .getFirst();
        assertEquals("database", explained.getSource());
    }

    /**
     * The settings-row move is bounded by the table's ddl_lock_timeout: while
     * another transaction holds the row lock, the wrapper fails with 55P03
     * within that timeout and the table rename is rolled back, leaving both
     * the table name and its settings row unchanged.
     */
    @Test
    void rejectsRenameWhenSettingsRowIsLocked() throws Exception {
        setTableLockSettings(PUBLIC_SCHEMA, TARGET, 150, 40, 5000);
        try (Connection locker = openOwnerConnection()) {
            locker.setAutoCommit(false);
            DSL.using(locker, SQLDialect.POSTGRES)
                    .update(TABLE_LOCK_SETTINGS)
                    .set(TABLE_LOCK_SETTINGS.DDL_LOCK_TIMEOUT,
                            TABLE_LOCK_SETTINGS.DDL_LOCK_TIMEOUT)
                    .where(TABLE_LOCK_SETTINGS.SCHEMA_NAME.eq(PUBLIC_SCHEMA))
                    .and(TABLE_LOCK_SETTINGS.TABLE_NAME.eq(TARGET))
                    .execute();
            dsl.execute("SET lock_timeout = '3s'");

            long started = System.nanoTime();
            DataAccessException failure = assertThrows(DataAccessException.class,
                    () -> io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines.renameTable(
                            dsl.configuration(), PUBLIC_SCHEMA, TARGET, NEW_NAME));
            long elapsed = (System.nanoTime() - started) / 1_000_000;

            assertEquals("55P03", failure.sqlState());
            assertTrue(elapsed >= 140,
                    () -> "the settings move should have waited for the table's 150 ms timeout, "
                            + "not the 100 ms database default: " + elapsed + " ms");
            assertTrue(elapsed < 1500,
                    () -> "the settings move must use the table lock_timeout, not the table's "
                            + "5000 ms statement_duration or the caller's 3 s: " + elapsed + " ms");
            assertTrue(tableExists(TARGET), "a failed settings move must roll the rename back");
            assertFalse(tableExists(NEW_NAME));
            Record settings = getTableLockSettings(PUBLIC_SCHEMA, TARGET);
            assertNotNull(settings, "the original name must keep its settings row");
            assertLockSettings(settings, 150, 40, 5000);
            locker.rollback();
        } finally {
            dsl.execute("RESET lock_timeout");
        }
    }

    /**
     * A successful wrapper rename restores the caller's lock_timeout instead of
     * leaking the table's timeout into the rest of the caller's transaction.
     */
    @Test
    void restoresCallerLockTimeoutAfterMovingSettings() {
        dsl.transaction(configuration -> {
            DSLContext tx = DSL.using(configuration);
            tx.execute("SET LOCAL lock_timeout = '7s'");
            io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines.renameTable(
                    tx.configuration(), PUBLIC_SCHEMA, TARGET, NEW_NAME);
            assertEquals("7s", Objects.requireNonNull(tx.fetchOne("SELECT current_setting('lock_timeout')")).get(0, String.class));
        });
        assertFalse(tableExists(TARGET));
        assertTrue(tableExists(NEW_NAME));
    }

    /**
     * A new name of exactly 63 bytes (NAMEDATALEN - 1) is accepted by the
     * generic helper, the largest identifier PostgreSQL stores without
     * truncating.
     */
    @Test
    void acceptsNameAtByteLimit() {
        renameTable(TARGET, NAME_AT_LIMIT);

        assertFalse(tableExists(TARGET));
        assertTrue(tableExists(NAME_AT_LIMIT));
    }

    /**
     * The lock-aware wrapper accepts a new name of exactly 63 bytes too, so its
     * settings move does not impose a stricter limit than the helper.
     */
    @Test
    void lockAwareWrapperAcceptsNameAtByteLimit() {
        io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines.renameTable(
                dsl.configuration(), PUBLIC_SCHEMA, TARGET, NAME_AT_LIMIT);

        assertFalse(tableExists(TARGET));
        assertTrue(tableExists(NAME_AT_LIMIT));
    }

    /**
     * A new name longer than NAMEDATALEN - 1 bytes is rejected instead of being
     * silently truncated, and the lock settings stay with the original name.
     */
    @Test
    void rejectsOverLongNewNameWithoutMovingSettings() {
        setTableLockSettings(PUBLIC_SCHEMA, TARGET, 10, 20, 30);
        String tooLong = "n".repeat(64);
        // 32 two-byte characters are 64 bytes: the limit is measured in bytes.
        String multibyte = "é".repeat(32);

        assertSqlState("22023", () -> renameTable(TARGET, tooLong));
        assertSqlState("22023", () -> io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines.renameTable(
                dsl.configuration(), PUBLIC_SCHEMA, TARGET, tooLong));
        assertSqlState("22023", () -> renameTable(TARGET, multibyte));
        assertSqlState("22023", () -> io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines.renameTable(
                dsl.configuration(), PUBLIC_SCHEMA, TARGET, multibyte));

        assertTrue(tableExists(TARGET), "a rejected rename must leave the table name in place");
        Record settings = getTableLockSettings(PUBLIC_SCHEMA, TARGET);
        assertNotNull(settings, "the original name must keep its settings");
        assertLockSettings(settings, 10, 20, 30);
        assertNull(getTableLockSettings(PUBLIC_SCHEMA, tooLong));
    }

    /**
     * A qualified new name is rejected instead of creating a table literally
     * named schema.table in the original schema.
     */
    @Test
    void rejectsQualifiedNewName() {
        assertSqlState("22023", () -> renameTable(TARGET, "other_schema." + NEW_NAME));
        assertTrue(tableExists(TARGET), "a rejected rename must leave the table name in place");

        assertSqlState("22023", () -> io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines.renameTable(
                dsl.configuration(), PUBLIC_SCHEMA, TARGET, "other_schema." + NEW_NAME));
    }

    /**
     * Rejects null arguments through their domains, including the schema, the
     * source table and the new name on the generic helper and the schema, source
     * table and new name on the lock-aware wrapper.
     */
    @Test
    void rejectsNullArguments() {
        assertDomainViolation(() -> renameTable(null, NEW_NAME));
        assertDomainViolation(() -> renameTable(TARGET, null));
        assertDomainViolation(() -> io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines.renameTable(
                dsl.configuration(), null, TARGET, NEW_NAME));
        assertDomainViolation(() -> io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines.renameTable(
                dsl.configuration(), PUBLIC_SCHEMA, null, NEW_NAME));
        assertDomainViolation(() -> io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines.renameTable(
                dsl.configuration(), PUBLIC_SCHEMA, TARGET, null));
        assertDomainViolation(() -> Routines.renameTable(dsl.configuration(), null, TARGET, NEW_NAME,
                DDL_LOCK_TIMEOUT, SLEEP_TIME, STATEMENT_DURATION));
        assertDomainViolation(() -> Routines.renameTable(dsl.configuration(), PUBLIC_SCHEMA, TARGET, NEW_NAME,
                null, SLEEP_TIME, STATEMENT_DURATION));
        assertDomainViolation(() -> Routines.renameTable(dsl.configuration(), PUBLIC_SCHEMA, TARGET, NEW_NAME,
                DDL_LOCK_TIMEOUT, null, STATEMENT_DURATION));
        assertDomainViolation(() -> Routines.renameTable(dsl.configuration(), PUBLIC_SCHEMA, TARGET, NEW_NAME,
                DDL_LOCK_TIMEOUT, SLEEP_TIME, null));

        assertTrue(tableExists(TARGET), "a rejected rename must leave the table in place");
    }

    private void renameTable(String table, String newName) {
        Routines.renameTable(dsl.configuration(), PUBLIC_SCHEMA, table, newName,
                DDL_LOCK_TIMEOUT, SLEEP_TIME, STATEMENT_DURATION);
    }
}
