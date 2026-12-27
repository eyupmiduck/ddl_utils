package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.changelogvalidator.testing.TestResources;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that rolling back the grant changesets keeps every
 * {@code SECURITY DEFINER} routine revoked from {@code PUBLIC}, and that the
 * default-privileges parity rollback does not widen defaults that the
 * migration role has revoked. The grant rollbacks may mirror forward revokes
 * with {@code GRANT ... TO public}, but their net state must never make a
 * definer callable by {@code PUBLIC}.
 */
class SecurityDefinerRollbackTest extends PostgresTestBase {

    private static final String GRANT_ROLLBACK =
            "db/changelog/changes/rollback/999-grant-privileges-rollback.sql";
    private static final String LOCK_SETTINGS_HEALTH_GRANT_ROLLBACK =
            "db/changelog/changes/rollback/999-grant-privileges-for-lock-settings-health-rollback.sql";
    private static final String PARITY_ROLLBACK =
            "db/changelog/changes/rollback/999-default-privileges-parity-rollback.sql";
    private static final String PROBE_ROUTINE = "parity_rollback_probe_routine";
    private static final String PROBE_TYPE = "parity_rollback_probe_type";

    /**
     * The migrated database has seven {@code SECURITY DEFINER} routines; rolling
     * back each grant changeset that touches them must leave none executable by
     * {@code PUBLIC}.
     */
    @Test
    void rollingBackGrantChangesetsKeepsSecurityDefinerRoutinesRevokedFromPublic() throws Exception {
        assertSecurityDefinerRoutinesExist();
        assertNoSecurityDefinerExecutableByPublic();

        executeAsOwner(TestResources.read(GRANT_ROLLBACK));
        assertNoSecurityDefinerExecutableByPublic();

        executeAsOwner(TestResources.read(LOCK_SETTINGS_HEALTH_GRANT_ROLLBACK));
        assertNoSecurityDefinerExecutableByPublic();
    }

    /**
     * The parity rollback is a no-op: it must not restore the global PUBLIC
     * defaults that 999-grant-privileges and 008 revoked, because doing so could
     * widen the migration role's default privileges for a sibling changelog.
     */
    @Test
    void parityRollbackDoesNotWidenPublicDefaults() throws Exception {
        executeAsOwner(TestResources.read(PARITY_ROLLBACK));
        executeAsOwner("CREATE FUNCTION " + PUBLIC_SCHEMA + "." + PROBE_ROUTINE
                + "() RETURNS integer LANGUAGE sql AS 'SELECT 1'");
        executeAsOwner("CREATE TYPE " + PUBLIC_SCHEMA + "." + PROBE_TYPE + " AS ENUM ('a')");
        try {
            Boolean routineExecutable = Objects.requireNonNull(dsl.fetchOne(
                            "SELECT pg_catalog.has_function_privilege(current_user, ?, 'EXECUTE') AS allowed",
                            PUBLIC_SCHEMA + "." + PROBE_ROUTINE + "()"))
                    .get("allowed", Boolean.class);
            Boolean typeUsable = Objects.requireNonNull(dsl.fetchOne(
                            "SELECT pg_catalog.has_type_privilege(current_user, ?, 'USAGE') AS allowed",
                            PUBLIC_SCHEMA + "." + PROBE_TYPE))
                    .get("allowed", Boolean.class);
            assertEquals(Boolean.FALSE, routineExecutable,
                    "the parity rollback must not restore PUBLIC EXECUTE on new routines");
            assertEquals(Boolean.FALSE, typeUsable,
                    "the parity rollback must not restore PUBLIC USAGE on new types");
        } finally {
            executeAsOwner("DROP FUNCTION IF EXISTS " + PUBLIC_SCHEMA + "." + PROBE_ROUTINE + "()");
            executeAsOwner("DROP TYPE IF EXISTS " + PUBLIC_SCHEMA + "." + PROBE_TYPE);
        }
    }

    private void assertSecurityDefinerRoutinesExist() {
        Integer definers = Objects.requireNonNull(dsl.fetchOne("""
                SELECT count(*)::int
                FROM pg_catalog.pg_proc AS p
                JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
                WHERE n.nspname IN (?, ?)
                  AND p.prosecdef
                """, DDL_UTILS_SCHEMA, DDL_UTILS_LIB_SCHEMA)).get(0, Integer.class);
        assertEquals(7, definers,
                "expected the seven documented SECURITY DEFINER routines");
    }

    private void assertNoSecurityDefinerExecutableByPublic() {
        List<String> executable = dsl.fetch("""
                SELECT n.nspname || '.' || p.proname AS routine
                FROM pg_catalog.pg_proc AS p
                JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
                CROSS JOIN LATERAL pg_catalog.aclexplode(
                    COALESCE(p.proacl, pg_catalog.acldefault('f', p.proowner))) AS a
                WHERE n.nspname IN (?, ?)
                  AND p.prosecdef
                  AND a.privilege_type = 'EXECUTE'
                  AND a.grantee = 0
                ORDER BY 1
                """, DDL_UTILS_SCHEMA, DDL_UTILS_LIB_SCHEMA).getValues(0, String.class);
        assertTrue(executable.isEmpty(),
                () -> "SECURITY DEFINER routines executable by PUBLIC: " + executable);
    }

    private void executeAsOwner(String sql) throws Exception {
        try (Connection owner = openOwnerConnection(); Statement statement = owner.createStatement()) {
            statement.execute(sql);
        }
    }
}
