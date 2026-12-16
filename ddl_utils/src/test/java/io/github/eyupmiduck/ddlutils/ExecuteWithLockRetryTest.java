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

    private static String currentSetting(Connection connection, String setting) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT current_setting('" + setting + "')")) {
            result.next();
            return result.getString(1);
        }
    }

    private static String currentApplicationName(DSLContext context) {
        return context.fetchOne("SELECT current_setting('application_name')")
                .get(0, String.class);
    }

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
     * Inside an explicit transaction that already holds a strong relation lock
     * from an earlier helper, the runner makes one attempt instead of retrying
     * for the full budget while holding that earlier lock. The second call
     * fails with 55P03 in about one lock timeout, reports one attempt, and the
     * whole transaction can roll back cleanly.
     */
    @Test
    void retriesAreSkippedWhenTheTransactionAlreadyHoldsAStrongLock() throws Exception {
        String secondTable = "execute_with_lock_retry_second";
        dsl.execute("CREATE TABLE " + PUBLIC_SCHEMA + "." + secondTable + " (id int)");
        try (Connection holder = openTestConnection()) {
            int holderPid = holdAccessShareLock(holder, secondTable);
            awaitAccessShareLockHeld(secondTable, holderPid);

            long started = System.nanoTime();
            DataAccessException failure = assertThrows(DataAccessException.class,
                    () -> dsl.transaction(configuration -> {
                        DSLContext tx = DSL.using(configuration);
                        Routines.executeWithLockRetry(tx.configuration(),
                                "ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE + " ADD COLUMN first_col int",
                                "first-in-tx", 100, 10, 5000);
                        Routines.executeWithLockRetry(tx.configuration(),
                                "ALTER TABLE " + PUBLIC_SCHEMA + "." + secondTable
                                        + " ADD COLUMN blocked int",
                                "second-in-tx", 100, 10, 5000);
                    }));
            long elapsed = (System.nanoTime() - started) / 1_000_000;

            assertEquals("55P03", failure.sqlState());
            assertTrue(elapsed < 1500,
                    () -> "the later call must make one attempt instead of holding the earlier lock for "
                            + "the 5 s budget; took " + elapsed + " ms");
            String message = failure.getMessage();
            assertNotNull(message);
            assertTrue(message.contains("after 1 attempt(s)"),
                    () -> "the retrying call must make only one attempt: " + message);
            assertTrue(message.contains("already holds a strong relation lock"),
                    () -> "the hint should explain why no retry happened: " + message);
            assertFalse(hasColumn(PUBLIC_SCHEMA, secondTable, "blocked"),
                    "the rolled-back transaction must leave the second table unchanged");
        } finally {
            dsl.execute("DROP TABLE IF EXISTS " + PUBLIC_SCHEMA + "." + secondTable);
        }

        assertFalse(hasColumn(PUBLIC_SCHEMA, TABLE, "first_col"));
    }

    /**
     * The budget-exhausted 55P03 keeps the original server error in DETAIL and
     * adds a HINT pointing at the blocking-session and settings inspection
     * tools, instead of discarding the last attempt's cause.
     */
    @Test
    void budgetExhaustionKeepsLastErrorDetailAndHint() throws Exception {
        try (Connection other = openTestConnection()) {
            int holderPid = holdAccessShareLock(other, TABLE);
            awaitAccessShareLockHeld(TABLE, holderPid);

            DataAccessException failure = assertThrows(DataAccessException.class,
                    () -> Routines.executeWithLockRetry(
                            dsl.configuration(),
                            "ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE + " ADD COLUMN detailed int",
                            "detail-context", 100, 100, 300));

            assertEquals("55P03", failure.sqlState());
            String serverMessage = failure.getMessage();
            assertNotNull(serverMessage);
            assertTrue(serverMessage.contains("canceling statement due to lock timeout"),
                    () -> "DETAIL must keep the last attempt's original error: " + serverMessage);
            assertTrue(serverMessage.contains("Detail:"),
                    () -> "the error must carry a DETAIL section: " + serverMessage);
            assertTrue(serverMessage.contains("Hint:"),
                    () -> "the error must carry a HINT section: " + serverMessage);
            assertTrue(serverMessage.contains("pg_blocking_pids(pg_backend_pid())"),
                    () -> "HINT must point at pg_blocking_pids: " + serverMessage);
            assertTrue(serverMessage.contains("explain_lock_settings"),
                    () -> "HINT must point at explain_lock_settings: " + serverMessage);
        }

        assertFalse(hasColumn(PUBLIC_SCHEMA, TABLE, "detailed"));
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

    /**
     * Cancelling the backend while it is sleeping between attempts stops the
     * loop promptly with query_canceled (57014), leaves the table unchanged and
     * restores the session's lock_timeout and application_name.
     */
    @Test
    void cancelDuringSleepStopsPromptlyAndRestoresSettings() throws Exception {
        try (Connection other = openTestConnection()) {
            int holderPid = holdAccessShareLock(other, TABLE);
            awaitAccessShareLockHeld(TABLE, holderPid);

            try (Connection worker = openTestConnection()) {
                executeStatement(worker, "SET application_name = 'caller-app'");
                executeStatement(worker, "SET lock_timeout = '7s'");
                int workerPid = backendPid(worker);

                ExecutorService pool = Executors.newSingleThreadExecutor();
                try {
                    Future<Throwable> future = pool.submit(() -> {
                        try {
                            Routines.executeWithLockRetry(
                                    DSL.using(worker, SQLDialect.POSTGRES).configuration(),
                                    "ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE
                                            + " ADD COLUMN canceled int",
                                    "cancel-sleep", 50, 2000, 30000);
                            return null;
                        } catch (Throwable failure) {
                            return failure;
                        }
                    });

                    awaitSleeping(workerPid);
                    long cancelStarted = System.nanoTime();
                    assertTrue(cancelBackend(workerPid), "pg_cancel_backend should signal the worker");
                    Throwable failure = future.get(5, TimeUnit.SECONDS);
                    long cancelElapsed = (System.nanoTime() - cancelStarted) / 1_000_000;

                    assertNotNull(failure, "the cancelled call must fail");
                    assertEquals("57014", sqlState(failure),
                            () -> "cancelling the sleeping loop must surface query_canceled: " + failure);
                    assertTrue(cancelElapsed < 1500,
                            () -> "cancellation should stop the sleep promptly; took " + cancelElapsed + " ms");
                    assertFalse(hasColumn(PUBLIC_SCHEMA, TABLE, "canceled"));
                    assertEquals("7s", currentSetting(worker, "lock_timeout"));
                    assertEquals("caller-app", currentSetting(worker, "application_name"));
                } finally {
                    pool.shutdownNow();
                }
            }
        }
    }

    /**
     * A statement_timeout that fires during the retry sleep stops the loop with
     * 57014 instead of letting the sleep finish or retrying, and restores the
     * session's transaction-local GUCs.
     */
    @Test
    void statementTimeoutDuringSleepStopsTheLoop() throws Exception {
        try (Connection other = openTestConnection()) {
            int holderPid = holdAccessShareLock(other, TABLE);
            awaitAccessShareLockHeld(TABLE, holderPid);

            try (Connection worker = openTestConnection()) {
                executeStatement(worker, "SET application_name = 'caller-app'");
                executeStatement(worker, "SET lock_timeout = '7s'");
                executeStatement(worker, "SET statement_timeout = '300ms'");

                long started = System.nanoTime();
                DataAccessException failure = assertThrows(DataAccessException.class,
                        () -> Routines.executeWithLockRetry(
                                DSL.using(worker, SQLDialect.POSTGRES).configuration(),
                                "ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE + " ADD COLUMN timeouted int",
                                "statement-timeout", 50, 2000, 30000));
                long elapsed = (System.nanoTime() - started) / 1_000_000;

                assertEquals("57014", failure.sqlState());
                assertTrue(elapsed < 1500,
                        () -> "statement_timeout should cancel the sleep promptly; took " + elapsed + " ms");
                assertFalse(hasColumn(PUBLIC_SCHEMA, TABLE, "timeouted"));
                assertEquals("7s", currentSetting(worker, "lock_timeout"));
                assertEquals("caller-app", currentSetting(worker, "application_name"));
            }
        }
    }

    /**
     * A deadlock_detected error raised while executing the statement propagates
     * without being retried: the call fails with 40P01 well before the long
     * retry budget and leaves the table unchanged.
     */
    @Test
    void deadlockErrorPropagatesWithoutRetry() throws Exception {
        installFaultTrigger("40P01", "injected deadlock victim");
        try {
            long started = System.nanoTime();
            DataAccessException failure = assertThrows(DataAccessException.class,
                    () -> Routines.executeWithLockRetry(
                            dsl.configuration(),
                            "ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE + " ADD COLUMN deadlocked int",
                            "deadlock-injection", 100, 10, 5000));
            long elapsed = (System.nanoTime() - started) / 1_000_000;

            assertEquals("40P01", failure.sqlState());
            assertTrue(failure.getMessage().contains("injected deadlock victim"),
                    () -> "the original error must propagate: " + failure.getMessage());
            assertFalse(failure.getMessage().contains("attempt(s)"),
                    () -> "a deadlock must not be converted into a retry-budget error: " + failure.getMessage());
            assertTrue(elapsed < 2000,
                    () -> "a deadlock must propagate immediately, not retry; took " + elapsed + " ms");
            assertFalse(hasColumn(PUBLIC_SCHEMA, TABLE, "deadlocked"));
        } finally {
            dropFaultTrigger();
        }

        Routines.executeWithLockRetry(dsl.configuration(),
                "ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE + " ADD COLUMN deadlocked int",
                "deadlock-injection", 100, 10, 5000);
        assertTrue(hasColumn(PUBLIC_SCHEMA, TABLE, "deadlocked"),
                "after removing the injecting event trigger the call must re-run cleanly");
    }

    /**
     * A raising event trigger fails the DDL with its own error code and is not
     * retried; after removing the trigger the same call succeeds.
     */
    @Test
    void raisingEventTriggerPropagatesAndReRunSucceeds() throws Exception {
        installFaultTrigger("P0001", "injected event trigger failure");
        try {
            long started = System.nanoTime();
            DataAccessException failure = assertThrows(DataAccessException.class,
                    () -> Routines.executeWithLockRetry(
                            dsl.configuration(),
                            "ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE + " ADD COLUMN trigger_blocked int",
                            "event-trigger", 100, 10, 5000));
            long elapsed = (System.nanoTime() - started) / 1_000_000;

            assertEquals("P0001", failure.sqlState());
            assertTrue(failure.getMessage().contains("injected event trigger failure"),
                    () -> "the event trigger error must propagate: " + failure.getMessage());
            assertFalse(failure.getMessage().contains("attempt(s)"),
                    () -> "an event trigger error must not be retried: " + failure.getMessage());
            assertTrue(elapsed < 2000,
                    () -> "an event trigger error must fail immediately; took " + elapsed + " ms");
            assertFalse(hasColumn(PUBLIC_SCHEMA, TABLE, "trigger_blocked"));
        } finally {
            dropFaultTrigger();
        }

        Routines.executeWithLockRetry(dsl.configuration(),
                "ALTER TABLE " + PUBLIC_SCHEMA + "." + TABLE + " ADD COLUMN trigger_blocked int",
                "event-trigger", 100, 10, 5000);
        assertTrue(hasColumn(PUBLIC_SCHEMA, TABLE, "trigger_blocked"),
                "after removing the event trigger the call must re-run cleanly");
    }

    private void installFaultTrigger(String sqlState, String message) throws Exception {
        executeAsSuperuser("DROP EVENT TRIGGER IF EXISTS ddl_utils_test_fault");
        dsl.execute("DROP FUNCTION IF EXISTS public.ddl_utils_test_fault()");
        dsl.execute("CREATE FUNCTION public.ddl_utils_test_fault() RETURNS event_trigger "
                + "LANGUAGE plpgsql AS $$ BEGIN "
                + "IF tg_tag = 'ALTER TABLE' THEN "
                + "RAISE EXCEPTION '" + message.replace("'", "''") + "' USING ERRCODE = '" + sqlState + "'; "
                + "END IF; END $$");
        executeAsSuperuser("CREATE EVENT TRIGGER ddl_utils_test_fault "
                + "ON ddl_command_start EXECUTE FUNCTION public.ddl_utils_test_fault()");
    }

    private void dropFaultTrigger() throws Exception {
        try {
            executeAsSuperuser("DROP EVENT TRIGGER IF EXISTS ddl_utils_test_fault");
        } finally {
            dsl.execute("DROP FUNCTION IF EXISTS public.ddl_utils_test_fault()");
        }
    }

    private void awaitSleeping(int workerPid) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var row = dsl.fetchOne(
                    "SELECT wait_event FROM pg_catalog.pg_stat_activity WHERE pid = ?", workerPid);
            String waitEvent = row == null ? null : row.get("wait_event", String.class);
            if ("PgSleep".equals(waitEvent)) {
                return;
            }
            Thread.sleep(20);
        }
        fail("the worker did not enter pg_sleep");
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
