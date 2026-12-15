package io.github.eyupmiduck.ddlutils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Direct tests for {@code ddl_utils.lock_settings_warnings}: healthy timings
 * produce no warnings, and each degenerate combination produces its own
 * explanation without rejecting the zero semantics.
 */
class LockSettingsWarningsTest extends PostgresTestBase {

    /**
     * A normal set of timings has no warnings.
     */
    @Test
    void healthyTimingsHaveNoWarnings() {
        assertEquals("", warnings(1000, 500, 30000));
    }

    /**
     * A non-zero ddl_lock_timeout below the server's deadlock_timeout (1 s by
     * default) is flagged, because each attempt times out before PostgreSQL's
     * deadlock check or autovacuum cancellation can run.
     */
    @Test
    void warnsWhenLockTimeoutIsBelowDeadlockTimeout() {
        String exposed = warnings(100, 500, 30000);
        assertTrue(exposed.contains("below deadlock_timeout"),
                () -> "expected a deadlock_timeout warning: " + exposed);
        assertTrue(exposed.contains("100 ms") && exposed.contains("1000 ms"),
                () -> "the warning should include both values: " + exposed);

        String healthy = warnings(1000, 500, 30000);
        assertEquals(false, healthy.contains("below deadlock_timeout"),
                () -> "timeout equal to deadlock_timeout must not warn: " + healthy);
    }

    /**
     * A large ddl_lock_timeout is flagged even though the settings remain
     * accepted; a value at or below 2000 ms is not flagged by that warning.
     */
    @Test
    void warnsWhenLockTimeoutIsLarge() {
        String large = warnings(30000, 1000, 30000);
        assertTrue(large.contains("exceeds 2000 ms"),
                () -> "expected a large-timeout warning: " + large);

        String small = warnings(100, 1000, 30000);
        assertEquals(false, small.contains("exceeds 2000 ms"),
                () -> "a 100 ms timeout must not trigger the large-timeout warning: " + small);
    }

    /**
     * Each zero/degenerate combination adds a specific warning.
     */
    @Test
    void degenerateTimingsAreExplained() {
        assertTrue(warnings(0, 500, 30000).contains("timeout is disabled"));
        assertTrue(warnings(100, 0, 30000).contains("busy-wait"));
        assertTrue(warnings(100, 500, 0).contains("no retry"));
        assertTrue(warnings(500, 500, 300).contains("outlast the retry budget"));
    }

    /**
     * All-zero timings produce every applicable warning and are still accepted
     * by the function.
     */
    @Test
    void allZeroTimingsProduceAllWarnings() {
        String warnings = warnings(0, 0, 0);
        assertTrue(warnings.contains("timeout is disabled"));
        assertTrue(warnings.contains("busy-wait"));
        assertTrue(warnings.contains("no retry"));
    }

    private String warnings(int lockTimeout, int sleepTime, int statementDuration) {
        return evaluate("pg_catalog.array_to_string(ddl_utils.lock_settings_warnings("
                + lockTimeout + ", " + sleepTime + ", " + statementDuration + "), '|')", String.class);
    }
}
