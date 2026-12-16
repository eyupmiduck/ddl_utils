package io.github.eyupmiduck.ddlutils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Direct tests for {@code ddl_utils.lock_settings_warnings}: healthy timings
 * produce no warnings, and each degenerate combination produces its own
 * explanation without rejecting the zero semantics.
 */
class LockSettingsWarningsTest extends PostgresTestBase {

    /**
     * A normal set of timings has no warnings when the lock timeout equals the
     * server's current deadlock_timeout and does not exceed the 2000 ms
     * large-timeout threshold.
     */
    @Test
    void healthyTimingsHaveNoWarnings() {
        int deadlock = deadlockTimeoutMs();
        String healthy = warnings(deadlock, 500, 30000);
        assertFalse(healthy.contains("below deadlock_timeout"),
                () -> "timeout equal to deadlock_timeout must not warn: " + healthy);
        if (deadlock <= 2000) {
            assertEquals("", healthy);
        }
    }

    /**
     * A non-zero ddl_lock_timeout below the server's deadlock_timeout is
     * flagged, because each attempt times out before PostgreSQL's deadlock
     * check or autovacuum cancellation can run. The expected warning uses the
     * deadlock_timeout reported by pg_settings, not a hardcoded server default.
     */
    @Test
    void warnsWhenLockTimeoutIsBelowDeadlockTimeout() {
        int deadlock = deadlockTimeoutMs();
        int below = Math.max(1, deadlock / 2);
        if (below >= deadlock) {
            return;
        }
        String exposed = warnings(below, 500, 30000);
        assertTrue(exposed.contains("below deadlock_timeout"),
                () -> "expected a deadlock_timeout warning: " + exposed);
        assertTrue(exposed.contains(below + " ms") && exposed.contains(deadlock + " ms"),
                () -> "the warning should include both values: " + exposed);

        String healthy = warnings(deadlock, 500, 30000);
        assertFalse(healthy.contains("below deadlock_timeout"),
                () -> "timeout equal to deadlock_timeout must not warn: " + healthy);
    }

    /**
     * A large ddl_lock_timeout is flagged even though the settings remain
     * accepted; the 2000 ms boundary itself is not flagged by that warning,
     * which pins the threshold at 2000 ms.
     */
    @Test
    void warnsWhenLockTimeoutIsLarge() {
        String large = warnings(30000, 1000, 30000);
        assertTrue(large.contains("exceeds 2000 ms"),
                () -> "expected a large-timeout warning: " + large);

        String boundary = warnings(2000, 1000, 30000);
        assertFalse(boundary.contains("exceeds 2000 ms"),
                () -> "a 2000 ms timeout must not trigger the large-timeout warning: " + boundary);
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

    private int deadlockTimeoutMs() {
        return dsl.fetchOne(
                        "SELECT setting::int FROM pg_catalog.pg_settings WHERE name = 'deadlock_timeout'")
                .get(0, Integer.class);
    }

    private String warnings(int lockTimeout, int sleepTime, int statementDuration) {
        return evaluate("pg_catalog.array_to_string(ddl_utils.lock_settings_warnings("
                + lockTimeout + ", " + sleepTime + ", " + statementDuration + "), '|')", String.class);
    }
}
