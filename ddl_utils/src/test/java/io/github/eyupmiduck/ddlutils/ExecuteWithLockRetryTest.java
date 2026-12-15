package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Direct tests for {@code ddl_utils_lib.execute_with_lock_retry}: it executes a
 * statement and gives up with 55P03 when a conflicting lock outlasts the retry
 * budget.
 */
class ExecuteWithLockRetryTest extends PostgresTestBase {

    private static final String TABLE = "execute_with_lock_retry_target";

    @BeforeEach
    void createTable() {
        createTestTable(TABLE, "id int");
    }

    @AfterEach
    void dropTable() {
        dropTestTable(TABLE);
    }

    /**
     * A statement with no contention is executed.
     */
    @Test
    void executesAStatement() {
        Routines.executeWithLockRetry(dsl.configuration(),
                "ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE + " ADD COLUMN added int",
                "test", DDL_LOCK_TIMEOUT, SLEEP_TIME, STATEMENT_DURATION);

        assertTrue(hasColumn(PUBLIC_SCHEMA, TABLE, "added"));
    }

    /**
     * A held conflicting lock makes the runner exhaust its budget, leave the
     * table unchanged, and report the attempt count and elapsed time.
     */
    @Test
    void givesUpAfterTheLockRetryBudget() throws Exception {
        runWhileTableLocked(TABLE, 2000, () -> {
            DataAccessException failure = assertThrows(DataAccessException.class,
                    () -> Routines.executeWithLockRetry(
                            dsl.configuration(),
                            "ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE + " ADD COLUMN blocked int",
                            "test", 100, 100, 300));

            assertEquals("55P03", failure.sqlState());
            assertTrue(failure.getMessage().contains("attempt(s)"),
                    () -> "the error should report the attempt count: " + failure.getMessage());
            assertTrue(failure.getMessage().contains("retry budget 300 ms"),
                    () -> "the error should report the retry budget: " + failure.getMessage());
        });

        assertFalse(hasColumn(PUBLIC_SCHEMA, TABLE, "blocked"));
    }

    /**
     * With the lock held for the whole call and the distinct settings
     * 50/400/1200, the runner gives up after the expected three or four
     * attempts, reports the context as the message prefix and the actual
     * elapsed time, waits at least the full budget, and leaves the table
     * unchanged. A busy spin (no sleep) or a shrunken budget fails this check.
     */
    @Test
    void givesUpAfterExpectedAttemptsAndReportsContext() throws Exception {
        String context = "distinctive-retry-context";
        try (Connection other = openTestConnection()) {
            int holderPid = holdAccessShareLock(other, TABLE);
            awaitAccessShareLockHeld(TABLE, holderPid);

            long started = System.nanoTime();
            DataAccessException failure = assertThrows(DataAccessException.class,
                    () -> Routines.executeWithLockRetry(
                            dsl.configuration(),
                            "ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE + " ADD COLUMN blocked int",
                            context, 50, 400, 1200));
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

            assertEquals("55P03", failure.sqlState());
            long budgetMillis = 1200;
            assertTrue(elapsedMillis >= budgetMillis,
                    () -> "the call must wait at least the retry budget; elapsed=" + elapsedMillis + " ms");

            String message = failure.getMessage();
            assertNotNull(message);
            Matcher matcher = Pattern.compile(
                    "ERROR: " + Pattern.quote(context)
                            + " after (\\d+) attempt\\(s\\) in (\\d+) ms \\(retry budget 1200 ms\\)")
                    .matcher(message);
            assertTrue(matcher.find(),
                    () -> "the context must prefix the server message after ERROR: " + message);
            int attempts = Integer.parseInt(matcher.group(1));
            int reportedMillis = Integer.parseInt(matcher.group(2));
            assertTrue(attempts >= 3 && attempts <= 4,
                    () -> "expected 3-4 attempts with timeout 50 ms, sleep 400 ms and budget 1200 ms, got "
                            + attempts + ": " + message);
            assertTrue(reportedMillis >= budgetMillis,
                    () -> "reported elapsed time must be at least the budget: " + message);
        }

        assertFalse(hasColumn(PUBLIC_SCHEMA, TABLE, "blocked"),
                "a confident retry failure must leave the table unchanged");
    }

    /**
     * A zero lock_timeout makes one blocking attempt instead of timing out: the
     * call waits for the competing session to release the lock and then
     * succeeds, as documented.
     */
    @Test
    void zeroLockTimeoutWaitsUntilTheLockIsReleased() {
        long started = System.nanoTime();
        runWhileTableLocked(TABLE, 500, () -> Routines.executeWithLockRetry(
                dsl.configuration(),
                "ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE + " ADD COLUMN waited int",
                "zero-timeout", 0, 10, 100));
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

        assertTrue(elapsedMillis >= 400,
                () -> "the zero-timeout call should have waited for the holder; elapsed=" + elapsedMillis + " ms");
        assertTrue(hasColumn(PUBLIC_SCHEMA, TABLE, "waited"));
    }

    /**
     * The runner marks the session in pg_stat_activity while it runs and
     * restores the caller's application_name on success.
     */
    @Test
    void setsAndRestoresApplicationName() throws Exception {
        try (Connection worker = openTestConnection()) {
            executeStatement(worker, "SET application_name = 'original-app'");
            int pid = backendPid(worker);

            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<Void> future = pool.submit(() -> {
                    Routines.executeWithLockRetry(
                            DSL.using(worker, SQLDialect.POSTGRES).configuration(),
                            "SELECT pg_catalog.pg_sleep(1)",
                            "marker-test", DDL_LOCK_TIMEOUT, SLEEP_TIME, STATEMENT_DURATION);
                    return null;
                });

                awaitApplicationName(pid, "ddl_utils:marker-test");
                future.get(30, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }

            assertEquals("original-app", currentApplicationName(worker));
        }
    }

    /**
     * Inside an open caller transaction, the runner restores the caller's
     * application_name on success instead of leaving the ddl_utils marker in
     * place for the rest of the transaction.
     */
    @Test
    void restoresApplicationNameInsideCallerTransaction() {
        dsl.transaction(configuration -> {
            DSLContext tx = DSL.using(configuration);
            tx.execute("SET LOCAL application_name = 'caller-app'");
            Routines.executeWithLockRetry(
                    tx.configuration(),
                    "SELECT 1",
                    "marker-in-transaction", DDL_LOCK_TIMEOUT, SLEEP_TIME, STATEMENT_DURATION);

            assertEquals("caller-app", currentApplicationName(tx));
        });
    }

    /**
     * A 55P03 caught by a nested savepoint also leaves the caller's
     * application_name intact, so the marker does not leak after a failed
     * retrying call.
     */
    @Test
    void restoresApplicationNameAfterFailureCaughtBySavepoint() throws Exception {
        try (Connection other = openTestConnection()) {
            int holderPid = holdAccessShareLock(other, TABLE);
            awaitAccessShareLockHeld(TABLE, holderPid);

            dsl.transaction(configuration -> {
                DSLContext tx = DSL.using(configuration);
                tx.execute("SET LOCAL application_name = 'caller-app'");
                DataAccessException failure = assertThrows(DataAccessException.class,
                        () -> tx.transaction(inner -> Routines.executeWithLockRetry(
                                DSL.using(inner).configuration(),
                                "ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE + " ADD COLUMN blocked int",
                                "marker-failure", 100, 100, 300)));
                assertEquals("55P03", failure.sqlState());
                assertEquals("caller-app", currentApplicationName(tx));
            });
        }

        assertFalse(hasColumn(PUBLIC_SCHEMA, TABLE, "blocked"));
    }

    private static String currentApplicationName(DSLContext context) {
        return context.fetchOne("SELECT current_setting('application_name')")
                .get(0, String.class);
    }

    private void awaitApplicationName(int pid, String expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var row = dsl.fetchOne(
                    "SELECT application_name FROM pg_catalog.pg_stat_activity WHERE pid = ?", pid);
            String actual = row == null ? null : row.get("application_name", String.class);
            if (expected.equals(actual)) {
                return;
            }
            Thread.sleep(10);
        }
        fail("application_name was not set to " + expected);
    }

    private String currentApplicationName(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT current_setting('application_name')")) {
            result.next();
            return result.getString(1);
        }
    }
}
