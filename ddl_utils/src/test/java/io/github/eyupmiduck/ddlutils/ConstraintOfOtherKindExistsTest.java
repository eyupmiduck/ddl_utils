package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Direct tests for {@code ddl_utils_lib.constraint_of_other_kind_exists}: a
 * same-named constraint of a different kind is reported, while the requested
 * kind and a missing name are not.
 */
class ConstraintOfOtherKindExistsTest extends PostgresTestBase {

    private static final String TABLE = "constraint_kind_target";

    @BeforeEach
    void createTable() {
        createTestTable(TABLE, "id int, note text");
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE
                + " ADD CONSTRAINT c_note CHECK (note IS NOT NULL)");
    }

    @AfterEach
    void dropTable() {
        dropTestTable(TABLE);
    }

    /**
     * A CHECK is another kind when the caller asks for a foreign key, but not
     * when it asks for a CHECK.
     */
    @Test
    void reportsDifferentKindOnly() {
        assertEquals(true, otherKind("c_note", "f"));
        assertEquals(false, otherKind("c_note", "c"));
    }

    /**
     * On PostgreSQL 18+, a catalogued NOT NULL constraint (contype 'n') is
     * reported as another kind for CHECK and FOREIGN KEY requests.
     */
    @Test
    void reportsCataloguedNotNullAsDifferentKindOnPg18() {
        Integer version = dsl.fetchOne("SELECT current_setting('server_version_num')::int")
                .get(0, Integer.class);
        if (version == null || version < 180000) {
            return;
        }
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE + " ADD COLUMN mandatory text NOT NULL");
        String name = dsl.fetchOne("""
                SELECT c.conname
                FROM pg_constraint c
                WHERE c.conrelid = ?::regclass AND c.contype = 'n'
                """, PUBLIC_SCHEMA + "." + TABLE).get("conname", String.class);
        assertEquals(true, otherKind(name, "c"));
        assertEquals(true, otherKind(name, "f"));
        assertEquals(false, otherKind(name, "n"));
    }

    /**
     * A missing name is not an other-kind constraint.
     */
    @Test
    void reportsMissingConstraintAsAbsent() {
        assertEquals(false, otherKind("missing", "c"));
    }

    private boolean otherKind(String constraint, String contype) {
        return Routines.constraintOfOtherKindExists(dsl.configuration(),
                PUBLIC_SCHEMA + "." + TABLE, constraint, contype);
    }
}
