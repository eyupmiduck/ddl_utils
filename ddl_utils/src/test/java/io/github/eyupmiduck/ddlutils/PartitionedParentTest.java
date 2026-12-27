package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies partitioned-parent support: sample wrappers and ensure_check_constraint
 * recurse to partitions, ensure_foreign_key/add_foreign_key reject a partitioned
 * source before PostgreSQL 18 and work on 18+, and a lock on a single partition
 * makes a parent statement give up within the table's distinct lock budget
 * without changing the parent or any partition.
 */
class PartitionedParentTest extends PostgresTestBase {

    /**
     * Sample column and constraint wrappers recurse from the partitioned parent
     * to every partition.
     */
    @Test
    void sampleWrappersRecurseToPartitions() {
        String parent = "partitioned_wrapper_parent";
        createRangePartitioned(parent);
        try {
            Routines.addColumn(dsl.configuration(), PUBLIC_SCHEMA, parent, "note", "text", true, null);
            assertTrue(hasColumn(PUBLIC_SCHEMA, parent, "note"));
            assertTrue(hasColumn(PUBLIC_SCHEMA, parent + "_1", "note"));
            assertTrue(hasColumn(PUBLIC_SCHEMA, parent + "_2", "note"));

            Routines.addColumns(dsl.configuration(), PUBLIC_SCHEMA, parent,
                    new String[]{"extra_a", "extra_b"}, new String[]{"int", "text"},
                    new String[]{null, null}, new Boolean[]{true, true});
            assertTrue(hasColumn(PUBLIC_SCHEMA, parent + "_1", "extra_a"));
            assertTrue(hasColumn(PUBLIC_SCHEMA, parent + "_2", "extra_b"));

            Routines.addCheckConstraint(dsl.configuration(), PUBLIC_SCHEMA, parent,
                    "parent_id_positive", "id > 0");
            assertTrue(constraintExists(PUBLIC_SCHEMA, parent, "parent_id_positive"));
            io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines.validateConstraint(
                    dsl.configuration(), PUBLIC_SCHEMA, parent, "parent_id_positive",
                    DDL_LOCK_TIMEOUT, SLEEP_TIME, STATEMENT_DURATION);
            assertValidated(PUBLIC_SCHEMA, parent, "parent_id_positive");

            Routines.dropConstraint(dsl.configuration(), PUBLIC_SCHEMA, parent, "parent_id_positive");
            assertFalse(constraintExists(PUBLIC_SCHEMA, parent, "parent_id_positive"));

            Routines.dropColumn(dsl.configuration(), PUBLIC_SCHEMA, parent, "note");
            assertFalse(hasColumn(PUBLIC_SCHEMA, parent, "note"));
            assertFalse(hasColumn(PUBLIC_SCHEMA, parent + "_1", "note"));
            assertFalse(hasColumn(PUBLIC_SCHEMA, parent + "_2", "note"));
        } finally {
            dropParent(parent);
        }
    }

    /**
     * ensure_check_constraint adds and validates a CHECK on a partitioned
     * parent, enforces it on future inserts through the parent, and is
     * idempotent.
     */
    @Test
    void ensureCheckConstraintWorksOnPartitionedParent() {
        String parent = "partitioned_check_parent";
        createRangePartitioned(parent);
        try {
            dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + parent + " (id, value) VALUES (1, 'a')");

            Routines.ensureCheckConstraint(dsl.configuration(), PUBLIC_SCHEMA, parent,
                    "pp_present", "value IS NOT NULL");
            assertValidated(PUBLIC_SCHEMA, parent, "pp_present");
            assertSqlState("23514",
                    () -> dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + parent
                            + " (id, value) VALUES (2, NULL)"));

            Routines.ensureCheckConstraint(dsl.configuration(), PUBLIC_SCHEMA, parent,
                    "pp_present", "value IS NOT NULL");
            assertValidated(PUBLIC_SCHEMA, parent, "pp_present");
        } finally {
            dropParent(parent);
        }
    }

    /**
     * VALIDATE CONSTRAINT on a partitioned parent takes SHARE UPDATE EXCLUSIVE
     * (never ACCESS EXCLUSIVE) on the parent and every partition, matching the
     * documented per-partition lock mode.
     */
    @Test
    void validateConstraintOnPartitionedParentTakesShareUpdateExclusiveOnPartitions() throws Exception {
        String parent = "partitioned_validate_parent";
        createRangePartitioned(parent);
        try {
            Routines.addCheckConstraint(dsl.configuration(), PUBLIC_SCHEMA, parent,
                    "pp_present", "value IS NOT NULL");
            try (Connection tx = openTestConnection()) {
                tx.setAutoCommit(false);
                DSLContext txc = DSL.using(tx, SQLDialect.POSTGRES);
                executeStatement(tx, "ALTER TABLE " + PUBLIC_SCHEMA + "." + parent
                        + " VALIDATE CONSTRAINT pp_present");
                int pid = backendPid(tx);

                List<Record> rows = txc.fetch("""
                        SELECT c.relname, l.mode
                        FROM pg_locks l
                        JOIN pg_class c ON c.oid = l.relation
                        JOIN pg_namespace n ON n.oid = c.relnamespace
                        WHERE l.pid = ?
                          AND l.locktype = 'relation'
                          AND l.granted
                          AND n.nspname = ?
                          AND c.relname IN (?, ?, ?)
                        ORDER BY c.relname, l.mode
                        """, pid, PUBLIC_SCHEMA, parent, parent + "_1", parent + "_2");
                Map<String, java.util.List<String>> modes = new LinkedHashMap<>();
                for (Record row : rows) {
                    modes.computeIfAbsent(row.get("relname", String.class), key -> new java.util.ArrayList<>())
                            .add(row.get("mode", String.class));
                }
                assertEquals(3, modes.size(),
                        () -> "parent and both partitions should be observed in pg_locks: " + modes);
                for (String table : List.of(parent, parent + "_1", parent + "_2")) {
                    assertEquals(List.of("ShareUpdateExclusiveLock"), modes.get(table),
                            () -> "validate should hold only SHARE UPDATE EXCLUSIVE on " + table
                                    + ": " + modes);
                }
                tx.rollback();
            }
        } finally {
            dropParent(parent);
        }
    }

    /**
     * A partitioned source is rejected with 0A000 before PostgreSQL 18 (before
     * any constraint is created) and works through ensure_foreign_key and
     * add_foreign_key on PostgreSQL 18+.
     */
    @Test
    void foreignKeysOnPartitionedSourceAreVersionGated() {
        String referenced = "partitioned_fk_referenced";
        String source = "partitioned_fk_source";
        createTestTable(referenced, "id int PRIMARY KEY");
        dsl.execute("CREATE TABLE " + PUBLIC_SCHEMA + "." + source
                + " (id int NOT NULL, parent_id int) PARTITION BY RANGE (id)");
        dsl.execute("CREATE TABLE " + PUBLIC_SCHEMA + "." + source + "_1 PARTITION OF "
                + PUBLIC_SCHEMA + "." + source + " FOR VALUES FROM (0) TO (100)");
        try {
            Integer version = Objects.requireNonNull(dsl.fetchOne("SELECT current_setting('server_version_num')::int"))
                    .get(0, Integer.class);
            assertNotNull(version);
            if (version < 180000) {
                assertSqlState("0A000", () -> Routines.addForeignKey(dsl.configuration(),
                        PUBLIC_SCHEMA, source, "fk_wrapper", new String[]{"parent_id"},
                        PUBLIC_SCHEMA, referenced, new String[]{"id"}));
                assertSqlState("0A000", () -> io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines
                        .addForeignKey(dsl.configuration(), PUBLIC_SCHEMA, source, "fk_lib",
                                new String[]{"parent_id"}, PUBLIC_SCHEMA, referenced, new String[]{"id"},
                                DDL_LOCK_TIMEOUT, SLEEP_TIME, STATEMENT_DURATION));
                assertSqlState("0A000", () -> Routines.ensureForeignKey(dsl.configuration(),
                        PUBLIC_SCHEMA, source, "fk_ensure", new String[]{"parent_id"},
                        PUBLIC_SCHEMA, referenced, new String[]{"id"}));
                assertFalse(constraintExists(PUBLIC_SCHEMA, source, "fk_wrapper"));
                assertFalse(constraintExists(PUBLIC_SCHEMA, source, "fk_lib"));
                assertFalse(constraintExists(PUBLIC_SCHEMA, source, "fk_ensure"));
            } else {
                Routines.addForeignKey(dsl.configuration(), PUBLIC_SCHEMA, source, "fk_wrapper",
                        new String[]{"parent_id"}, PUBLIC_SCHEMA, referenced, new String[]{"id"});
                assertNotValidated(PUBLIC_SCHEMA, source, "fk_wrapper");
                io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines.validateConstraint(
                        dsl.configuration(), PUBLIC_SCHEMA, source, "fk_wrapper",
                        DDL_LOCK_TIMEOUT, SLEEP_TIME, STATEMENT_DURATION);
                assertValidated(PUBLIC_SCHEMA, source, "fk_wrapper");

                Routines.ensureForeignKey(dsl.configuration(), PUBLIC_SCHEMA, source, "fk_ensure",
                        new String[]{"parent_id"}, PUBLIC_SCHEMA, referenced, new String[]{"id"});
                assertValidated(PUBLIC_SCHEMA, source, "fk_ensure");
            }
        } finally {
            dropTestTable(source);
            dropTestTable(referenced);
        }
    }

    /**
     * Holding ACCESS SHARE on one partition makes add_column on the parent give
     * up within the distinct table budget (55P03), leaving the parent and both
     * partitions unchanged; retrying after release succeeds everywhere.
     */
    @Test
    void heldPartitionLockMakesAddColumnGiveUpAtomically() throws Exception {
        String parent = "partitioned_lock_add_parent";
        createRangePartitioned(parent);
        try {
            try (Connection holder = openTestConnection()) {
                int holderPid = holdTableLock(holder, PUBLIC_SCHEMA + "." + parent + "_2", "ACCESS SHARE");
                awaitTableLockHeld(PUBLIC_SCHEMA + "." + parent + "_2", "AccessShareLock", holderPid);

                setTableLockSettings(PUBLIC_SCHEMA, parent, DISTINCT_DDL_LOCK_TIMEOUT,
                        DISTINCT_SLEEP_TIME, DISTINCT_STATEMENT_DURATION);
                long started = System.nanoTime();
                DataAccessException failure = assertThrows(DataAccessException.class,
                        () -> Routines.addColumn(dsl.configuration(), PUBLIC_SCHEMA, parent,
                                "blocked_col", "int", true, null));
                long elapsed = (System.nanoTime() - started) / 1_000_000;

                assertStepGivesUpWithDistinctBudget(parent, failure, elapsed);
                assertFalse(hasColumn(PUBLIC_SCHEMA, parent, "blocked_col"));
                assertFalse(hasColumn(PUBLIC_SCHEMA, parent + "_1", "blocked_col"));
                assertFalse(hasColumn(PUBLIC_SCHEMA, parent + "_2", "blocked_col"));
                holder.rollback();
            }

            Routines.addColumn(dsl.configuration(), PUBLIC_SCHEMA, parent,
                    "blocked_col", "int", true, null);
            assertTrue(hasColumn(PUBLIC_SCHEMA, parent, "blocked_col"));
            assertTrue(hasColumn(PUBLIC_SCHEMA, parent + "_1", "blocked_col"));
            assertTrue(hasColumn(PUBLIC_SCHEMA, parent + "_2", "blocked_col"));
        } finally {
            clearTableLockSettings(PUBLIC_SCHEMA, parent);
            dropParent(parent);
        }
    }

    /**
     * Holding ACCESS SHARE on one partition makes ensure_not_null's first step
     * give up within the distinct table budget, leaving the parent and every
     * partition nullable with no proof constraint; retrying after release
     * makes all of them NOT NULL.
     */
    @Test
    void heldPartitionLockMakesEnsureNotNullGiveUp() throws Exception {
        String parent = "partitioned_lock_nn_parent";
        createRangePartitioned(parent);
        try {
            dsl.execute("INSERT INTO " + PUBLIC_SCHEMA + "." + parent + " (id, value) VALUES (1, 'a')");
            try (Connection holder = openTestConnection()) {
                int holderPid = holdTableLock(holder, PUBLIC_SCHEMA + "." + parent + "_2", "ACCESS SHARE");
                awaitTableLockHeld(PUBLIC_SCHEMA + "." + parent + "_2", "AccessShareLock", holderPid);

                setTableLockSettings(PUBLIC_SCHEMA, parent, DISTINCT_DDL_LOCK_TIMEOUT,
                        DISTINCT_SLEEP_TIME, DISTINCT_STATEMENT_DURATION);
                long started = System.nanoTime();
                DataAccessException failure = assertThrows(DataAccessException.class,
                        () -> Routines.ensureNotNull(dsl.configuration(), PUBLIC_SCHEMA, parent, "value"));
                long elapsed = (System.nanoTime() - started) / 1_000_000;

                assertEquals("55P03", failure.sqlState());
                assertTrue(elapsed >= DISTINCT_STATEMENT_DURATION,
                        () -> "ensure_not_null gave up before its budget: " + elapsed + " ms");
                assertTrue(elapsed < DISTINCT_GIVE_UP_MILLIS);
                String message = failure.getMessage();
                assertTrue(message.contains("retry budget " + DISTINCT_STATEMENT_DURATION + " ms"),
                        () -> "the parent table settings were not used: " + message);
                Matcher matcher = Pattern.compile(
                        "after (\\d+) attempt\\(s\\) in \\d+ ms \\(retry budget "
                                + DISTINCT_STATEMENT_DURATION + " ms\\)").matcher(message);
                assertTrue(matcher.find(), () -> "unexpected message: " + message);

                assertNullable(PUBLIC_SCHEMA, parent, "value");
                assertNullable(PUBLIC_SCHEMA, parent + "_1", "value");
                assertNullable(PUBLIC_SCHEMA, parent + "_2", "value");
                assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, parent, "value"));
                holder.rollback();
            }

            Routines.ensureNotNull(dsl.configuration(), PUBLIC_SCHEMA, parent, "value");
            assertNotNullable(PUBLIC_SCHEMA, parent, "value");
            assertNotNullable(PUBLIC_SCHEMA, parent + "_1", "value");
            assertNotNullable(PUBLIC_SCHEMA, parent + "_2", "value");
            assertEquals(0, notNullProofConstraintCount(PUBLIC_SCHEMA, parent, "value"));
        } finally {
            clearTableLockSettings(PUBLIC_SCHEMA, parent);
            dropParent(parent);
        }
    }

    private void createRangePartitioned(String parent) {
        dsl.execute("CREATE TABLE " + PUBLIC_SCHEMA + "." + parent
                + " (id int NOT NULL, value text) PARTITION BY RANGE (id)");
        dsl.execute("CREATE TABLE " + PUBLIC_SCHEMA + "." + parent + "_1 PARTITION OF "
                + PUBLIC_SCHEMA + "." + parent + " FOR VALUES FROM (0) TO (100)");
        dsl.execute("CREATE TABLE " + PUBLIC_SCHEMA + "." + parent + "_2 PARTITION OF "
                + PUBLIC_SCHEMA + "." + parent + " FOR VALUES FROM (100) TO (200)");
    }

    private void dropParent(String parent) {
        clearTableLockSettings(PUBLIC_SCHEMA, parent);
        dsl.execute("DROP TABLE IF EXISTS " + PUBLIC_SCHEMA + "." + parent + " CASCADE");
    }
}
