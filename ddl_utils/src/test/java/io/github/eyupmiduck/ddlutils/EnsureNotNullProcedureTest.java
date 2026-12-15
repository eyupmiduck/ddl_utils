package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the {@code ddl_utils.ensure_not_null} procedure: it makes a column
 * {@code NOT NULL} through the scan-avoiding sequence (add a NOT VALID check,
 * validate it, set NOT NULL, drop the temporary constraint), committing between
 * steps, and recovers from a partial failure when called again.
 */
class EnsureNotNullProcedureTest extends SingleTableTest {

    /**
     * The server-side statement timeout each concurrent worker sets, so a CALL
     * blocked on a lock aborts instead of hanging the build.
     */
    private static final String WORKER_STATEMENT_TIMEOUT = "15s";

    EnsureNotNullProcedureTest() {
        super("ensure_not_null_procedure_target", "id int, note text");
    }

    /**
     * Makes a nullable column NOT NULL and removes the temporary constraint.
     */
    @Test
    void makesColumnNotNull() {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, 'a')");

        callEnsureNotNull();

        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
    }

    /**
     * A second call on an already NOT NULL column is a no-op and still leaves no
     * temporary constraint behind.
     */
    @Test
    void isIdempotent() {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, 'a')");
        callEnsureNotNull();

        callEnsureNotNull();

        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
    }

    /**
     * A call on an already NOT NULL column is a true no-op: it performs no
     * ALTER TABLE, so it succeeds even while another session holds a lock that
     * every ALTER TABLE would have to wait for.
     */
    @Test
    void isNoOpWhenAlreadyNotNull() {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, 'a')");
        callEnsureNotNull();

        setTableLockSettings(PUBLIC_SCHEMA, target(), 100, 100, 300);
        try {
            runWhileTableLocked(target(), 5000, this::callEnsureNotNull);
        } finally {
            clearTableLockSettings(PUBLIC_SCHEMA, target());
        }

        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
    }

    /**
     * A multibyte column name still yields a generated constraint name short
     * enough for PostgreSQL, so a second call finds the temporary constraint
     * instead of failing on a name that was silently truncated.
     */
    @Test
    void isIdempotentWithMultibyteColumnName() {
        String column = "\u00e9\u00e9\u00e9\u00e9\u00e9\u00e9\u00e9\u00e9\u00e9\u00e9\u00e9\u00e9";
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + target()
                + " ADD COLUMN \"" + column + "\" text");
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, \"" + column + "\") VALUES (1, 'a')");

        callEnsureNotNull(column);
        callEnsureNotNull(column);

        assertNotNullable(PUBLIC_SCHEMA, target(), column);
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), column));
    }

    /**
     * A partial failure on a multibyte column name is recovered: the quoted,
     * NOT VALID proof left by step 1 is recognised as this routine's proof and
     * validated, not mistaken for a foreign constraint or lost to identifier
     * truncation.
     */
    @Test
    void recoversFromPartialFailureWithMultibyteColumnName() {
        String column = "\u00e9".repeat(12);
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + target()
                + " ADD COLUMN \"" + column + "\" text");
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target()
                + " (id, \"" + column + "\") VALUES (1, 'a')");

        simulateNotNullCheckAdded(PUBLIC_SCHEMA, target(), column);
        assertNotValidated(PUBLIC_SCHEMA, target(),
                notNullCheckConstraintName(PUBLIC_SCHEMA, target(), column));

        callEnsureNotNull(column);

        assertNotNullable(PUBLIC_SCHEMA, target(), column);
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), column));
    }

    /**
     * Concurrent callers converge on a NOT NULL column with no temporary proof
     * left behind: every step re-reads the catalog after re-acquiring the
     * advisory lock, so a caller cannot act on state another caller changed.
     */
    @Test
    void concurrentCallsConverge() throws Exception {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, 'a')");

        int callers = 4;
        CyclicBarrier barrier = new CyclicBarrier(callers);
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            tasks.add(() -> {
                try (Connection connection = openConnectionWithStatementTimeout(WORKER_STATEMENT_TIMEOUT)) {
                    barrier.await(10, TimeUnit.SECONDS);
                    Routines.ensureNotNull(
                            DSL.using(connection, SQLDialect.POSTGRES).configuration(),
                            PUBLIC_SCHEMA, target(), "note");
                }
                return null;
            });
        }

        runConcurrently(callers, tasks);

        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
    }

    /**
     * A call interrupted after the first step (the NOT VALID constraint was
     * committed but validation had not run) is completed by calling again.
     */
    @Test
    void recoversFromPartialFailureAfterAdd() {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, 'a')");
        simulateNotNullCheckAdded(PUBLIC_SCHEMA, target(), "note");
        assertNotValidated(PUBLIC_SCHEMA, target(),
                notNullCheckConstraintName(PUBLIC_SCHEMA, target(), "note"));

        callEnsureNotNull();

        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
    }

    /**
     * A call interrupted after the constraint was validated (NOT NULL not yet
     * set) is completed by calling again.
     */
    @Test
    void recoversFromPartialFailureAfterValidate() {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, 'a')");
        simulateNotNullCheckValidated(PUBLIC_SCHEMA, target(), "note");
        assertValidated(PUBLIC_SCHEMA, target(),
                notNullCheckConstraintName(PUBLIC_SCHEMA, target(), "note"));

        callEnsureNotNull();

        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
    }

    /**
     * A call interrupted after {@code SET NOT NULL} was committed but before the
     * temporary proof was dropped leaves the column NOT NULL with the proof
     * still present; calling again recognizes it and removes it.
     */
    @Test
    void recoversFromPartialFailureAfterSetNotNull() {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, 'a')");
        simulateNotNullCheckValidated(PUBLIC_SCHEMA, target(), "note");
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + target() + " ALTER COLUMN note SET NOT NULL");
        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(1, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"),
                "the interrupted state must have the proof constraint still present");

        callEnsureNotNull();

        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
    }

    /**
     * A relation dropped after the proof was committed but before the next step
     * is re-resolved by name, so the call fails as {@code undefined_table}
     * instead of reusing the dead OID and reporting a misleading missing column.
     * The interleaving is deterministic: the procedure is paused on the advisory
     * lock it re-acquires at the start of the next step.
     */
    @Test
    void failsClosedWhenTheTableIsDroppedBetweenSteps() throws Exception {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, 'a')");
        long key = ensureNotNullLockKey(PUBLIC_SCHEMA, target(), "note");

        try (AdvisoryLockStepGate gate = AdvisoryLockStepGate.start(dsl,
                () -> openConnectionWithStatementTimeout(WORKER_STATEMENT_TIMEOUT),
                key,
                this::callEnsureNotNull)) {
            gate.pauseAfterStep(1);
            assertEquals(1, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"),
                    "the first step should have committed the temporary proof");

            dsl.execute("DROP TABLE " + PUBLIC_SCHEMA + "." + target());
            Throwable failure = gate.resume();

            assertEquals("42P01", sqlState(failure),
                    () -> "a relation dropped between steps must fail as undefined_table: " + failure);
        }
    }

    /**
     * External {@code DROP NOT NULL} after the {@code SET NOT NULL} step must
     * not let step 4 erase the proof and return success with a nullable column.
     * The call fails closed, leaves the proof in place, and a re-run completes
     * the column.
     */
    @Test
    void doesNotDropProofWhenTheColumnIsMadeNullableBetweenSteps() throws Exception {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, 'a')");
        long key = ensureNotNullLockKey(PUBLIC_SCHEMA, target(), "note");

        try (AdvisoryLockStepGate gate = AdvisoryLockStepGate.start(dsl,
                () -> openConnectionWithStatementTimeout(WORKER_STATEMENT_TIMEOUT),
                key,
                this::callEnsureNotNull)) {
            gate.pauseAfterStep(3);
            assertNotNullable(PUBLIC_SCHEMA, target(), "note");
            assertEquals(1, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"),
                    "the validated proof should still be present before cleanup");

            dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + target()
                    + " ALTER COLUMN note DROP NOT NULL");
            Throwable failure = gate.resume();

            assertEquals("55000", sqlState(failure),
                    () -> "a column made nullable between steps must fail closed: " + failure);
            assertNullable(PUBLIC_SCHEMA, target(), "note");
            assertEquals(1, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"),
                    "the proof must not be dropped while the column is nullable");
        }

        callEnsureNotNull();

        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"),
                "a re-run must complete the column and remove the proof");
    }

    /**
     * If the validated proof disappears between steps 2 and 3, the procedure
     * fails closed with 55000 instead of running a full-scan SET NOT NULL under
     * ACCESS EXCLUSIVE; the column stays nullable and a re-run completes it.
     */
    @Test
    void failsClosedWhenTheProofDisappearsBeforeSetNotNull() throws Exception {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, 'a')");
        long key = ensureNotNullLockKey(PUBLIC_SCHEMA, target(), "note");

        try (AdvisoryLockStepGate gate = AdvisoryLockStepGate.start(dsl,
                () -> openConnectionWithStatementTimeout(WORKER_STATEMENT_TIMEOUT),
                key,
                this::callEnsureNotNull)) {
            gate.pauseAfterStep(2);
            String proof = notNullCheckConstraintName(PUBLIC_SCHEMA, target(), "note");
            assertValidated(PUBLIC_SCHEMA, target(), proof);

            dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + target()
                    + " DROP CONSTRAINT " + quoteIdentifier(proof));
            Throwable failure = gate.resume();

            assertEquals("55000", sqlState(failure),
                    () -> "a missing proof before SET NOT NULL must fail closed: " + failure);
            assertNullable(PUBLIC_SCHEMA, target(), "note");
            assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
        }

        callEnsureNotNull();

        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
    }

    /**
     * Terminating the backend after step 1 committed leaves the partial proof
     * in place; a re-run completes validation, SET NOT NULL and cleanup.
     */
    @Test
    void recoversAfterBackendTerminationBetweenSteps() throws Exception {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, 'a')");
        long key = ensureNotNullLockKey(PUBLIC_SCHEMA, target(), "note");

        try (AdvisoryLockStepGate gate = AdvisoryLockStepGate.start(dsl,
                () -> openConnectionWithStatementTimeout(WORKER_STATEMENT_TIMEOUT),
                key,
                this::callEnsureNotNull)) {
            gate.pauseAfterStep(1);
            assertEquals(1, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"),
                    "the first step should have committed the temporary proof");

            executeAsSuperuser("SELECT pg_terminate_backend(" + gate.workerPid() + ")");
            Throwable failure = gate.resume();
            assertNotNull(failure, "the terminated worker should fail");
        }

        assertEquals(1, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"),
                "the committed proof must survive the terminated session");
        assertNotValidated(PUBLIC_SCHEMA, target(),
                notNullCheckConstraintName(PUBLIC_SCHEMA, target(), "note"));

        callEnsureNotNull();

        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
    }

    /**
     * On PostgreSQL 18+, a NOT NULL constraint added NOT VALID sets attnotnull
     * but leaves existing NULLs unchecked. ensure_not_null must not treat that
     * as done: it validates the proof and fails on the NULLs with 23514, then
     * succeeds after the data is fixed and leaves the NOT NULL constraint
     * validated so add_primary_key_using_index works.
     */
    @Test
    void validatesInvalidNotNullConstraintOnPg18() {
        Integer serverVersion = dsl.fetchOne("SELECT current_setting('server_version_num')::int")
                .get(0, Integer.class);
        if (serverVersion == null || serverVersion < 180000) {
            return;
        }
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, NULL)");
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + target()
                + " ADD CONSTRAINT target_note_nn NOT NULL note NOT VALID");

        assertSqlState("23514", this::callEnsureNotNull);
        assertNotValidated(PUBLIC_SCHEMA, target(), "target_note_nn");

        dsl.execute("UPDATE " + PUBLIC_SCHEMA + "." + target() + " SET note = 'fixed' WHERE note IS NULL");
        callEnsureNotNull();

        assertValidated(PUBLIC_SCHEMA, target(), "target_note_nn");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
        dsl.execute("CREATE UNIQUE INDEX target_note_idx ON " + PUBLIC_SCHEMA + "." + target() + " (note)");
        Routines.addPrimaryKeyUsingIndex(dsl.configuration(), PUBLIC_SCHEMA, target(),
                "target_note_pk", "target_note_idx");
        assertEquals("p", constraintType(PUBLIC_SCHEMA, "target_note_pk"));
    }

    /**
     * On PostgreSQL 18+, calling ensure_not_null on a clean column that already
     * has an unvalidated NOT NULL constraint leaves that constraint validated
     * and removes the temporary proof.
     */
    @Test
    void validatesInitiallyInvalidNotNullConstraintOnPg18() {
        Integer serverVersion = dsl.fetchOne("SELECT current_setting('server_version_num')::int")
                .get(0, Integer.class);
        if (serverVersion == null || serverVersion < 180000) {
            return;
        }
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, 'x')");
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + target()
                + " ADD CONSTRAINT target_note_nn2 NOT NULL note NOT VALID");

        callEnsureNotNull();

        assertValidated(PUBLIC_SCHEMA, target(), "target_note_nn2");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
    }

    /**
     * A partitioned parent is accepted and PostgreSQL recurses each step: the
     * parent and every partition end NOT NULL, no temporary proof is left on
     * either, and a second call is a no-op.
     */
    @Test
    void handlesPartitionedParent() {
        String parent = "ensure_not_null_partitioned";
        String partition = "ensure_not_null_partitioned_1";
        dsl.execute("CREATE TABLE " + PUBLIC_SCHEMA + "." + parent
                + " (id int, note text) PARTITION BY RANGE (id)");
        try {
            dsl.execute("CREATE TABLE " + PUBLIC_SCHEMA + "." + partition
                    + " PARTITION OF " + PUBLIC_SCHEMA + "." + parent + " FOR VALUES FROM (0) TO (100)");
            dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + parent + " (id, note) VALUES (1, 'a')");

            callEnsureNotNull(parent, "note");

            assertNotNullable(PUBLIC_SCHEMA, parent, "note");
            assertNotNullable(PUBLIC_SCHEMA, partition, "note");
            assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, parent, "note"));
            assertFalse(constraintExists(PUBLIC_SCHEMA, partition,
                            notNullCheckConstraintName(PUBLIC_SCHEMA, parent, "note")),
                    "the parent-derived proof constraint must not remain on the partition");

            callEnsureNotNull(parent, "note");

            assertNotNullable(PUBLIC_SCHEMA, parent, "note");
            assertNotNullable(PUBLIC_SCHEMA, partition, "note");
            assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, parent, "note"));
            assertFalse(constraintExists(PUBLIC_SCHEMA, partition,
                            notNullCheckConstraintName(PUBLIC_SCHEMA, parent, "note")),
                    "a no-op re-run must leave no parent-derived proof on the partition");
        } finally {
            dsl.execute("DROP TABLE IF EXISTS " + PUBLIC_SCHEMA + "." + parent);
        }
    }

    /**
     * Existing NULLs make validation fail with a check violation; the temporary
     * constraint is left in place as NOT VALID, and the same call succeeds after
     * the data is fixed.
     */
    @Test
    void failsOnExistingNullThenSucceedsAfterFix() {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, NULL)");

        assertSqlState("23514", this::callEnsureNotNull);

        assertNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(1, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
        assertNotValidated(PUBLIC_SCHEMA, target(),
                notNullCheckConstraintName(PUBLIC_SCHEMA, target(), "note"));

        dsl.execute("UPDATE " + PUBLIC_SCHEMA + "." + target() + " SET note = 'fixed' WHERE note IS NULL");
        callEnsureNotNull();

        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
    }

    /**
     * The procedure enforces NOT NULL for future rows.
     */
    @Test
    void enforcesNotNullForNewRows() {
        callEnsureNotNull();

        assertSqlState("23502", () -> dsl.execute(
                "INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, NULL)"));
    }

    /**
     * Step 1 (add the NOT VALID proof) gives up with the table's distinct
     * retry budget while another session holds ACCESS SHARE, leaves no proof
     * or lock behind, and converges on a re-run.
     */
    @Test
    void step1AddGivesUpWhileTableLocked() throws Exception {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, 'a')");

        runStepWithContention(1, "ACCESS SHARE", "AccessShareLock");

        assertNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));

        callEnsureNotNull();
        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
    }

    /**
     * Step 2 (validate the proof) gives up under SHARE UPDATE EXCLUSIVE
     * contention, keeps the committed NOT VALID proof, leaves no lock, and
     * converges on a re-run.
     */
    @Test
    void step2ValidateGivesUpWhileTableLocked() throws Exception {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, 'a')");

        runStepWithContention(2, "SHARE UPDATE EXCLUSIVE", "ShareUpdateExclusiveLock");

        assertEquals(1, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
        assertNotValidated(PUBLIC_SCHEMA, target(),
                notNullCheckConstraintName(PUBLIC_SCHEMA, target(), "note"));
        assertNullable(PUBLIC_SCHEMA, target(), "note");

        callEnsureNotNull();
        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
    }

    /**
     * Step 3 (SET NOT NULL) gives up under ACCESS SHARE contention, leaves the
     * column nullable with the validated proof intact, and converges on a
     * re-run.
     */
    @Test
    void step3SetNotNullGivesUpWhileTableLocked() throws Exception {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, 'a')");

        runStepWithContention(3, "ACCESS SHARE", "AccessShareLock");

        assertNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(1, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
        assertValidated(PUBLIC_SCHEMA, target(),
                notNullCheckConstraintName(PUBLIC_SCHEMA, target(), "note"));

        callEnsureNotNull();
        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
    }

    /**
     * Step 4 (drop the proof) gives up under ACCESS SHARE contention, leaves
     * the column NOT NULL with the proof still present, and a re-run removes
     * it.
     */
    @Test
    void step4CleanupGivesUpWhileTableLocked() throws Exception {
        dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + target() + " (id, note) VALUES (1, 'a')");

        runStepWithContention(4, "ACCESS SHARE", "AccessShareLock");

        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(1, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
        assertValidated(PUBLIC_SCHEMA, target(),
                notNullCheckConstraintName(PUBLIC_SCHEMA, target(), "note"));

        callEnsureNotNull();
        assertNotNullable(PUBLIC_SCHEMA, target(), "note");
        assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
    }

    private void runStepWithContention(int step, String lockMode, String pgLockMode) throws Exception {
        setTableLockSettings(PUBLIC_SCHEMA, target(), DISTINCT_DDL_LOCK_TIMEOUT,
                DISTINCT_SLEEP_TIME, DISTINCT_STATEMENT_DURATION);
        try (AdvisoryLockStepGate gate = AdvisoryLockStepGate.start(dsl,
                () -> openConnectionWithStatementTimeout(WORKER_STATEMENT_TIMEOUT),
                ensureNotNullLockKey(PUBLIC_SCHEMA, target(), "note"),
                this::callEnsureNotNull)) {
            if (step > 1) {
                gate.pauseAfterStep(step - 1);
            }
            try (Connection holder = openTestConnection()) {
                int holderPid = holdTableLock(holder, PUBLIC_SCHEMA + "." + target(), lockMode);
                awaitTableLockHeld(PUBLIC_SCHEMA + "." + target(), pgLockMode, holderPid);

                long started = System.nanoTime();
                Throwable failure = gate.resume();
                long elapsed = (System.nanoTime() - started) / 1_000_000;

                assertStepGivesUpWithDistinctBudget(target(), failure, elapsed);
                assertNoRelationLocks(gate.workerPid(), PUBLIC_SCHEMA + "." + target());
            }
        } finally {
            clearTableLockSettings(PUBLIC_SCHEMA, target());
        }
    }

    /**
     * Calling the procedure inside an explicit transaction block fails with
     * 2D000 before taking any relation lock on the target.
     */
    @Test
    void rejectsExplicitTransactionBlockWithoutTakingALock() throws Exception {
        long tableOid = relationOid(PUBLIC_SCHEMA + "." + target());
        try (Connection transaction = openTestConnection()) {
            transaction.setAutoCommit(false);
            int pid = backendPid(transaction);
            DataAccessException failure = assertThrows(DataAccessException.class,
                    () -> Routines.ensureNotNull(
                            DSL.using(transaction, SQLDialect.POSTGRES).configuration(),
                            PUBLIC_SCHEMA, target(), "note"));
            assertEquals("2D000", failure.sqlState());

            Boolean locked = dsl.fetchOne("""
                    SELECT EXISTS (
                        SELECT 1 FROM pg_locks
                        WHERE pid = ? AND relation = ? AND locktype = 'relation'
                    )
                    """, pid, tableOid).get(0, Boolean.class);
            assertFalse(Boolean.TRUE.equals(locked),
                    "the procedure must fail before taking a relation lock on the target");
            transaction.rollback();
        }
    }

    /**
     * A view is not a table; the relation-kind guard rejects it before any DDL.
     */
    @Test
    void rejectsNonTableRelation() {
        dsl.execute("CREATE VIEW " + PUBLIC_SCHEMA + ".ensure_not_null_view AS SELECT 1 AS note");
        try {
            assertSqlState("42809", () -> Routines.ensureNotNull(dsl.configuration(),
                    PUBLIC_SCHEMA, "ensure_not_null_view", "note"));
        } finally {
            dsl.execute("DROP VIEW IF EXISTS " + PUBLIC_SCHEMA + ".ensure_not_null_view");
        }
    }

    /**
     * An unknown column is rejected with undefined_column; the procedure never
     * silently succeeds with a NULL state flag.
     */
    @Test
    void rejectsUnknownColumn() {
        assertSqlState("42703", () -> callEnsureNotNull("missing"));
    }

    /**
     * A pre-existing constraint that happens to have the generated proof name
     * but a different definition is not treated as this routine's proof: the
     * call fails and the foreign constraint is left in place.
     */
    @Test
    void rejectsSameNamedConstraintWithDifferentDefinition() {
        String constraint = notNullCheckConstraintName(PUBLIC_SCHEMA, target(), "note");
        dsl.execute("ALTER TABLE " + PUBLIC_SCHEMA + "." + target()
                + " ADD CONSTRAINT " + constraint + " CHECK (note <> '')");

        assertSqlState("42710", this::callEnsureNotNull);

        assertTrue(constraintExists(PUBLIC_SCHEMA, target(), constraint),
                "the pre-existing constraint must not be dropped");
        assertEquals(1, notNullProofConstraintCount(PUBLIC_SCHEMA, target(), "note"));
    }

    /**
     * All three identifiers are bounded at 63 bytes before any catalog lookup or
     * DDL: an over-long schema, table or column is rejected with 22023, while a
     * 63-byte missing column passes the guard and fails later as
     * undefined_column (42703).
     */
    @Test
    void boundsIdentifierLength() {
        assertSqlState("22023", () -> Routines.ensureNotNull(dsl.configuration(),
                "s".repeat(64), target(), "note"));
        assertSqlState("22023", () -> Routines.ensureNotNull(dsl.configuration(),
                PUBLIC_SCHEMA, "t".repeat(64), "note"));
        assertSqlState("22023", () -> callEnsureNotNull("c".repeat(64)));
        assertSqlState("42703", () -> callEnsureNotNull("c".repeat(63)));
    }

    private void callEnsureNotNull() {
        callEnsureNotNull("note");
    }

    private void callEnsureNotNull(String column) {
        callEnsureNotNull(target(), column);
    }

    private void callEnsureNotNull(String table, String column) {
        Routines.ensureNotNull(dsl.configuration(), PUBLIC_SCHEMA, table, column);
    }

    private void callEnsureNotNull(Connection connection) {
        Routines.ensureNotNull(DSL.using(connection, SQLDialect.POSTGRES).configuration(),
                PUBLIC_SCHEMA, target(), "note");
    }

    /**
     * Runs the tasks on a fixed pool and waits at most 30 s for each, cancelling
     * every worker on timeout and always shutting the pool down, so a blocked
     * procedure cannot hang the build.
     *
     * @param workers the pool size
     * @param tasks   the worker tasks
     * @throws Exception the first worker failure, or the timeout failure
     */
    private void runConcurrently(int workers, List<Callable<Void>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(workers);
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
                    fail("a concurrent ensure_not_null call did not finish within 30 s", e);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
