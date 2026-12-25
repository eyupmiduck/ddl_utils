package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.changelogvalidator.testing.ChangelogTestSupport;
import io.github.eyupmiduck.changelogvalidator.testing.ProjectProfile;
import io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.github.eyupmiduck.ddlutils.jooq.ddl_utils.tables.DatabaseLockSettings.DATABASE_LOCK_SETTINGS;
import static io.github.eyupmiduck.ddlutils.jooq.ddl_utils.tables.GetDatabaseLockSettings.GET_DATABASE_LOCK_SETTINGS;
import static io.github.eyupmiduck.ddlutils.jooq.ddl_utils.tables.GetLockSettings.GET_LOCK_SETTINGS;
import static io.github.eyupmiduck.ddlutils.jooq.ddl_utils.tables.GetSchemaLockSettings.GET_SCHEMA_LOCK_SETTINGS;
import static io.github.eyupmiduck.ddlutils.jooq.ddl_utils.tables.GetTableLockSettings.GET_TABLE_LOCK_SETTINGS;
import static org.junit.jupiter.api.Assertions.*;

/**
 * ddl_utils' PostgreSQL test base: the shared
 * {@link io.github.eyupmiduck.changelogvalidator.testing.PostgresTestBase}
 * configured for the ddl_utils roles, schemas and changelog, plus the
 * ddl_utils lock-settings and {@code ensure_not_null} state helpers. The
 * generic lock, catalog and table helpers are inherited.
 *
 * <p>The shared base starts one container, migrates a template database from
 * the production changelog and clones a private database per test class as the
 * {@code ddl_utils_test} role. The custom image's init script creates the
 * roles and installs {@code plpgsql_check}.
 *
 * <p>Each concrete test method has a 60-second timeout so a stuck lock test
 * fails instead of hanging CI. The timeout is deliberately on this class
 * rather than configured globally: lifecycle setup (container startup,
 * template database migration and the per-class clone) and the upgrade test
 * are not interrupted mid-DDL or mid-download on a slow runner.
 */
@Timeout(60)
abstract class PostgresTestBase extends io.github.eyupmiduck.changelogvalidator.testing.PostgresTestBase {

    /**
     * The per-attempt lock timeout in ms used by tests that call the
     * explicit-settings {@code ddl_utils_lib} helpers.
     */
    protected static final int DDL_LOCK_TIMEOUT = 1000;

    /**
     * The retry sleep in ms used by tests that call the explicit-settings
     * helpers.
     */
    protected static final int SLEEP_TIME = 10;

    /**
     * The statement budget in ms used by tests that call the explicit-settings
     * helpers.
     */
    protected static final int STATEMENT_DURATION = 5000;

    /**
     * Distinct lock timings for settings-wiring contention tests. The three
     * values are deliberately unequal (and different from the database
     * defaults), so swapping two settings or wiring one into the wrong
     * parameter changes the observed retry behaviour.
     */
    protected static final int DISTINCT_DDL_LOCK_TIMEOUT = 150;
    protected static final int DISTINCT_SLEEP_TIME = 40;
    protected static final int DISTINCT_STATEMENT_DURATION = 700;
    protected static final long DISTINCT_GIVE_UP_MILLIS = 2500;

    /**
     * The application schemas managed by this changelog, shared by the tests that
     * enumerate them.
     */
    static final String DDL_UTILS_SCHEMA = "ddl_utils";
    static final String DDL_UTILS_LIB_SCHEMA = "ddl_utils_lib";

    /**
     * The schemas that hold the project's routines, derived from the schema
     * constants so a rename cannot leave an enumeration query inspecting a
     * schema that no longer exists.
     */
    static final List<String> ROUTINE_SCHEMAS = List.of(DDL_UTILS_SCHEMA, DDL_UTILS_LIB_SCHEMA);

    /**
     * The rollback directories that mirror the per-routine function and
     * procedure SQL files, shared by the rollback contract test.
     */
    static final List<String> ROUTINE_ROLLBACK_DIRECTORIES = List.of(
            "db/changelog/changes/functions-rollback",
            "db/changelog/changes/procedures-rollback");

    /**
     * The application role the grant changeset grants EXECUTE to.
     */
    static final String DDL_UTILS_CALLER = "ddl_utils_caller";

    static final String DATABASE_CHANGELOG_TABLE = "ddl_utils_databasechangelog";
    static final String DATABASE_CHANGELOG_LOCK_TABLE = "ddl_utils_databasechangeloglock";

    /**
     * The container configuration, shared by this base and
     * {@link BaselineUpgradeTest} so the two cannot drift (the container's
     * template database is prepared once per JVM from the first class that
     * runs, so an inconsistent configuration would be order-dependent).
     */
    static final String POSTGRES_IMAGE = "ddl-utils-postgres:17-alpine";
    static final String DATABASE = "ddl_utils";
    static final String OWNER_USER = "ddl_utils_owner";
    static final String OWNER_PASSWORD = "ddl_utils_owner";
    static final String TEST_USER = "ddl_utils_test";
    static final String TEST_PASSWORD = "ddl_utils_test";

    /**
     * The one container and changelog configuration, returned by this class and
     * by {@link BaselineUpgradeTest} so the two cannot drift.
     */
    static final Configuration CONFIGURATION = new Configuration(
            DATABASE, OWNER_USER, OWNER_PASSWORD, TEST_USER, TEST_PASSWORD,
            POSTGRES_IMAGE, ChangelogTestSupport.MASTER_RESOURCE,
            DATABASE_CHANGELOG_TABLE, DATABASE_CHANGELOG_LOCK_TABLE, null,
            PostgresTestBase::installProjectExtensions);

    /**
     * The one project profile, shared by this base and every contract so a
     * schema, role or directory rename cannot drift between them.
     */
    static final ProjectProfile PROFILE = ProjectProfile.builder(CONFIGURATION)
            .managedSchemas(DDL_UTILS_SCHEMA, DDL_UTILS_LIB_SCHEMA)
            .routineSchemas(ROUTINE_SCHEMAS)
            .callerRole(DDL_UTILS_CALLER)
            .routineRollbackDirectories(ROUTINE_ROLLBACK_DIRECTORIES)
            .triggerRollbackDirectories("db/changelog/changes/triggers-rollback")
            .roundTripSchemas(DDL_UTILS_SCHEMA, DDL_UTILS_LIB_SCHEMA)
            .build();
    /**
     * The database defaults captured by {@link #deleteDatabaseDefaults}, so
     * {@link #restoreDeletedDatabaseDefaults} can put the row back after the
     * test even when it fails before restoring explicitly.
     */
    private Integer deletedDdlLockTimeout;
    private Integer deletedSleepTime;
    private Integer deletedStatementDuration;

    /**
     * Asserts that a lock-settings row holds the expected values.
     *
     * @param row               the settings row
     * @param ddlLockTimeout    the expected {@code ddl_lock_timeout} in ms
     * @param sleepTime         the expected {@code sleep_time} in ms
     * @param statementDuration the expected {@code statement_duration} in ms
     */
    protected static void assertLockSettings(Record row, int ddlLockTimeout, int sleepTime, int statementDuration) {
        assertEquals(ddlLockTimeout, row.get("ddl_lock_timeout", Integer.class));
        assertEquals(sleepTime, row.get("sleep_time", Integer.class));
        assertEquals(statementDuration, row.get("statement_duration", Integer.class));
    }

    /**
     * Returns the {@code pg_locks.mode} spelling of a lock mode written the way
     * {@code LOCK TABLE} expects it, for example {@code ACCESS SHARE} to
     * {@code AccessShareLock}.
     *
     * @param mode the SQL lock mode
     * @return the pg_locks mode
     */
    private static String lockModeName(String mode) {
        StringBuilder name = new StringBuilder();
        for (String word : mode.trim().split("\\s+")) {
            name.append(Character.toUpperCase(word.charAt(0)))
                    .append(word.substring(1).toLowerCase(Locale.ROOT));
        }
        return name.append("Lock").toString();
    }

    /**
     * Asserts that every listed schema exists and holds at least one function
     * or procedure, so an enumeration query built from the list cannot pass by
     * inspecting nothing.
     *
     * @param dsl     the connection to query the catalog with
     * @param schemas the routine schemas to check
     */
    static void assertRoutineSchemasArePopulated(DSLContext dsl, Collection<String> schemas) {
        assertFalse(schemas.isEmpty(), "at least one routine schema is required");
        for (String schema : schemas) {
            Record row = dsl.fetchOne("""
                    SELECT count(*)::int AS routine_count
                    FROM pg_proc AS p
                    JOIN pg_namespace AS n ON n.oid = p.pronamespace
                    WHERE n.nspname = ? AND p.prokind IN ('f', 'p')
                    """, schema);
            assertNotNull(row, () -> "no routine count returned for schema " + schema);
            Integer routines = row.get("routine_count", Integer.class);
            assertTrue(routines != null && routines > 0,
                    () -> "no routines found in schema " + schema);
        }
    }

    /**
     * Installs the static-analysis extension (compiled into the custom image)
     * so a database has it before the changelog runs. Shared with
     * {@link BaselineUpgradeTest}, whose scratch database needs the same
     * extension.
     *
     * @param admin a superuser connection to the target database
     * @throws SQLException if the extension cannot be installed
     */
    static void installProjectExtensions(Connection admin) throws SQLException {
        try (Statement statement = admin.createStatement()) {
            statement.execute("CREATE EXTENSION IF NOT EXISTS plpgsql_check");
        }
    }

    /**
     * Runs {@code call} while another session holds {@code mode} on {@code table}
     * and asserts it gives up with 55P03 in the lock-settings budget reported in
     * the message. The helper checks the budget's lower bound, the retry budget
     * text, and that the parsed attempt count is consistent with the distinct
     * timeout and sleep values, so a swapped setting or a missing sleep fails
     * instead of passing on the upper bound alone.
     *
     * @param table             the table to lock (as passed to LOCK TABLE)
     * @param mode              the lock mode the competing session holds
     * @param lockTimeout       the per-attempt timeout in ms
     * @param sleepTime         the retry sleep in ms
     * @param statementDuration the retry budget in ms
     * @param maxMillis         the maximum elapsed time allowed
     * @param call              the call expected to give up
     * @return the failure raised by the call
     * @throws SQLException         if the competing connection cannot be opened
     * @throws InterruptedException if waiting for the lock is interrupted
     */
    protected DataAccessException assertGivesUpWithLockSettings(String table, String mode,
                                                                int lockTimeout, int sleepTime,
                                                                int statementDuration,
                                                                long maxMillis, Executable call)
            throws SQLException, InterruptedException {
        try (Connection other = openTestConnection()) {
            int holderPid = holdTableLock(other, table, mode);
            awaitTableLockHeld(table, lockModeName(mode), holderPid);

            long startedAt = System.nanoTime();
            DataAccessException failure = assertThrows(DataAccessException.class, call::execute);
            long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000;

            assertEquals("55P03", failure.sqlState());
            assertTrue(elapsedMillis >= statementDuration,
                    () -> "the call gave up before the retry budget elapsed: elapsed=" + elapsedMillis + " ms");
            assertTrue(elapsedMillis < maxMillis,
                    () -> "the call did not give up within " + maxMillis + " ms; took " + elapsedMillis + " ms");

            String message = failure.getMessage();
            String budgetText = "retry budget " + statementDuration + " ms";
            assertTrue(message != null && message.contains(budgetText),
                    () -> "the error should report the configured retry budget '" + budgetText + "': " + message);
            Matcher matcher = Pattern.compile(
                    "after (\\d+) attempt\\(s\\) in (\\d+) ms \\(retry budget "
                            + statementDuration + " ms\\)").matcher(message);
            assertTrue(matcher.find(),
                    () -> "the error should report the attempts, elapsed time and budget: " + message);

            int attempts = Integer.parseInt(matcher.group(1));
            long step = (long) lockTimeout + sleepTime;
            if (step == 0 && statementDuration > 0) {
                throw new IllegalArgumentException(
                        "lockTimeout and sleepTime cannot both be 0 with a positive statementDuration; "
                                + "the attempt count would never terminate");
            }
            final int expectedAttempts;
            if (step == 0) {
                expectedAttempts = 1;
            } else {
                long required = (long) statementDuration + sleepTime;
                long calculated = (required + step - 1) / step;
                expectedAttempts = (int) Math.max(1L, Math.min(calculated, Integer.MAX_VALUE));
            }
            final int minimumAttempts = Math.max(1, expectedAttempts - 1);
            assertTrue(attempts >= minimumAttempts && attempts <= expectedAttempts,
                    () -> "attempt count " + attempts + " is outside the expected range "
                            + minimumAttempts + ".." + expectedAttempts
                            + " for timeout=" + lockTimeout + " ms, sleep=" + sleepTime
                            + " ms, budget=" + statementDuration + " ms: " + message);
            return failure;
        }
    }

    /**
     * Sets the table's lock settings to the distinct settings values, runs each
     * call while the table is locked, asserts it gives up with the configured
     * budget, and clears the table-level row afterwards.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param mode   the lock mode the competing session holds
     * @param calls  the calls expected to give up with the table settings
     * @throws Exception if any call fails the assertion
     */
    protected void assertGivesUpWithTableLockSettings(String schema, String table, String mode,
                                                      Executable... calls)
            throws Exception {
        if (calls.length == 0) {
            throw new IllegalArgumentException("at least one call is required");
        }
        setTableLockSettings(schema, table, DISTINCT_DDL_LOCK_TIMEOUT, DISTINCT_SLEEP_TIME,
                DISTINCT_STATEMENT_DURATION);
        try {
            for (Executable call : calls) {
                assertGivesUpWithLockSettings(schema + "." + table, mode,
                        DISTINCT_DDL_LOCK_TIMEOUT, DISTINCT_SLEEP_TIME, DISTINCT_STATEMENT_DURATION,
                        DISTINCT_GIVE_UP_MILLIS, call);
            }
        } finally {
            clearTableLockSettings(schema, table);
        }
    }

    /**
     * Runs a convergence no-op call while another session holds ACCESS SHARE on
     * the table, asserting the call succeeds without taking ACCESS EXCLUSIVE.
     * The caller configures a short lock budget so a call that wrongly attempts
     * the ALTER fails with 55P03 instead of hanging.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param call   the no-op call expected to succeed without a table lock
     * @throws Exception if the competing connection cannot be opened
     */
    protected void assertSucceedsWhileTableLocked(String schema, String table, Executable call)
            throws Exception {
        try (Connection other = openTestConnection()) {
            int holderPid = holdTableLock(other, schema + "." + table, "ACCESS SHARE");
            awaitTableLockHeld(schema + "." + table, "AccessShareLock", holderPid);

            assertDoesNotThrow(call::execute,
                    "a convergence no-op must succeed while the table is locked");
        }
    }

    /**
     * Returns whether an index or partitioned index with this name exists in
     * the schema.
     *
     * @param schema the schema name
     * @param index  the index name
     * @return {@code true} when the index exists
     */
    protected boolean indexExists(String schema, String index) {
        return Boolean.TRUE.equals(dsl.fetchValue("""
                SELECT EXISTS (
                    SELECT 1
                    FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = ? AND c.relname = ? AND c.relkind IN ('i', 'I')
                )
                """, schema, index));
    }

    /**
     * Skips the calling test when the server rejects disabling
     * {@code standard_conforming_strings} (PostgreSQL 19 raises 0A000 for
     * non-standard string literals). On PostgreSQL 17 and 18 the setting can be
     * turned off and the test continues.
     */
    protected void assumeStandardConformingStringsCanBeDisabled() {
        boolean supported = false;
        try (Connection connection = openTestConnection()) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                try {
                    statement.execute("SET LOCAL standard_conforming_strings = off");
                    supported = true;
                } catch (SQLException ignored) {
                    // A server that removed non-standard string literals rejects the SET.
                }
            }
        } catch (SQLException e) {
            fail("failed to probe standard_conforming_strings support", e);
        }
        Assumptions.assumeTrue(supported,
                "standard_conforming_strings=off is not supported by this server");
    }

    /**
     * Skips the calling test unless the server is at least the given
     * {@code server_version_num} (for example {@code 180000} for PostgreSQL 18).
     * Using an assumption rather than an early {@code return} makes the gate
     * visible in the test report, so a PostgreSQL 18+-only behaviour is not
     * reported as passing on a PostgreSQL 17 run.
     *
     * @param minimumVersionNum the minimum {@code server_version_num}, inclusive
     */
    protected void assumeServerVersionAtLeast(int minimumVersionNum) {
        Integer version = serverVersionNum();
        Assumptions.assumeTrue(version != null && version >= minimumVersionNum,
                () -> "requires server_version_num >= " + minimumVersionNum
                        + " but the server is " + version);
    }

    /**
     * Skips the calling test unless the server is below the given
     * {@code server_version_num} (for example {@code 200000} to run only on
     * PostgreSQL 19 and earlier).
     *
     * @param upperBoundExclusive the exclusive {@code server_version_num} bound
     */
    protected void assumeServerVersionBelow(int upperBoundExclusive) {
        Integer version = serverVersionNum();
        Assumptions.assumeTrue(version != null && version < upperBoundExclusive,
                () -> "requires server_version_num < " + upperBoundExclusive
                        + " but the server is " + version);
    }

    /**
     * Returns the server's {@code server_version_num}, or {@code null} when the
     * setting is unavailable (which the assume helpers treat as a skip).
     *
     * @return the server version number, or {@code null}
     */
    private Integer serverVersionNum() {
        return dsl.fetchOne("SELECT current_setting('server_version_num')::int")
                .get(0, Integer.class);
    }

    /**
     * Asserts that a gated {@code ensure_*} step gave up with 55P03 within the
     * distinct retry budget, naming the table in the message and taking at
     * least the configured budget.
     *
     * @param tableName the table name expected in the error message
     * @param failure   the step failure, possibly {@code null}
     * @param elapsed   the measured elapsed time in ms
     */
    protected void assertStepGivesUpWithDistinctBudget(String tableName, Throwable failure, long elapsed) {
        assertNotNull(failure, "the held-lock step should have failed");
        assertEquals("55P03", sqlState(failure), () -> "expected lock_not_available: " + failure);
        assertTrue(elapsed >= DISTINCT_STATEMENT_DURATION,
                () -> "the step gave up before the distinct retry budget elapsed: " + elapsed + " ms");
        assertTrue(elapsed < DISTINCT_GIVE_UP_MILLIS,
                () -> "the step did not give up within the distinct budget bound: " + elapsed + " ms");
        String message = failure.getMessage();
        assertNotNull(message);
        assertTrue(message.contains("retry budget " + DISTINCT_STATEMENT_DURATION + " ms"),
                () -> "the error should report the distinct retry budget: " + message);
        assertTrue(message.contains(tableName),
                () -> "the error should name the table " + tableName + ": " + message);
    }

    /**
     * Asserts that the backend holds no relation lock on any of the given
     * tables.
     *
     * @param pid    the backend PID
     * @param tables the schema-qualified table names
     */
    protected void assertNoRelationLocks(int pid, String... tables) {
        if (tables.length == 0) {
            throw new IllegalArgumentException("at least one table is required");
        }
        for (String table : tables) {
            long oid = relationOid(table);
            Boolean locked = dsl.fetchOne("""
                    SELECT EXISTS (
                        SELECT 1
                        FROM pg_locks
                        WHERE pid = ? AND locktype = 'relation' AND relation = ?
                    )
                    """, pid, oid).get(0, Boolean.class);
            assertFalse(Boolean.TRUE.equals(locked),
                    () -> "the failed attempt left a relation lock on " + table + " for pid " + pid);
        }
    }

    /**
     * Runs each call while the table is locked and asserts the call uses the
     * database-level lock settings. The database defaults are temporarily set to
     * the distinct settings values and restored afterwards.
     *
     * @param table the table to lock
     * @param mode  the lock mode the competing session holds
     * @param calls the calls expected to give up with the database settings
     * @throws Exception if any call fails the assertion
     */
    protected void assertGivesUpWithDatabaseLockSettings(String table, String mode, Executable... calls)
            throws Exception {
        if (calls.length == 0) {
            throw new IllegalArgumentException("at least one call is required");
        }
        Record previous = getDatabaseLockSettings();
        try {
            setDatabaseLockSettings(DISTINCT_DDL_LOCK_TIMEOUT, DISTINCT_SLEEP_TIME,
                    DISTINCT_STATEMENT_DURATION);
            for (Executable call : calls) {
                assertGivesUpWithLockSettings(PUBLIC_SCHEMA + "." + table, mode,
                        DISTINCT_DDL_LOCK_TIMEOUT, DISTINCT_SLEEP_TIME, DISTINCT_STATEMENT_DURATION,
                        DISTINCT_GIVE_UP_MILLIS, call);
            }
        } finally {
            restoreDatabaseDefaults(
                    previous.get("ddl_lock_timeout", Integer.class),
                    previous.get("sleep_time", Integer.class),
                    previous.get("statement_duration", Integer.class));
        }
    }

    @Override
    protected ProjectProfile projectProfile() {
        return PROFILE;
    }

    /**
     * Returns the deterministic name of the temporary CHECK constraint the
     * {@code ddl_utils.ensure_not_null} procedure uses for a column, so a test
     * can reproduce the catalog state left by an interrupted run.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param column the column name
     * @return the temporary constraint name
     */
    protected String notNullCheckConstraintName(String schema, String table, String column) {
        String digest = dsl.fetchOne("SELECT substr(md5(? || '.' || ? || '.' || ?), 1, 8)",
                schema, table, column).get(0, String.class);
        // Mirror the procedure: replace non-ASCII characters so the prefix is
        // measured in bytes before it is truncated to 45 characters.
        String prefix = (table + "_" + column + "_not_null").replaceAll("[^A-Za-z0-9_]", "_");
        if (prefix.length() > 45) {
            prefix = prefix.substring(0, 45);
        }
        return prefix + "_" + digest;
    }

    /**
     * Reproduces the catalog state left when {@code ddl_utils.ensure_not_null}
     * committed its first step but the call ended before validation: the
     * temporary CHECK constraint exists but is {@code NOT VALID}.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param column the column name
     */
    protected void simulateNotNullCheckAdded(String schema, String table, String column) {
        dsl.execute("ALTER TABLE " + quoteIdentifier(schema) + "." + quoteIdentifier(table)
                + " ADD CONSTRAINT " + quoteIdentifier(notNullCheckConstraintName(schema, table, column))
                + " CHECK (" + quoteIdentifier(column) + " IS NOT NULL) NOT VALID");
    }

    /**
     * Reproduces the catalog state left when {@code ddl_utils.ensure_not_null}
     * committed its first two steps but the call ended before {@code SET NOT
     * NULL}: the temporary CHECK constraint exists and is valid.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param column the column name
     */
    protected void simulateNotNullCheckValidated(String schema, String table, String column) {
        simulateNotNullCheckAdded(schema, table, column);
        dsl.execute("ALTER TABLE " + quoteIdentifier(schema) + "." + quoteIdentifier(table)
                + " VALIDATE CONSTRAINT " + quoteIdentifier(notNullCheckConstraintName(schema, table, column)));
    }

    /**
     * Returns the advisory-lock key {@code ddl_utils.ensure_not_null} uses, so
     * a test can queue on the same key and pause the procedure between
     * committed steps. The expression mirrors the procedure's key; the gate
     * verifies that the procedure actually waits on it, so a key change fails
     * the test instead of silently removing the interleaving.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param column the column name
     * @return the advisory-lock key
     */
    protected long ensureNotNullLockKey(String schema, String table, String column) {
        return operationLockKey("ddl_utils.ensure_not_null",
                DSL.field("ARRAY[pg_catalog.format('%I.%I', {0}, {1}),"
                                + " pg_catalog.format('%I', {2})]"
                                + "::ddl_utils.non_empty_non_null_text_array",
                        Object.class, schema, table, column));
    }

    /**
     * Returns the advisory-lock key {@code ddl_utils.ensure_check_constraint}
     * uses, so a test can pause that procedure between its committed steps.
     *
     * @param schema the table schema
     * @param table  the table name
     * @return the advisory-lock key
     */
    protected long ensureCheckConstraintLockKey(String schema, String table) {
        return operationLockKey("ddl_utils.ensure_check_constraint",
                DSL.field("ARRAY[pg_catalog.format('%I.%I', {0}, {1})]"
                                + "::ddl_utils.non_empty_non_null_text_array",
                        Object.class, schema, table));
    }

    /**
     * Returns the advisory-lock key {@code ddl_utils.ensure_foreign_key} uses,
     * so a test can pause that procedure between its committed steps.
     *
     * @param schema           the source table schema
     * @param table            the source table name
     * @param referencedSchema the referenced table schema
     * @param referencedTable  the referenced table name
     * @return the advisory-lock key
     */
    protected long ensureForeignKeyLockKey(String schema, String table,
                                           String referencedSchema, String referencedTable) {
        return operationLockKey("ddl_utils.ensure_foreign_key",
                DSL.field("ARRAY[pg_catalog.format('%I.%I', {0}, {1}),"
                                + " pg_catalog.format('%I.%I', {2}, {3})]"
                                + "::ddl_utils.non_empty_non_null_text_array",
                        Object.class, schema, table, referencedSchema, referencedTable));
    }

    /**
     * Computes an operation lock key through the generated routine, keeping the
     * procedure's {@code %I}-formatted identifier keys in SQL so quoted names
     * match exactly.
     *
     * @param context the routine context
     * @param keys    the SQL expression producing the key array
     * @return the advisory-lock key
     */
    private long operationLockKey(String context, Field<Object> keys) {
        return dsl.fetchValue(
                io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines.operationLockKey(
                        DSL.val(context), keys));
    }

    /**
     * Returns the number of temporary NOT NULL proof CHECK constraints for a
     * column. Only CHECK constraints count: PostgreSQL 18+ also records the
     * column's NOT NULL as a {@code pg_constraint} row. The count comes from a
     * single aggregate row, so a missing or NULL count is a broken helper, not
     * an empty result, and raises instead of returning a sentinel.
     *
     * @param schema the table schema
     * @param table  the table name
     * @param column the column name
     * @return the number of matching constraints
     */
    protected int notNullProofConstraintCount(String schema, String table, String column) {
        Record row = dsl.fetchOne(
                """
                        SELECT count(*)::int AS constraint_count
                        FROM pg_constraint
                        WHERE conrelid = (SELECT oid FROM pg_class WHERE relname = ?
                                            AND relnamespace = (SELECT oid FROM pg_namespace WHERE nspname = ?))
                            AND contype = 'c'
                            AND conname = ?
                        """,
                table, schema, notNullCheckConstraintName(schema, table, column));
        assertNotNull(row, () -> "no NOT NULL proof constraint count for " + schema + "." + table + "." + column);
        Integer count = row.get("constraint_count", Integer.class);
        assertNotNull(count, () -> "NULL NOT NULL proof constraint count for " + schema + "." + table + "." + column);
        return count;
    }

    /**
     * Sets the table-level lock settings.
     *
     * @param schema      the table schema
     * @param table       the table name
     * @param lockTimeout the per-attempt lock timeout in ms
     * @param sleepTime   the retry sleep in ms
     * @param duration    the statement budget in ms
     */
    protected void setTableLockSettings(String schema, String table, Integer lockTimeout,
                                        Integer sleepTime, Integer duration) {
        Routines.setTableLockSettings(dsl.configuration(), schema, table, lockTimeout, sleepTime, duration);
    }

    /**
     * Clears the table-level lock settings.
     *
     * @param schema the table schema
     * @param table  the table name
     */
    protected void clearTableLockSettings(String schema, String table) {
        Routines.clearTableLockSettings(dsl.configuration(), schema, table);
    }

    /**
     * Returns the table-level settings row, or {@code null} when there is none.
     *
     * @param schema the table schema
     * @param table  the table name
     * @return the settings row, or {@code null}
     */
    protected Record getTableLockSettings(String schema, String table) {
        return dsl.selectFrom(GET_TABLE_LOCK_SETTINGS.call(schema, table)).fetchOne();
    }

    /**
     * Sets the schema-level lock settings.
     *
     * @param schema      the schema name
     * @param lockTimeout the per-attempt lock timeout in ms
     * @param sleepTime   the retry sleep in ms
     * @param duration    the statement budget in ms
     */
    protected void setSchemaLockSettings(String schema, Integer lockTimeout,
                                         Integer sleepTime, Integer duration) {
        Routines.setSchemaLockSettings(dsl.configuration(), schema, lockTimeout, sleepTime, duration);
    }

    /**
     * Clears the schema-level lock settings.
     *
     * @param schema the schema name
     */
    protected void clearSchemaLockSettings(String schema) {
        Routines.clearSchemaLockSettings(dsl.configuration(), schema);
    }

    /**
     * Returns the schema-level settings row, or {@code null} when there is none.
     *
     * @param schema the schema name
     * @return the settings row, or {@code null}
     */
    protected Record getSchemaLockSettings(String schema) {
        return dsl.selectFrom(GET_SCHEMA_LOCK_SETTINGS.call(schema)).fetchOne();
    }

    /**
     * Sets the database-level lock settings.
     *
     * @param lockTimeout the per-attempt lock timeout in ms
     * @param sleepTime   the retry sleep in ms
     * @param duration    the statement budget in ms
     */
    protected void setDatabaseLockSettings(Integer lockTimeout, Integer sleepTime, Integer duration) {
        Routines.setDatabaseLockSettings(dsl.configuration(), lockTimeout, sleepTime, duration);
    }

    /**
     * Returns the database-level settings row.
     *
     * @return the settings row
     */
    protected Record getDatabaseLockSettings() {
        return dsl.selectFrom(GET_DATABASE_LOCK_SETTINGS.call()).fetchOne();
    }

    /**
     * Deletes the singleton database defaults row, for tests that exercise the
     * missing-row path. The row's values are captured and restored
     * automatically after the test, so the cleanup cannot be forgotten; the
     * row must exist first, so a test cannot believe it exercised the
     * missing-row path when the row was already gone.
     */
    protected void deleteDatabaseDefaults() {
        // Read the table directly: ddl_utils.get_database_lock_settings() raises
        // P0002 when the row is missing, so it can never return an empty result
        // and the null guard below would be dead code.
        Record row = dsl.select(DATABASE_LOCK_SETTINGS.DDL_LOCK_TIMEOUT,
                        DATABASE_LOCK_SETTINGS.SLEEP_TIME,
                        DATABASE_LOCK_SETTINGS.STATEMENT_DURATION)
                .from(DATABASE_LOCK_SETTINGS)
                .where(DATABASE_LOCK_SETTINGS.ID.eq(1))
                .fetchOne();
        if (row == null) {
            throw new IllegalStateException(
                    "the database defaults row is already missing; nothing was deleted");
        }
        deletedDdlLockTimeout = row.get(DATABASE_LOCK_SETTINGS.DDL_LOCK_TIMEOUT);
        deletedSleepTime = row.get(DATABASE_LOCK_SETTINGS.SLEEP_TIME);
        deletedStatementDuration = row.get(DATABASE_LOCK_SETTINGS.STATEMENT_DURATION);
        try (Connection connection = openOwnerConnection()) {
            DSL.using(connection, SQLDialect.POSTGRES)
                    .deleteFrom(DATABASE_LOCK_SETTINGS)
                    .where(DATABASE_LOCK_SETTINGS.ID.eq(1))
                    .execute();
        } catch (SQLException e) {
            throw new IllegalStateException("failed to delete the database defaults", e);
        }
    }

    /**
     * Restores the database defaults deleted by {@link #deleteDatabaseDefaults}
     * with the values captured at deletion time. Runs after every test and is a
     * no-op when nothing was deleted, so the delete/restore pair is structural
     * rather than a convention the caller must remember.
     */
    @AfterEach
    void restoreDeletedDatabaseDefaults() {
        Integer ddlLockTimeout = deletedDdlLockTimeout;
        Integer sleepTime = deletedSleepTime;
        Integer statementDuration = deletedStatementDuration;
        deletedDdlLockTimeout = null;
        deletedSleepTime = null;
        deletedStatementDuration = null;
        if (ddlLockTimeout == null || sleepTime == null || statementDuration == null) {
            return;
        }
        restoreDatabaseDefaults(ddlLockTimeout, sleepTime, statementDuration);
    }

    /**
     * Recreates the singleton database defaults row with the given values, for
     * tests that deleted it. A raw INSERT is needed because
     * {@code set_database_lock_settings} raises when the row is missing.
     *
     * @param ddlLockTimeout    the {@code ddl_lock_timeout} to restore
     * @param sleepTime         the {@code sleep_time} to restore
     * @param statementDuration the {@code statement_duration} to restore
     */
    protected void restoreDatabaseDefaults(int ddlLockTimeout, int sleepTime, int statementDuration) {
        try (Connection connection = openOwnerConnection()) {
            DSL.using(connection, SQLDialect.POSTGRES)
                    .insertInto(DATABASE_LOCK_SETTINGS,
                            DATABASE_LOCK_SETTINGS.ID,
                            DATABASE_LOCK_SETTINGS.DDL_LOCK_TIMEOUT,
                            DATABASE_LOCK_SETTINGS.SLEEP_TIME,
                            DATABASE_LOCK_SETTINGS.STATEMENT_DURATION)
                    .values(1, ddlLockTimeout, sleepTime, statementDuration)
                    .onConflict(DATABASE_LOCK_SETTINGS.ID)
                    .doUpdate()
                    .set(DATABASE_LOCK_SETTINGS.DDL_LOCK_TIMEOUT, ddlLockTimeout)
                    .set(DATABASE_LOCK_SETTINGS.SLEEP_TIME, sleepTime)
                    .set(DATABASE_LOCK_SETTINGS.STATEMENT_DURATION, statementDuration)
                    .execute();
        } catch (SQLException e) {
            throw new IllegalStateException("failed to restore the database defaults", e);
        }
    }

    /**
     * Returns the effective settings for a table (table, then schema, then
     * database).
     *
     * @param schema the table schema
     * @param table  the table name
     * @return the settings row
     */
    protected Record getLockSettings(String schema, String table) {
        return dsl.selectFrom(GET_LOCK_SETTINGS.call(schema, table)).fetchOne();
    }
}
