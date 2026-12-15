package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the idempotent convergence functions: destructive drops are no-ops
 * when the object is absent, index attachment is a no-op when the matching
 * constraint already exists, and mismatched constraints or indexes fail
 * instead of being silently accepted.
 */
class ConvergenceTest extends PostgresTestBase {

    private static final String TARGET = "convergence_target";
    private static final String REFERENCED = "convergence_referenced";
    private static final String WORKER_STATEMENT_TIMEOUT = "15s";

    private static void runConcurrently(List<Callable<Void>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        List<Future<Void>> futures = new ArrayList<>();
        try {
            for (Callable<Void> task : tasks) {
                futures.add(pool.submit(task));
            }
            for (Future<Void> future : futures) {
                try {
                    future.get(30, TimeUnit.SECONDS);
                } catch (TimeoutException e) {
                    for (Future<Void> pending : futures) {
                        pending.cancel(true);
                    }
                    fail("a concurrent convergence call did not finish within 30 s", e);
                } catch (ExecutionException e) {
                    fail("a concurrent convergence call failed: " + e.getCause(), e.getCause());
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @BeforeEach
    void createTables() {
        createTestTable(REFERENCED, "id int PRIMARY KEY");
        createTestTable(TARGET, "id int NOT NULL, note text, parent_id int");
    }

    @AfterEach
    void dropTables() {
        // The target is dropped first so a leftover foreign key cannot block it.
        dropTestTable(TARGET);
        dropTestTable(REFERENCED);
    }

    /**
     * A missing column is a no-op, and an existing column is dropped; a second
     * call is also a no-op.
     */
    @Test
    void dropColumnIfExistsDropsAndIsIdempotent() {
        Routines.dropColumnIfExists(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "note");
        assertFalseColumn("note");

        Routines.dropColumnIfExists(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "note");
        assertFalseColumn("note");
    }

    /**
     * The table must exist, so a typo in the table name is not silently
     * treated as a missing column.
     */
    @Test
    void dropColumnIfExistsRejectsMissingTable() {
        assertSqlState("42P01", () -> Routines.dropColumnIfExists(
                dsl.configuration(), PUBLIC_SCHEMA, "no_such_table", "note"));
    }

    /**
     * The wrapper resolves the table's lock settings; a held conflicting lock
     * makes the drop give up on the table budget.
     */
    @Test
    void dropColumnIfExistsUsesTableLockSettings() throws Exception {
        try {
            assertGivesUpWithTableLockSettings(PUBLIC_SCHEMA, TARGET, "ACCESS SHARE",
                    () -> Routines.dropColumnIfExists(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "note"));
        } finally {
            clearTableLockSettings(PUBLIC_SCHEMA, TARGET);
        }
    }

    /**
     * drop_column_if_exists is a true no-op for an absent column: it succeeds
     * without taking a table lock, even while another session holds ACCESS
     * SHARE and a short lock budget would make an ALTER fail with 55P03.
     */
    @Test
    void dropColumnIfExistsNoOpTakesNoLock() throws Exception {
        assertNoOpWhileTableLocked(
                () -> Routines.dropColumnIfExists(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "absent"));
        assertFalseColumn("absent");
    }

    /**
     * drop_constraint_if_exists is a true no-op for an absent constraint: it
     * succeeds while the table is locked instead of attempting ALTER TABLE.
     */
    @Test
    void dropConstraintIfExistsNoOpTakesNoLock() throws Exception {
        assertNoOpWhileTableLocked(
                () -> Routines.dropConstraintIfExists(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                        "absent_constraint"));
    }

    /**
     * add_primary_key_using_index_if_absent is a true no-op when the matching
     * primary key already exists: it succeeds while the table is locked.
     */
    @Test
    void addPrimaryKeyUsingIndexIfAbsentNoOpTakesNoLock() throws Exception {
        dsl.execute("CREATE UNIQUE INDEX target_id_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (id)");
        Routines.addPrimaryKeyUsingIndexIfAbsent(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                "target_pkey", "target_id_idx");

        assertNoOpWhileTableLocked(
                () -> Routines.addPrimaryKeyUsingIndexIfAbsent(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                        "target_pkey", "target_id_idx"));
        assertValidated(PUBLIC_SCHEMA, TARGET, "target_pkey");
    }

    /**
     * add_unique_constraint_using_index_if_absent is a true no-op when the
     * matching unique constraint already exists: it succeeds while the table is
     * locked.
     */
    @Test
    void addUniqueConstraintUsingIndexIfAbsentNoOpTakesNoLock() throws Exception {
        dsl.execute("CREATE UNIQUE INDEX target_note_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (note)");
        Routines.addUniqueConstraintUsingIndexIfAbsent(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                "note_uq", "target_note_idx");

        assertNoOpWhileTableLocked(
                () -> Routines.addUniqueConstraintUsingIndexIfAbsent(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                        "note_uq", "target_note_idx"));
        assertValidated(PUBLIC_SCHEMA, TARGET, "note_uq");
    }

    /**
     * add_unique_constraint_using_index_if_absent bounds its advisory-lock wait
     * by the table's sleep and retry budget: while another session holds the
     * exact operation advisory key, the call gives up with 55P03 within the
     * budget, leaves the constraint absent, and converges after release.
     */
    @Test
    void addUniqueConstraintUsingIndexIfAbsentBoundsAdvisoryWait() throws Exception {
        dsl.execute("CREATE UNIQUE INDEX target_note_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (note)");
        long lockKey = addUniqueConstraintLockKey("target_note_idx");

        setTableLockSettings(PUBLIC_SCHEMA, TARGET, DISTINCT_DDL_LOCK_TIMEOUT,
                DISTINCT_SLEEP_TIME, DISTINCT_STATEMENT_DURATION);
        try (Connection holder = openTestConnection()) {
            holder.setAutoCommit(false);
            DSL.using(holder).fetchOne("SELECT pg_catalog.pg_advisory_xact_lock(?)", lockKey);

            long started = System.nanoTime();
            DataAccessException failure = assertThrows(DataAccessException.class,
                    () -> Routines.addUniqueConstraintUsingIndexIfAbsent(dsl.configuration(),
                            PUBLIC_SCHEMA, TARGET, "note_uq", "target_note_idx"));
            long elapsed = (System.nanoTime() - started) / 1_000_000;

            assertEquals("55P03", failure.sqlState());
            assertTrue(elapsed >= DISTINCT_STATEMENT_DURATION,
                    () -> "the advisory wait gave up before its budget: " + elapsed + " ms");
            assertTrue(elapsed < DISTINCT_GIVE_UP_MILLIS);
            assertTrue(failure.getMessage().contains("retry budget "
                            + DISTINCT_STATEMENT_DURATION + " ms"),
                    () -> "the error should report the configured budget: " + failure.getMessage());
            assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "note_uq"));
            holder.rollback();
        } finally {
            clearTableLockSettings(PUBLIC_SCHEMA, TARGET);
        }

        Routines.addUniqueConstraintUsingIndexIfAbsent(dsl.configuration(),
                PUBLIC_SCHEMA, TARGET, "note_uq", "target_note_idx");
        assertValidated(PUBLIC_SCHEMA, TARGET, "note_uq");
    }

    /**
     * drop_constraint_if_exists resolves the table-level lock settings: the
     * distinct table budget is honoured under contention and the failed drop
     * leaves the constraint in place.
     */
    @Test
    void dropConstraintIfExistsUsesTableLockSettings() throws Exception {
        Routines.addCheckConstraint(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "note_present",
                "note IS NOT NULL");

        assertGivesUpWithTableLockSettings(PUBLIC_SCHEMA, TARGET, "ACCESS SHARE",
                () -> Routines.dropConstraintIfExists(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                        "note_present"));
        assertTrue(constraintExists(PUBLIC_SCHEMA, TARGET, "note_present"));
    }

    /**
     * add_primary_key_using_index_if_absent resolves the table-level lock
     * settings: the distinct table budget is honoured under contention and no
     * primary key is attached on failure.
     */
    @Test
    void addPrimaryKeyUsingIndexIfAbsentUsesTableLockSettings() throws Exception {
        dsl.execute("CREATE UNIQUE INDEX target_id_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (id)");

        assertGivesUpWithTableLockSettings(PUBLIC_SCHEMA, TARGET, "ACCESS SHARE",
                () -> Routines.addPrimaryKeyUsingIndexIfAbsent(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                        "target_pkey", "target_id_idx"));
        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "target_pkey"));
    }

    /**
     * add_unique_constraint_using_index_if_absent resolves the table-level lock
     * settings: the distinct table budget is honoured under contention and no
     * unique constraint is attached on failure.
     */
    @Test
    void addUniqueConstraintUsingIndexIfAbsentUsesTableLockSettings() throws Exception {
        dsl.execute("CREATE UNIQUE INDEX target_note_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (note)");

        assertGivesUpWithTableLockSettings(PUBLIC_SCHEMA, TARGET, "ACCESS SHARE",
                () -> Routines.addUniqueConstraintUsingIndexIfAbsent(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                        "note_uq", "target_note_idx"));
        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "note_uq"));
    }

    /**
     * A missing constraint is a no-op, and an existing constraint is dropped;
     * a second call is also a no-op.
     */
    @Test
    void dropConstraintIfExistsDropsAndIsIdempotent() {
        Routines.addCheckConstraint(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "note_present",
                "note IS NOT NULL");

        Routines.dropConstraintIfExists(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "note_present");
        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "note_present"));

        Routines.dropConstraintIfExists(dsl.configuration(), PUBLIC_SCHEMA, TARGET, "note_present");
        assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "note_present"));
    }

    /**
     * A primary key still referenced by a foreign key fails with 2BP01; after
     * the caller drops the foreign key, the same call succeeds.
     */
    @Test
    void dropConstraintIfExistsKeepsRestrictSemantics() {
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TARGET
                + " ADD CONSTRAINT fk_parent FOREIGN KEY (parent_id) REFERENCES "
                + PUBLIC_SCHEMA + "." + REFERENCED + " (id) NOT VALID");

        assertSqlState("2BP01", () -> Routines.dropConstraintIfExists(
                dsl.configuration(), PUBLIC_SCHEMA, REFERENCED, REFERENCED + "_pkey"));
        assertTrue(constraintExists(PUBLIC_SCHEMA, REFERENCED, REFERENCED + "_pkey"),
                "the dependent key must remain in place");

        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TARGET + " DROP CONSTRAINT fk_parent");
        Routines.dropConstraintIfExists(dsl.configuration(), PUBLIC_SCHEMA, REFERENCED,
                REFERENCED + "_pkey");
        assertFalse(constraintExists(PUBLIC_SCHEMA, REFERENCED, REFERENCED + "_pkey"));
    }

    /**
     * Attaching a primary key from a valid unique index succeeds and a second
     * call is a no-op.
     */
    @Test
    void addPrimaryKeyUsingIndexIfAbsentAttachesAndIsIdempotent() {
        dsl.execute("CREATE UNIQUE INDEX target_id_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (id)");

        Routines.addPrimaryKeyUsingIndexIfAbsent(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                "target_pkey", "target_id_idx");
        assertValidated(PUBLIC_SCHEMA, TARGET, "target_pkey");

        Routines.addPrimaryKeyUsingIndexIfAbsent(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                "target_pkey", "target_id_idx");
        assertValidated(PUBLIC_SCHEMA, TARGET, "target_pkey");
    }

    /**
     * A same-named unique constraint is a different kind, not the requested
     * primary key, and is left untouched.
     */
    @Test
    void addPrimaryKeyUsingIndexIfAbsentRejectsDifferentKind() {
        dsl.execute("CREATE UNIQUE INDEX target_note_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (note)");
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TARGET
                + " ADD CONSTRAINT target_pkey UNIQUE (id)");

        assertSqlState("42710", () -> Routines.addPrimaryKeyUsingIndexIfAbsent(
                dsl.configuration(), PUBLIC_SCHEMA, TARGET, "target_pkey", "target_note_idx"));
        assertTrue(constraintExists(PUBLIC_SCHEMA, TARGET, "target_pkey"),
                "the existing unique constraint must remain untouched");
    }

    /**
     * Attaching a unique constraint from a valid unique index succeeds and a
     * second call is a no-op.
     */
    @Test
    void addUniqueConstraintUsingIndexIfAbsentAttachesAndIsIdempotent() {
        dsl.execute("CREATE UNIQUE INDEX target_note_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (note)");

        Routines.addUniqueConstraintUsingIndexIfAbsent(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                "note_uq", "target_note_idx");
        assertValidated(PUBLIC_SCHEMA, TARGET, "note_uq");

        Routines.addUniqueConstraintUsingIndexIfAbsent(dsl.configuration(), PUBLIC_SCHEMA, TARGET,
                "note_uq", "target_note_idx");
        assertValidated(PUBLIC_SCHEMA, TARGET, "note_uq");
    }

    /**
     * A same-named combined unique constraint is not converged when the caller
     * passes the name of a different live unique index: that request asks for a
     * different index and fails with 42710, leaving both objects untouched.
     */
    @Test
    void addUniqueConstraintUsingIndexIfAbsentRejectsDifferentLiveIndex() {
        dsl.execute("CREATE UNIQUE INDEX target_note_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (note)");
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TARGET
                + " ADD CONSTRAINT target_note_uq UNIQUE (note)");

        assertSqlState("42710", () -> Routines.addUniqueConstraintUsingIndexIfAbsent(
                dsl.configuration(), PUBLIC_SCHEMA, TARGET, "target_note_uq", "target_note_idx"));
        assertTrue(constraintExists(PUBLIC_SCHEMA, TARGET, "target_note_uq"));
        assertTrue(indexExists(PUBLIC_SCHEMA, "target_note_idx"),
                "the different live index must stay unattached");
    }

    /**
     * A same-named primary key is not converged when the requested index name
     * still resolves to a different live unique index: the helper raises 42710
     * and leaves that index unattached.
     */
    @Test
    void addPrimaryKeyUsingIndexIfAbsentRejectsDifferentLiveIndex() {
        dsl.execute("CREATE UNIQUE INDEX target_note_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (note)");
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TARGET
                + " ADD CONSTRAINT target_pkey PRIMARY KEY (id)");

        assertSqlState("42710", () -> Routines.addPrimaryKeyUsingIndexIfAbsent(
                dsl.configuration(), PUBLIC_SCHEMA, TARGET, "target_pkey", "target_note_idx"));
        assertTrue(constraintExists(PUBLIC_SCHEMA, TARGET, "target_pkey"));
        assertTrue(indexExists(PUBLIC_SCHEMA, "target_note_idx"),
                "the different live index must stay unattached");
    }

    /**
     * A unique index already backing another constraint is reported by name
     * rather than left for ADD CONSTRAINT's generic duplicate error.
     */
    @Test
    void addUniqueConstraintUsingIndexIfAbsentRejectsIndexBackingAnotherConstraint() {
        dsl.execute("CREATE UNIQUE INDEX target_note_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (note)");
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TARGET
                + " ADD CONSTRAINT note_uq UNIQUE USING INDEX target_note_idx");

        // USING INDEX renames the index to the constraint name.
        assertSqlState("42710", () -> Routines.addUniqueConstraintUsingIndexIfAbsent(
                dsl.configuration(), PUBLIC_SCHEMA, TARGET, "note_other", "note_uq"));
        assertTrue(constraintExists(PUBLIC_SCHEMA, TARGET, "note_uq"),
                "the existing unique constraint must remain untouched");
    }

    /**
     * A primary key is not a unique constraint for convergence purposes: a
     * same-named primary key is rejected by the unique helper.
     */
    @Test
    void addUniqueConstraintUsingIndexIfAbsentRejectsDifferentKind() {
        dsl.execute("CREATE UNIQUE INDEX target_id_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (id)");
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + TARGET
                + " ADD CONSTRAINT target_pkey PRIMARY KEY (id)");

        assertSqlState("42710", () -> Routines.addUniqueConstraintUsingIndexIfAbsent(
                dsl.configuration(), PUBLIC_SCHEMA, TARGET, "target_pkey", "target_id_idx"));
    }

    /**
     * A non-unique index is not attachable and fails through the existing index
     * validation.
     */
    @Test
    void addUniqueConstraintUsingIndexIfAbsentRejectsNonUniqueIndex() {
        dsl.execute("CREATE INDEX target_note_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (note)");

        assertSqlState("42809", () -> Routines.addUniqueConstraintUsingIndexIfAbsent(
                dsl.configuration(), PUBLIC_SCHEMA, TARGET, "note_uq", "target_note_idx"));
    }

    /**
     * Two sessions attaching the same unique constraint are serialized by the
     * operation advisory lock: while a holder owns the exact key both calls
     * wait (deterministically observed in pg_locks), no constraint is created,
     * and after release both converge to the single validated constraint.
     */
    @Test
    void addUniqueConstraintUsingIndexIfAbsentConcurrentCallsConverge() throws Exception {
        dsl.execute("CREATE UNIQUE INDEX target_note_idx ON " + PUBLIC_SCHEMA + "." + TARGET + " (note)");
        long lockKey = addUniqueConstraintLockKey("target_note_idx");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (Connection holder = openTestConnection()) {
            holder.setAutoCommit(false);
            DSL.using(holder).fetchOne("SELECT pg_catalog.pg_advisory_xact_lock(?)", lockKey);

            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    try (Connection connection = openConnectionWithStatementTimeout(WORKER_STATEMENT_TIMEOUT)) {
                        Routines.addUniqueConstraintUsingIndexIfAbsent(
                                DSL.using(connection, SQLDialect.POSTGRES).configuration(),
                                PUBLIC_SCHEMA, TARGET, "note_uq", "target_note_idx");
                    }
                    return null;
                }));
            }

            awaitAdvisoryWaiters(lockKey, 2);
            assertFalse(constraintExists(PUBLIC_SCHEMA, TARGET, "note_uq"),
                    "no worker may attach the constraint while the advisory key is held");

            holder.rollback();
            for (Future<Void> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertValidated(PUBLIC_SCHEMA, TARGET, "note_uq");
    }

    private long addUniqueConstraintLockKey(String indexName) {
        return ((Number) dsl.fetchValue("""
                SELECT ddl_utils_lib.operation_lock_key(
                    'ddl_utils_lib.add_constraint_using_index_if_absent',
                    ARRAY [pg_catalog.format('%I.%I', ?, ?), pg_catalog.format('%I', ?)]
                        ::ddl_utils.non_empty_non_null_text_array)
                """, PUBLIC_SCHEMA, TARGET, indexName)).longValue();
    }

    private void awaitAdvisoryWaiters(long key, int expected) throws InterruptedException {
        long classId = key >>> 32;
        long objectId = key & 0xFFFFFFFFL;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Integer waiting = dsl.fetchOne("""
                    SELECT count(*)::int AS waiters
                    FROM pg_locks
                    WHERE locktype = 'advisory'
                      AND objsubid = 1
                      AND classid = ?::oid
                      AND objid = ?::oid
                      AND NOT granted
                    """, classId, objectId).get("waiters", Integer.class);
            if (waiting != null && waiting >= expected) {
                return;
            }
            Thread.sleep(20);
        }
        fail("the workers did not wait on the operation advisory key");
    }

    private void assertNoOpWhileTableLocked(org.junit.jupiter.api.function.Executable call) throws Exception {
        setTableLockSettings(PUBLIC_SCHEMA, TARGET, DISTINCT_DDL_LOCK_TIMEOUT,
                DISTINCT_SLEEP_TIME, DISTINCT_STATEMENT_DURATION);
        try {
            assertSucceedsWhileTableLocked(PUBLIC_SCHEMA, TARGET, call);
        } finally {
            clearTableLockSettings(PUBLIC_SCHEMA, TARGET);
        }
    }

    private void assertFalseColumn(String column) {
        assertFalse(hasColumn(PUBLIC_SCHEMA, TARGET, column),
                () -> "column " + column + " should be absent");
    }
}
