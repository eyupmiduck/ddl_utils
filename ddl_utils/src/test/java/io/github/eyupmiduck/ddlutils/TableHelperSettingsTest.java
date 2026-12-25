package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the lock-aware table-level wrappers
 * {@code ddl_utils.add_primary_key_using_index},
 * {@code add_unique_constraint_using_index} and {@code rename_table}: each
 * resolves the table's lock settings through {@code get_lock_settings} and
 * delegates to the {@code ddl_utils_lib} helper.
 */
class TableHelperSettingsTest extends PostgresTestBase {

    private static final String TARGET = "table_helper_settings_target";
    private static final String REFERENCED = "table_helper_settings_referenced";
    private static final String RENAMED = "table_helper_settings_renamed";

    @BeforeEach
    void createTargetTables() {
        createTestTable(REFERENCED, "id int PRIMARY KEY");
        createTestTable(TARGET, "id int NOT NULL, code text NOT NULL, parent_id int");
    }

    @AfterEach
    void cleanUp() {
        // Run every step and chain the failures: a failed clear or drop must not
        // leak the remaining tables.
        RuntimeException failure = null;
        List<Runnable> cleanups = List.of(
                () -> clearTableLockSettings(PUBLIC_SCHEMA, TARGET),
                () -> dropTestTable(TARGET),
                () -> dropTestTable(REFERENCED),
                () -> dropTestTable(RENAMED));
        for (Runnable cleanup : cleanups) {
            try {
                cleanup.run();
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * add_primary_key_using_index uses the database-level settings: a
     * distinctive database budget is honoured under contention, and the key is
     * attached once the lock is released.
     */
    @Test
    void addPrimaryKeyUsesDatabaseDefaults() throws Exception {
        dsl.execute("CREATE UNIQUE INDEX pk_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (id)");

        assertGivesUpWithDatabaseLockSettings(TARGET, "ACCESS SHARE",
                () -> Routines.addPrimaryKeyUsingIndex(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "pk", "pk_idx"));
        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "pk"),
                "a call that gave up must not have created the primary key");

        Routines.addPrimaryKeyUsingIndex(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "pk", "pk_idx");

        assertEquals("p", constraintType(PUBLIC_SCHEMA, "pk"));
    }

    /**
     * add_unique_constraint_using_index and add_foreign_key use the
     * database-level settings under contention, then add the constraints once
     * the lock is released.
     */
    @Test
    void addUniqueAndForeignKeyUseDatabaseDefaults() throws Exception {
        dsl.execute("CREATE UNIQUE INDEX code_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (code)");

        assertGivesUpWithDatabaseLockSettings(TARGET, "ACCESS SHARE",
                () -> Routines.addUniqueConstraintUsingIndex(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                        "code_uq", "code_idx"));
        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "code_uq"),
                "a call that gave up must not have created the unique constraint");

        assertGivesUpWithDatabaseLockSettings(TARGET, "ACCESS EXCLUSIVE",
                () -> Routines.addForeignKey(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "fk_parent",
                        new String[]{"parent_id"}, PUBLIC_SCHEMA, REFERENCED, new String[]{"id"}));
        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "fk_parent"),
                "a call that gave up must not have created the foreign key");

        Routines.addUniqueConstraintUsingIndex(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "code_uq", "code_idx");
        assertEquals("u", constraintType(PUBLIC_SCHEMA, "code_uq"));

        Routines.addForeignKey(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "fk_parent",
                new String[]{"parent_id"}, PUBLIC_SCHEMA, REFERENCED, new String[]{"id"});
        assertTrue(constraintExists(PUBLIC_SCHEMA, TARGET, "fk_parent"),
                "the foreign key must be created on the target table, not merely somewhere in the schema");
    }

    /**
     * rename_table uses the database-level settings under contention, then
     * renames the table once the lock is released.
     */
    @Test
    void renameTableUsesDatabaseDefaults() throws Exception {
        assertGivesUpWithDatabaseLockSettings(TARGET, "ACCESS SHARE",
                () -> Routines.renameTable(dsl.configuration(), PUBLIC_SCHEMA, TARGET, RENAMED));
        assertTrue(tableExists(TARGET), "a rename that gave up must leave the table name in place");
        assertFalse(tableExists(RENAMED), "a rename that gave up must not create the new name");

        Routines.renameTable(dsl.configuration(), PUBLIC_SCHEMA, TARGET, RENAMED);

        assertTrue(tableExists(RENAMED));
    }

    /**
     * rename_table, add_primary_key_using_index and
     * add_unique_constraint_using_index pass the table-level lock settings to
     * their helpers; the distinct table budget is honoured and each call that
     * gave up leaves the catalog unchanged.
     */
    @Test
    void usesTableLockSettings() throws Exception {
        dsl.execute("CREATE UNIQUE INDEX pk_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (id)");
        dsl.execute("CREATE UNIQUE INDEX code_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (code)");
        setTableLockSettings(PUBLIC_SCHEMA, TARGET, DISTINCT_DDL_LOCK_TIMEOUT, DISTINCT_SLEEP_TIME,
                DISTINCT_STATEMENT_DURATION);

        assertGivesUpWithLockSettings(PUBLIC_SCHEMA + "." + TARGET, "ACCESS SHARE",
                DISTINCT_DDL_LOCK_TIMEOUT, DISTINCT_SLEEP_TIME, DISTINCT_STATEMENT_DURATION,
                DISTINCT_GIVE_UP_MILLIS,
                () -> Routines.renameTable(dsl.configuration(), PUBLIC_SCHEMA, TARGET, RENAMED));
        assertTrue(tableExists(TARGET), "a rename that gave up must leave the table name in place");
        assertFalse(tableExists(RENAMED), "a rename that gave up must not create the new name");

        assertGivesUpWithLockSettings(PUBLIC_SCHEMA + "." + TARGET, "ACCESS SHARE",
                DISTINCT_DDL_LOCK_TIMEOUT, DISTINCT_SLEEP_TIME, DISTINCT_STATEMENT_DURATION,
                DISTINCT_GIVE_UP_MILLIS,
                () -> Routines.addPrimaryKeyUsingIndex(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "pk", "pk_idx"));
        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "pk"),
                "a call that gave up must not have created the primary key");

        assertGivesUpWithLockSettings(PUBLIC_SCHEMA + "." + TARGET, "ACCESS SHARE",
                DISTINCT_DDL_LOCK_TIMEOUT, DISTINCT_SLEEP_TIME, DISTINCT_STATEMENT_DURATION,
                DISTINCT_GIVE_UP_MILLIS,
                () -> Routines.addUniqueConstraintUsingIndex(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                        "code_uq", "code_idx"));
        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "code_uq"),
                "a call that gave up must not have created the unique constraint");
    }

}
