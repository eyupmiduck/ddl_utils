package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies deterministically that the {@code ddl_utils.add_foreign_key} wrapper
 * pre-locks both tables in OID order before the {@code ALTER TABLE}: with the
 * lower-OID referenced table blocked, the wrapper waits on it without holding
 * any lock on the higher-OID source table, which is what prevents reciprocal
 * calls from deadlocking.
 */
class ForeignKeyPreLockTest extends PostgresTestBase {

    private static final String LEFT = "fk_pre_lock_left";
    private static final String RIGHT = "fk_pre_lock_right";
    private static final String FORWARD = "fk_left_to_right";
    private static final String REVERSE = "fk_right_to_left";
    private static final String WORKER_STATEMENT_TIMEOUT = "15s";

    @BeforeEach
    void createTables() {
        createTestTable(LEFT, "id int PRIMARY KEY, right_id int");
        createTestTable(RIGHT, "id int PRIMARY KEY, left_id int");
        assertTrue(relationOid(PUBLIC_SCHEMA + "." + LEFT)
                        < relationOid(PUBLIC_SCHEMA + "." + RIGHT),
                "LEFT must have the lower OID for the ordering assertion");
        setTableLockSettings(PUBLIC_SCHEMA, LEFT, DISTINCT_DDL_LOCK_TIMEOUT,
                DISTINCT_SLEEP_TIME, DISTINCT_STATEMENT_DURATION);
        setTableLockSettings(PUBLIC_SCHEMA, RIGHT, DISTINCT_DDL_LOCK_TIMEOUT,
                DISTINCT_SLEEP_TIME, DISTINCT_STATEMENT_DURATION);
    }

    @AfterEach
    void dropTables() {
        clearTableLockSettings(PUBLIC_SCHEMA, LEFT);
        clearTableLockSettings(PUBLIC_SCHEMA, RIGHT);
        // Drop the keys first: one of them may depend on the other table, and a
        // failed test may leave only one in place.
        dropConstraintIfExists(LEFT, FORWARD);
        dropConstraintIfExists(RIGHT, REVERSE);
        dropTestTable(LEFT);
        dropTestTable(RIGHT);
    }

    /**
     * A wrapper add_foreign_key call with the referenced lower-OID table locked
     * waits on that lower table first and never acquires a granted lock on the
     * higher-OID source table; it gives up with 55P03 within the distinct
     * budget and succeeds once the blocker is released.
     */
    @Test
    void addForeignKeyPreLocksBothTablesInOidOrder() throws Exception {
        try (Connection holder = openTestConnection();
             Connection worker = openConnectionWithStatementTimeout(WORKER_STATEMENT_TIMEOUT)) {
            int holderPid = holdTableLock(holder, PUBLIC_SCHEMA + "." + LEFT, "ACCESS EXCLUSIVE");
            awaitTableLockHeld(PUBLIC_SCHEMA + "." + LEFT, "AccessExclusiveLock", holderPid);

            int workerPid = backendPid(worker);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<Throwable> future = pool.submit(() -> {
                    try {
                        addForeignKey(worker, RIGHT, REVERSE, "left_id", LEFT);
                        return null;
                    } catch (Throwable failure) {
                        return failure;
                    }
                });

                awaitWaitingOnRelation(workerPid, LEFT);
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
                        """, workerPid, PUBLIC_SCHEMA, RIGHT)).get(0, Boolean.class);
                assertNotEquals(Boolean.TRUE, holdsHigher, "the higher-OID source table must not be locked while waiting on the lower-OID table");

                Throwable failure = future.get(5, TimeUnit.SECONDS);
                assertNotNull(failure, "the blocked pre-lock must exhaust its budget");
                assertEquals("55P03", sqlState(failure));
                assertNoRelationLocks(workerPid,
                        PUBLIC_SCHEMA + "." + LEFT,
                        PUBLIC_SCHEMA + "." + RIGHT);
                assertFalse(constraintExists(PUBLIC_SCHEMA, RIGHT, REVERSE));

                holder.rollback();
                addForeignKey(worker, RIGHT, REVERSE, "left_id", LEFT);
                assertTrue(constraintExists(PUBLIC_SCHEMA, RIGHT, REVERSE),
                        "the foreign key should be created once the blocker is released");
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private void addForeignKey(Connection connection, String sourceTable, String name,
                               String sourceColumn, String referencedTable) {
        Routines.addForeignKey(
                DSL.using(connection, SQLDialect.POSTGRES).configuration(),
                PUBLIC_SCHEMA, sourceTable, name, new String[]{sourceColumn},
                PUBLIC_SCHEMA, referencedTable, new String[]{"id"});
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

    private void dropConstraintIfExists(String table, String constraint) {
        dsl.execute("ALTER TABLE IF EXISTS " + PUBLIC_SCHEMA + "." + table
                + " DROP CONSTRAINT IF EXISTS " + constraint);
    }
}
