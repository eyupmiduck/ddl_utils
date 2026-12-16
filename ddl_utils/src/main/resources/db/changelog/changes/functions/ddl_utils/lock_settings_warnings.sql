CREATE OR REPLACE FUNCTION ddl_utils.lock_settings_warnings(
    i_ddl_lock_timeout ddl_utils.non_negative_integer,
    i_sleep_time ddl_utils.non_negative_integer,
    i_statement_duration ddl_utils.non_negative_integer
)
    RETURNS text[]
    LANGUAGE sql
    STABLE
    SECURITY INVOKER
AS
$$
WITH deadlock_ms AS (SELECT s.setting::integer AS value
                     FROM pg_catalog.pg_settings AS s
                     WHERE s.name = 'deadlock_timeout')
SELECT pg_catalog.array_remove(
               ARRAY [
                   CASE
                       WHEN i_ddl_lock_timeout = 0
                           THEN 'per-attempt lock timeout is disabled; one attempt can block indefinitely' END,
                   CASE
                       WHEN i_sleep_time = 0
                           THEN 'sleep_time is 0; retries busy-wait' END,
                   CASE
                       WHEN i_statement_duration = 0
                           THEN 'statement_duration is 0; no retry after the first failed attempt' END,
                   CASE
                       WHEN i_ddl_lock_timeout > i_statement_duration
                           THEN 'ddl_lock_timeout exceeds statement_duration; one attempt can outlast the retry budget' END,
                   CASE
                       WHEN i_ddl_lock_timeout > 0
                           AND i_ddl_lock_timeout < (SELECT value FROM deadlock_ms)
                           THEN pg_catalog.format(
                               'ddl_lock_timeout (%s ms) is below deadlock_timeout (%s ms); lock attempts time out before deadlock detection or autovacuum cancellation can run',
                               i_ddl_lock_timeout, (SELECT value FROM deadlock_ms)) END,
                   CASE
                       WHEN i_ddl_lock_timeout > 2000
                           THEN 'ddl_lock_timeout exceeds 2000 ms; a queued ACCESS EXCLUSIVE can block the table for that long on every attempt' END
                   ]::text[],
               NULL::text);
$$;

COMMENT ON FUNCTION ddl_utils.lock_settings_warnings(
    ddl_utils.non_negative_integer,
    ddl_utils.non_negative_integer,
    ddl_utils.non_negative_integer
    ) IS
    'Returns human-readable warnings for a set of lock timings, including a '
        'warning when a non-zero ddl_lock_timeout is below the current '
        'deadlock_timeout (which prevents deadlock detection and autovacuum '
        'cancellation from running during lock attempts) and when it exceeds '
        '2000 ms (a queued ACCESS EXCLUSIVE can block the table for that long on '
        'every attempt). Zero values keep their documented meanings; the '
        'warnings only explain the consequences and never reject the settings.';
