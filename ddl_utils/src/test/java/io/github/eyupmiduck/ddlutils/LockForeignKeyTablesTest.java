package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests the atomic two-table locking behaviour of
 * {@code ddl_utils_lib.lock_foreign_key_tables}: a timeout on the second lock
 * rolls back the first lock before the sleep, and a deadlock cycle is resolved
 * quickly instead of holding the first table through a long retry budget.
 */
class LockForeignKeyTablesTest extends PostgresTestBase {

    private static final String SOURCE = "lock_fk_tables_source";
    private static final String REFERENCED = "lock_fk_tables_referenced";

    @BeforeEach
    void createTables() {
        createTestTable(SOURCE, "id int PRIMARY KEY, referenced_id int");
        createTestTable(REFERENCED, "id int PRIMARY KEY");
        assertTrue(relationOid(PUBLIC_SCHEMA + "." + SOURCE)
                        < relationOid(PUBLIC_SCHEMA + "." + REFERENCED),
                "the source table must have the lower OID for the ordering assertions");
    }

    @AfterEach
    void dropTables() {
        dropTestTable(SOURCE);
        dropTestTable(REFERENCED);
    }

    /**
     * While the higher-OID table is held, the lower-OID table is released on
     * each failed attempt before the sleep. A writer with a lock timeout shorter
     * than the retry budget therefore gets through between attempts; the old
     * independent retry loop held the lower table's lock for the whole budget.
     */
    @Test
    void failedPairAttemptReleasesTheFirstLockBeforeSleeping() throws Exception {
        try (Connection holder = openTestConnection();
             Connection worker = openTestConnection();
             Connection writer = openTestConnection()) {
            holder.setAutoCommit(false);
            executeStatement(holder, "INSERT INTO " + PUBLIC_SCHEMA + "." + REFERENCED
                    + " (id) VALUES (1)");

            int workerPid = backendPid(worker);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<Throwable> future = pool.submit(() -> {
                    try {
                        lockPair(worker, SOURCE, "share row exclusive", 100, 400, 2000,
                                REFERENCED, "share row exclusive", 100, 400, 2000);
                        return null;
                    } catch (Throwable failure) {
                        return failure;
                    }
                });

                awaitWaitingOnRelation(workerPid, REFERENCED);

                executeStatement(writer, "SET lock_timeout = '800ms'");
                assertDoesNotThrow(() -> executeStatement(writer,
                                "INSERT INTO " + PUBLIC_SCHEMA + "." + SOURCE + " (id) VALUES (1)"),
                        "the lower-OID table must be free between pair-lock attempts");

                Throwable failure = future.get(6, TimeUnit.SECONDS);
                assertNotNull(failure, "the blocked pair lock must exhaust its budget");
                assertEquals("55P03", sqlState(failure));
            } finally {
                pool.shutdownNow();
            }
        }
    }

    /**
     * A deadlock cycle between the pair lock and a competing writer resolves
     * quickly as 40P01 (one participant is aborted) instead of both waiting for
     * the long retry budget and ending in 55P03.
     */
    @Test
    void deadlockCycleResolvesInsteadOfWaitingForTheRetryBudget() throws Exception {
        try (Connection holder = openTestConnection();
             Connection worker = openTestConnection()) {
            holder.setAutoCommit(false);
            executeStatement(holder, "INSERT INTO " + PUBLIC_SCHEMA + "." + REFERENCED
                    + " (id) VALUES (1)");

            int workerPid = backendPid(worker);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<Throwable> future = pool.submit(() -> {
                    try {
                        lockPair(worker, SOURCE, "share row exclusive", 3000, 100, 10000,
                                REFERENCED, "share row exclusive", 3000, 100, 10000);
                        return null;
                    } catch (Throwable failure) {
                        return failure;
                    }
                });

                awaitWaitingOnRelation(workerPid, REFERENCED);

                long started = System.nanoTime();
                Throwable holderFailure = null;
                try {
                    executeStatement(holder, "INSERT INTO " + PUBLIC_SCHEMA + "." + SOURCE
                            + " (id) VALUES (1)");
                } catch (SQLException failure) {
                    holderFailure = failure;
                    holder.rollback();
                }

                Throwable workerFailure = future.get(8, TimeUnit.SECONDS);
                long elapsed = (System.nanoTime() - started) / 1_000_000;
                final Throwable finalWorkerFailure = workerFailure;
                final Throwable finalHolderFailure = holderFailure;

                assertTrue(elapsed < 6000,
                        () -> "the deadlock cycle should resolve within the deadlock timeout, took "
                                + elapsed + " ms");
                assertTrue(finalWorkerFailure != null || finalHolderFailure != null,
                        "one participant of the deadlock cycle must fail");
                if (finalWorkerFailure != null) {
                    assertEquals("40P01", sqlState(finalWorkerFailure),
                            () -> "the pair lock must propagate deadlock_detected, not retry it: "
                                    + finalWorkerFailure);
                }
                if (finalHolderFailure != null) {
                    assertEquals("40P01", sqlState(finalHolderFailure),
                            () -> "the deadlock victim must surface 40P01: " + finalHolderFailure);
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    /**
     * A self-referencing key locks its one table exactly once in the stronger
     * requested mode: add uses SHARE ROW EXCLUSIVE, validate collapses to
     * SHARE UPDATE EXCLUSIVE, and a row-share pair stays ROW SHARE.
     */
    @Test
    void selfReferenceLocksTheTableOnceInTheStrongerMode() {
        assertEquals(List.of("ShareRowExclusiveLock"),
                selfLockModes("share row exclusive", "share row exclusive"));
        assertEquals(List.of("ShareUpdateExclusiveLock"),
                selfLockModes("share update exclusive", "row share"));
        assertEquals(List.of("RowShareLock"),
                selfLockModes("row share", "row share"));
    }

    /**
     * The pair lock always tries the lower-OID table first, regardless of
     * which argument names it. With the lower-OID table blocked, the worker is
     * waiting on it and never holds a granted lock on the higher-OID table.
     */
    @Test
    void locksTheLowerOidTableFirstRegardlessOfArgumentOrder() throws Exception {
        for (boolean reversed : new boolean[]{false, true}) {
            try (Connection holder = openTestConnection();
                 Connection worker = openTestConnection()) {
                int holderPid = holdTableLock(holder, PUBLIC_SCHEMA + "." + SOURCE, "ACCESS EXCLUSIVE");
                awaitTableLockHeld(PUBLIC_SCHEMA + "." + SOURCE, "AccessExclusiveLock", holderPid);

                int workerPid = backendPid(worker);
                ExecutorService pool = Executors.newSingleThreadExecutor();
                try {
                    Future<Throwable> future = pool.submit(() -> {
                        try {
                            if (reversed) {
                                lockPair(worker, REFERENCED, "share row exclusive", 150, 40, 700,
                                        SOURCE, "share row exclusive", 150, 40, 700);
                            } else {
                                lockPair(worker, SOURCE, "share row exclusive", 150, 40, 700,
                                        REFERENCED, "share row exclusive", 150, 40, 700);
                            }
                            return null;
                        } catch (Throwable failure) {
                            return failure;
                        }
                    });

                    awaitWaitingOnRelation(workerPid, SOURCE);
                    Boolean holdsHigher = Objects.requireNonNull(dsl.fetchOne("""
                            SELECT EXISTS (
                                SELECT 1
                                FROM pg_locks l
                                JOIN pg_class c ON c.oid = l.relation
                                JOIN pg_namespace n ON n.oid = c.relnamespace
                                WHERE l.pid = ?
                                  AND l.locktype = 'relation'
                                  AND n.nspname = ?
                                  AND c.relname = ?
                                  AND l.granted
                            )
                            """, workerPid, PUBLIC_SCHEMA, REFERENCED)).get(0, Boolean.class);
                    assertNotEquals(Boolean.TRUE, holdsHigher, () -> "the higher-OID table must not be locked before the lower-OID table"
                            + (reversed ? " (reversed arguments)" : ""));

                    Throwable failure = future.get(5, TimeUnit.SECONDS);
                    assertNotNull(failure);
                    assertEquals("55P03", sqlState(failure));
                } finally {
                    pool.shutdownNow();
                }
            }
        }
    }

    /**
     * Only the explicitly allowed lock modes are accepted; an unknown or
     * write-blocking mode is rejected with 22023 before any lock is taken.
     */
    @Test
    void rejectsModesOutsideTheAllowList() {
        assertSqlState("22023", () -> Routines.lockForeignKeyTables(dsl.configuration(),
                PUBLIC_SCHEMA, SOURCE, "access share", 100, 10, 1000,
                PUBLIC_SCHEMA, REFERENCED, "share row exclusive", 100, 10, 1000));
        assertSqlState("22023", () -> Routines.lockForeignKeyTables(dsl.configuration(),
                PUBLIC_SCHEMA, SOURCE, "share row exclusive", 100, 10, 1000,
                PUBLIC_SCHEMA, REFERENCED, "share", 100, 10, 1000));
    }

    /**
     * Missing relations fall through to PostgreSQL's own LOCK TABLE errors
     * (42P01 for a missing table, 3F000 for a missing schema) rather than a
     * misleading 55P03.
     */
    @Test
    void reportsMissingRelationsWithThePostgresError() {
        assertSqlState("42P01", () -> Routines.lockForeignKeyTables(dsl.configuration(),
                PUBLIC_SCHEMA, "lock_fk_tables_missing", "share row exclusive", 100, 10, 1000,
                PUBLIC_SCHEMA, REFERENCED, "share row exclusive", 100, 10, 1000));
        assertSqlState("42P01", () -> Routines.lockForeignKeyTables(dsl.configuration(),
                PUBLIC_SCHEMA, SOURCE, "share row exclusive", 100, 10, 1000,
                PUBLIC_SCHEMA, "lock_fk_tables_missing", "share row exclusive", 100, 10, 1000));
        assertSqlState("3F000", () -> Routines.lockForeignKeyTables(dsl.configuration(),
                PUBLIC_SCHEMA, SOURCE, "share row exclusive", 100, 10, 1000,
                "lock_fk_tables_missing_schema", REFERENCED, "share row exclusive", 100, 10, 1000));
    }

    private List<String> selfLockModes(String sourceMode, String referencedMode) {
        long tableOid = relationOid(PUBLIC_SCHEMA + "." + SOURCE);
        return dsl.transactionResult(configuration -> {
            DSLContext tx = DSL.using(configuration);
            Routines.lockForeignKeyTables(tx.configuration(),
                    PUBLIC_SCHEMA, SOURCE, sourceMode, 100, 10, 1000,
                    PUBLIC_SCHEMA, SOURCE, referencedMode, 100, 10, 1000);

            return tx.fetch("""
                    SELECT l.mode
                    FROM pg_locks l
                    WHERE l.pid = pg_backend_pid()
                      AND l.locktype = 'relation'
                      AND l.relation = ?
                      AND l.granted
                    ORDER BY l.mode
                    """, tableOid).getValues(0, String.class);
        });
    }

    private void lockPair(Connection connection, String source, String sourceMode,
                          int sourceTimeout, int sourceSleep, int sourceDuration,
                          String referenced, String referencedMode,
                          int referencedTimeout, int referencedSleep, int referencedDuration) {
        Routines.lockForeignKeyTables(DSL.using(connection, SQLDialect.POSTGRES).configuration(),
                PUBLIC_SCHEMA, source, sourceMode, sourceTimeout, sourceSleep, sourceDuration,
                PUBLIC_SCHEMA, referenced, referencedMode,
                referencedTimeout, referencedSleep, referencedDuration);
    }

    private void awaitWaitingOnRelation(int pid, String table) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Boolean waiting = Objects.requireNonNull(dsl.fetchOne("""
                    SELECT EXISTS (
                        SELECT 1
                        FROM pg_locks l
                        JOIN pg_class c ON c.oid = l.relation
                        JOIN pg_namespace n ON n.oid = c.relnamespace
                        WHERE l.pid = ?
                          AND l.locktype = 'relation'
                          AND n.nspname = ?
                          AND c.relname = ?
                          AND NOT l.granted
                    )
                    """, pid, PUBLIC_SCHEMA, table)).get(0, Boolean.class);
            if (Boolean.TRUE.equals(waiting)) {
                return;
            }
            Thread.sleep(20);
        }
        fail("the worker did not wait on " + table);
    }
}
