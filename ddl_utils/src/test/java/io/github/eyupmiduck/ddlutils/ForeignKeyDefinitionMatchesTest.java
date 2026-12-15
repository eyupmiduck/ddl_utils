package io.github.eyupmiduck.ddlutils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Direct tests for {@code ddl_utils_lib.foreign_key_definition_matches}: it
 * compares the referenced relation, the column mapping and PostgreSQL's
 * default actions/match/deferrability.
 */
class ForeignKeyDefinitionMatchesTest extends PostgresTestBase {

    private static final String TARGET = "fk_matches_target";
    private static final String REFERENCED = "fk_matches_referenced";
    private static final String OTHER = "fk_matches_other";

    @BeforeEach
    void createTables() {
        createTestTable(REFERENCED, "id int PRIMARY KEY");
        createTestTable(OTHER, "id int PRIMARY KEY");
        createTestTable(TARGET, "parent_id int, other_id int");
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TARGET
                + " ADD CONSTRAINT fk_parent FOREIGN KEY (parent_id) REFERENCES "
                + PUBLIC_SCHEMA + "." + REFERENCED + " (id)");
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TARGET
                + " ADD CONSTRAINT fk_cascade FOREIGN KEY (other_id) REFERENCES "
                + PUBLIC_SCHEMA + "." + REFERENCED + " (id) ON DELETE CASCADE");
    }

    @AfterEach
    void dropTables() {
        dropTestTable(TARGET);
        dropTestTable(REFERENCED);
        dropTestTable(OTHER);
    }

    /**
     * The matching referenced table and column mapping returns true.
     */
    @Test
    void matchesTheStoredDefinition() {
        assertTrue(matches("fk_parent", REFERENCED, "parent_id", "id"));
    }

    /**
     * PostgreSQL 18+ NOT ENFORCED foreign keys are not equivalent to an
     * enforced foreign key even with the same referenced table and columns.
     */
    @Test
    void rejectsNotEnforcedForeignKeyOnPg18() {
        Integer version = dsl.fetchOne("SELECT current_setting('server_version_num')::int")
                .get(0, Integer.class);
        if (version == null || version < 180000) {
            return;
        }
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TARGET
                + " ADD CONSTRAINT fk_not_enforced FOREIGN KEY (parent_id) REFERENCES "
                + PUBLIC_SCHEMA + "." + REFERENCED + " (id) NOT ENFORCED");

        assertFalse(matches("fk_not_enforced", REFERENCED, "parent_id", "id"),
                "a NOT ENFORCED foreign key must not match an enforced request");
    }

    /**
     * PostgreSQL 18+ temporal foreign keys (conperiod) are not equivalent to an
     * ordinary foreign key over the range column, even when the referenced
     * table and column list have the same names.
     */
    @Test
    void rejectsTemporalForeignKeyOnPg18() throws Exception {
        Integer version = dsl.fetchOne("SELECT current_setting('server_version_num')::int")
                .get(0, Integer.class);
        if (version == null || version < 180000) {
            return;
        }
        executeAsSuperuser("CREATE EXTENSION IF NOT EXISTS btree_gist");
        String temporalRef = "fk_matches_temporal_ref";
        String temporalSource = "fk_matches_temporal_source";
        dsl.execute("CREATE TABLE " + PUBLIC_SCHEMA + "." + temporalRef
                + " (id int, valid_at daterange, PRIMARY KEY (id, valid_at WITHOUT OVERLAPS))");
        dsl.execute("CREATE TABLE " + PUBLIC_SCHEMA + "." + temporalSource
                + " (id int, valid_at daterange, CONSTRAINT fk_temporal FOREIGN KEY (id, PERIOD valid_at) "
                + "REFERENCES " + PUBLIC_SCHEMA + "." + temporalRef + " (id, PERIOD valid_at))");
        try {
            Boolean temporalMatches = dsl.fetchOne("""
                    SELECT ddl_utils_lib.foreign_key_definition_matches(
                        ?, ?, 'fk_temporal', ?, ?, ?::ddl_utils.non_empty_non_null_text_array,
                        ?::ddl_utils.non_empty_non_null_text_array)
                    """, PUBLIC_SCHEMA, temporalSource, PUBLIC_SCHEMA, temporalRef,
                    new String[]{"id", "valid_at"}, new String[]{"id", "valid_at"})
                    .get(0, Boolean.class);
            assertEquals(false, temporalMatches,
                    "a temporal foreign key must not match an ordinary foreign key request");
        } finally {
            dsl.execute("DROP TABLE IF EXISTS " + PUBLIC_SCHEMA + "." + temporalSource);
            dsl.execute("DROP TABLE IF EXISTS " + PUBLIC_SCHEMA + "." + temporalRef);
        }
    }

    /**
     * A different source column, referenced table or referential action is a
     * mismatch.
     */
    @Test
    void rejectsDifferentDefinitions() {
        assertFalse(matches("fk_parent", REFERENCED, "other_id", "id"));
        assertFalse(matches("fk_parent", OTHER, "parent_id", "id"));
        assertFalse(matches("fk_cascade", REFERENCED, "other_id", "id"),
                "a non-default ON DELETE action must not match");
    }

    private boolean matches(String constraint, String referencedTable,
                            String sourceColumn, String referencedColumn) {
        return evaluate("ddl_utils_lib.foreign_key_definition_matches('" + PUBLIC_SCHEMA + "', '"
                        + TARGET + "', '" + constraint + "', '" + PUBLIC_SCHEMA + "', '" + referencedTable
                        + "', ARRAY['" + sourceColumn + "']::ddl_utils.non_empty_non_null_text_array, "
                        + "ARRAY['" + referencedColumn + "']::ddl_utils.non_empty_non_null_text_array)",
                Boolean.class);
    }
}
