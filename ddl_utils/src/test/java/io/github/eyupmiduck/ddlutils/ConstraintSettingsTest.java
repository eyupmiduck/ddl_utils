package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the lock-aware constraint wrappers {@code ddl_utils.add_check_constraint},
 * {@code add_foreign_key}, {@code drop_constraint} and {@code rename_constraint}:
 * each resolves the table's lock settings through {@code get_lock_settings} and
 * delegates to the {@code ddl_utils_lib} helper.
 */
class ConstraintSettingsTest extends PostgresTestBase {

    private static final String TARGET = "constraint_settings_target";
    private static final String REFERENCED = "constraint_settings_referenced";

    @BeforeEach
    void createTargetTable() {
        createTestTable(REFERENCED, "id int PRIMARY KEY");
        createTestTable(TARGET, "id int, value int, parent_id int");
    }

    @AfterEach
    void cleanUp() {
        RuntimeException failure = null;
        try {
            clearTableLockSettings(PUBLIC_SCHEMA, TARGET);
        } catch (RuntimeException e) {
            failure = e;
        }
        try {
            dropTestTable(TARGET);
        } catch (RuntimeException e) {
            if (failure != null) {
                failure.addSuppressed(e);
            } else {
                failure = e;
            }
        }
        try {
            dropTestTable(REFERENCED);
        } catch (RuntimeException e) {
            if (failure != null) {
                failure.addSuppressed(e);
            } else {
                failure = e;
            }
        }
        try {
            clearTableLockSettings(PUBLIC_SCHEMA, REFERENCED);
        } catch (RuntimeException e) {
            if (failure != null) {
                failure.addSuppressed(e);
            } else {
                failure = e;
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * add_check_constraint uses the database-level settings: a distinctive
     * database budget is honoured under contention, and the constraint is added
     * once the lock is released.
     */
    @Test
    void addCheckConstraintUsesDatabaseDefaults() throws Exception {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + TARGET + " (value) VALUES (1)");

        assertGivesUpWithDatabaseLockSettings(TARGET, "ACCESS SHARE",
                () -> Routines.addCheckConstraint(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                        "positive", "value > 0"));
        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "positive"),
                "a call that gave up must not have created the constraint");

        Routines.addCheckConstraint(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "positive", "value > 0");

        assertTrue(constraintExists(PUBLIC_SCHEMA, TARGET, "positive"));
    }

    /**
     * The wrappers pass the table-level lock settings to the helpers: the
     * distinct timeout, sleep and budget are reflected in the message and
     * attempt count, so a swapped or miswired setting fails.
     */
    @Test
    void usesTableLockSettings() throws Exception {
        assertGivesUpWithTableLockSettings(PUBLIC_SCHEMA, TARGET, "ACCESS SHARE",
                () -> Routines.addCheckConstraint(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                        "positive", "value > 0"));

        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "positive"),
                "a call that gave up must not have created the constraint");
    }

    /**
     * drop_constraint and rename_constraint use the database-level settings
     * under contention, then drop and rename once the lock is released.
     */
    @Test
    void dropAndRenameUseDatabaseDefaults() throws Exception {
        Routines.addCheckConstraint(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "old_name", "value > 0");

        assertGivesUpWithDatabaseLockSettings(TARGET, "ACCESS SHARE",
                () -> Routines.dropConstraint(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "old_name"));
        assertTrue(constraintExists(PUBLIC_SCHEMA, TARGET, "old_name"),
                "a failed drop must leave the constraint in place");

        assertGivesUpWithDatabaseLockSettings(TARGET, "ACCESS SHARE",
                () -> Routines.renameConstraint(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                        "old_name", "new_name"));
        assertTrue(constraintExists(PUBLIC_SCHEMA, TARGET, "old_name"),
                "a failed rename must leave the old name in place");
        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "new_name"),
                "a failed rename must not create the new name");

        Routines.renameConstraint(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "old_name", "new_name");
        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "old_name"));
        assertTrue(constraintExists(PUBLIC_SCHEMA, TARGET, "new_name"));

        Routines.dropConstraint(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "new_name");
        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "new_name"));
    }

    /**
     * drop_constraint and rename_constraint pass the table-level lock settings
     * to the helpers; a held ACCESS SHARE lock makes each give up within the
     * distinct table budget.
     */
    @Test
    void dropAndRenameUseTableLockSettings() throws Exception {
        Routines.addCheckConstraint(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "old_name", "value > 0");

        assertGivesUpWithTableLockSettings(PUBLIC_SCHEMA, TARGET, "ACCESS SHARE",
                () -> Routines.dropConstraint(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "old_name"));
        assertTrue(constraintExists(PUBLIC_SCHEMA, TARGET, "old_name"),
                "a failed drop must leave the constraint in place");

        assertGivesUpWithTableLockSettings(PUBLIC_SCHEMA, TARGET, "ACCESS SHARE",
                () -> Routines.renameConstraint(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                        "old_name", "new_name"));
        assertTrue(constraintExists(PUBLIC_SCHEMA, TARGET, "old_name"),
                "a failed rename must leave the old name in place");
        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "new_name"),
                "a failed rename must not create the new name");
    }

    /**
     * add_foreign_key passes the table-level lock settings to the helper. It
     * takes SHARE ROW EXCLUSIVE, which an ACCESS SHARE lock does not block, so
     * the competing session holds ACCESS EXCLUSIVE. The distinct table budget
     * is honoured.
     */
    @Test
    void addForeignKeyUsesTableLockSettings() throws Exception {
        assertGivesUpWithTableLockSettings(PUBLIC_SCHEMA, TARGET, "ACCESS EXCLUSIVE",
                () -> Routines.addForeignKey(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "fk_parent",
                        new String[]{"parent_id"}, PUBLIC_SCHEMA, REFERENCED, new String[]{"id"}));

        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "fk_parent"),
                "a call that gave up must not have created the foreign key");
    }

    /**
     * add_foreign_key honours the referenced table's lock settings too: the
     * referenced table's distinct budget is honoured while it is locked, even
     * though the source table still uses the default settings.
     */
    @Test
    void addForeignKeyUsesReferencedTableLockSettings() throws Exception {
        assertGivesUpWithTableLockSettings(PUBLIC_SCHEMA, REFERENCED, "ACCESS EXCLUSIVE",
                () -> Routines.addForeignKey(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "fk_parent",
                        new String[]{"parent_id"}, PUBLIC_SCHEMA, REFERENCED, new String[]{"id"}));

        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "fk_parent"),
                "a call that gave up must not have created the foreign key");
    }

    /**
     * Dropping a foreign key resolves the referenced table's own settings too:
     * an ACCESS SHARE lock on the referenced table makes drop_constraint give
     * up within the referenced table's distinct budget while leaving the key in
     * place.
     */
    @Test
    void dropForeignKeyUsesReferencedTableLockSettings() throws Exception {
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TARGET
                + " ADD CONSTRAINT fk_parent FOREIGN KEY (parent_id) REFERENCES "
                + PUBLIC_SCHEMA + "." + REFERENCED + " (id) NOT VALID");

        assertGivesUpWithTableLockSettings(PUBLIC_SCHEMA, REFERENCED, "ACCESS SHARE",
                () -> Routines.dropConstraint(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "fk_parent"));
        assertTrue(constraintExists(PUBLIC_SCHEMA, TARGET, "fk_parent"),
                "a failed drop must leave the foreign key in place");
    }

    /**
     * drop_constraint_if_exists has the same referenced-table budget and lock
     * behaviour for an existing foreign key.
     */
    @Test
    void dropForeignKeyIfExistsUsesReferencedTableLockSettings() throws Exception {
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TARGET
                + " ADD CONSTRAINT fk_parent_if_exists FOREIGN KEY (parent_id) REFERENCES "
                + PUBLIC_SCHEMA + "." + REFERENCED + " (id) NOT VALID");

        assertGivesUpWithTableLockSettings(PUBLIC_SCHEMA, REFERENCED, "ACCESS SHARE",
                () -> Routines.dropConstraintIfExists(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                        "fk_parent_if_exists"));
        assertTrue(constraintExists(PUBLIC_SCHEMA, TARGET, "fk_parent_if_exists"),
                "a failed drop must leave the foreign key in place");
    }

}
