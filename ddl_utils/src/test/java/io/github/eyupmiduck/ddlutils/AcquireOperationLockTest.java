package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.sql.Connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Direct tests for {@code ddl_utils_lib.acquire_operation_lock} and its
 * settings-aware companion {@code acquire_operation_lock_with_settings}: they
 * take/release the transaction-scoped advisory lock and bound the advisory wait.
 */
class AcquireOperationLockTest extends PostgresTestBase {

    /**
     * While the caller's transaction is open, another session cannot take the
     * same advisory lock; after the transaction commits, it can.
     */
    @Test
    void holdsTheAdvisoryLockUntilTheTransactionEnds() throws Exception {
        String context = "acquire_operation_lock_test";
        String key = "a";
        long lockKey = ((Number) dsl.fetchValue(
                "SELECT ddl_utils_lib.operation_lock_key(?, ARRAY[?]::ddl_utils.non_empty_non_null_text_array)",
                context, key)).longValue();

        dsl.transaction(tx -> {
            Routines.acquireOperationLock(tx, context, new String[]{key});
            try (Connection other = openTestConnection()) {
                Boolean acquired = DSL.using(other)
                        .fetchOne("SELECT pg_catalog.pg_try_advisory_xact_lock(?) AS acquired", lockKey)
                        .get("acquired", Boolean.class);
                assertFalse(Boolean.TRUE.equals(acquired),
                        "the lock must be held until the transaction ends");
            }
        });

        try (Connection other = openTestConnection()) {
            Boolean acquired = DSL.using(other)
                    .fetchOne("SELECT pg_catalog.pg_try_advisory_xact_lock(?) AS acquired", lockKey)
                    .get("acquired", Boolean.class);
            assertTrue(Boolean.TRUE.equals(acquired),
                    "the lock must be released when the transaction ends");
        }
    }

    /**
     * The settings-aware entry point bounds the advisory-lock wait: with the
     * lock held by another session it retries with the sleep and budget and
     * gives up with 55P03 once the budget elapses instead of waiting forever.
     */
    @Test
    void boundedAcquireGivesUpAfterTheRetryBudget() throws Exception {
        String context = "acquire_operation_lock_bounded_test";
        String key = "b";
        long lockKey = ((Number) dsl.fetchValue(
                "SELECT ddl_utils_lib.operation_lock_key(?, ARRAY[?]::ddl_utils.non_empty_non_null_text_array)",
                context, key)).longValue();

        try (Connection holder = openTestConnection()) {
            holder.setAutoCommit(false);
            DSL.using(holder).fetchOne("SELECT pg_catalog.pg_advisory_xact_lock(?)", lockKey);

            long started = System.nanoTime();
            DataAccessException failure = assertThrows(DataAccessException.class,
                    () -> Routines.acquireOperationLockWithSettings(dsl.configuration(),
                            context, new String[]{key}, 700));
            long elapsed = (System.nanoTime() - started) / 1_000_000;

            assertEquals("55P03", failure.sqlState());
            assertTrue(elapsed >= 700,
                    () -> "the advisory wait gave up before its budget: " + elapsed + " ms");
            assertTrue(elapsed < 2500,
                    () -> "the advisory wait should be bounded by the budget: " + elapsed + " ms");
            assertTrue(failure.getMessage().contains("retry budget 700 ms"),
                    () -> "the error should report the retry budget: " + failure.getMessage());
            holder.rollback();
        }

        Routines.acquireOperationLockWithSettings(dsl.configuration(), context,
                new String[]{key}, 700);
    }
}
