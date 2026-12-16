# Deep code review: ddl_utils (2026-12-13)

This is a read-only review of `main` at `0af65b7`. The reviewers changed no code,
ran no build or test, and started no container.

Five independent investigations traced the routines and the tests by hand:

1. lock-retry and transaction correctness (`LR-`)
2. concurrency and locking (`CL-`)
3. DDL correctness, input safety and the settings data model (`DC-`)
4. PostgreSQL compatibility (`PC-`)
5. test quality (`TQ-`)

When more than one investigation reported the same finding, it is merged below
and lists every original ID. The consolidator re-checked the key claim against
the source for every finding marked *spot-checked*.

Every scenario below is a **proposed** reproduction, not an observed result,
and each finding states its confidence. Several findings depend on PostgreSQL
lock or catalog behaviour that the reviewers recalled from memory rather than
ran; the confidence line says so where that applies. For each finding, first
turn the scenario into a failing test, then fix it.

## Conventions

- `C/` = `ddl_utils/src/main/resources/db/changelog/changes/`
- `T/` = `ddl_utils/src/test/java/io/github/eyupmiduck/ddlutils/`
- Severity:
    - **Critical**: silent schema or data damage, or an unbounded outage, in normal use.
    - **High**: wrong behaviour, a lock storm or an unrecoverable state under plausible conditions; for test findings, a
      real defect class in the core retry, lock or `ensure_*` paths could ship undetected.
    - **Medium**: an edge-case failure, a misleading lock claim, poor recovery, or a meaningful test gap.
    - **Low**: hardening, documentation or minor issues.
- Beads mapping: Critical → P0, High → P1, Medium → P2, Low → P3. `type` is
  `bug`, `task` (tests or tooling) or `chore` (docs or CI).

## Summary

| ID      | Title                                                                                                                                        | Severity | Beads type | Area                        | Also reported as            |
|---------|----------------------------------------------------------------------------------------------------------------------------------------------|----------|------------|-----------------------------|-----------------------------|
| DDLR-01 | `ensure_foreign_key` validate step holds `SHARE ROW EXCLUSIVE` on the referenced table for the whole scan; PostgreSQL needs only `ROW SHARE` | High     | bug        | Concurrency / Lock retry    | CL-01, LR-01, TQ-06         |
| DDLR-02 | `lock_foreign_key_tables` holds the first table's lock while retrying the second for its full budget                                         | High     | bug        | Concurrency / Lock retry    | CL-02, LR-02                |
| DDLR-03 | PG 18+: `ensure_not_null` treats a `NOT NULL ... NOT VALID` constraint as done and succeeds without validating                               | High     | bug        | PG compat / DDL correctness | PC-01, DC-01                |
| DDLR-04 | `ensure_*` steps are never run against a held lock                                                                                           | High     | task       | Tests                       | TQ-01                       |
| DDLR-05 | Settings-wiring tests use 100/100/300, so swapped settings go undetected; `table_lock_settings` has no direct test                           | High     | task       | Tests                       | TQ-02                       |
| DDLR-06 | `ForeignKeyPreLockTest` cannot detect removal of the FK pre-lock; `lock_foreign_key_tables` has no direct test                               | High     | task       | Tests                       | TQ-03                       |
| DDLR-07 | Retry mechanics weakly asserted: attempt count, sleep and lower budget bound can all break undetected                                        | High     | task       | Tests                       | TQ-04                       |
| DDLR-08 | No test uses a quoted, mixed-case or non-`public` schema or table name                                                                       | High     | task       | Tests                       | TQ-05                       |
| DDLR-09 | Fragment scanner treats `$tag$` after an identifier as a dollar quote, so `;`, comment and comma guards can be bypassed                      | Medium   | bug        | DDL correctness             | DC-02                       |
| DDLR-10 | `ddl_lock_timeout` below `deadlock_timeout` disables deadlock detection and autovacuum preemption; advisory-lock wait is unbounded           | Medium   | bug        | Concurrency                 | CL-03                       |
| DDLR-11 | Inside a caller's transaction, helpers retry while holding strong locks from earlier statements                                              | Medium   | bug        | Lock retry                  | LR-03                       |
| DDLR-12 | `rename_table` moves the settings row after taking `ACCESS EXCLUSIVE`, with no lock timeout                                                  | Medium   | bug        | Concurrency                 | CL-04                       |
| DDLR-13 | PG 18: FK/CHECK convergence ignores `conenforced` (NOT ENFORCED) and `conperiod` (temporal FKs)                                              | Medium   | bug        | PG compat / DDL correctness | PC-02, DC-06                |
| DDLR-14 | Dropping an FK takes `ACCESS EXCLUSIVE` on the referenced table, bounded only by the referencing table's settings                            | Medium   | bug        | PG compat / Concurrency     | PC-04                       |
| DDLR-15 | `add_identity`'s `max()` is filtered by row-level security; under FORCE RLS the sequence starts below hidden rows                            | Medium   | bug        | DDL correctness             | DC-04                       |
| DDLR-16 | `add_column(s)` with a constrained or volatile-default domain rewrites the table; this is not documented                                     | Medium   | bug        | DDL correctness             | DC-05                       |
| DDLR-17 | "No lock when already done" short-circuit of the convergence helpers is untested; three wrappers lack settings tests                         | Medium   | task       | Tests                       | TQ-07                       |
| DDLR-18 | `application_name` restore is tested only in autocommit                                                                                      | Medium   | task       | Tests                       | TQ-08                       |
| DDLR-19 | No fault injection for 40P01, 57014, termination or raising event triggers                                                                   | Medium   | task       | Tests                       | TQ-09                       |
| DDLR-20 | Partitioned-parent paths barely tested; no test holds a lock on a single partition                                                           | Medium   | task       | Tests                       | TQ-10                       |
| DDLR-21 | Partitioned-parent lock docs wrong: one attempt's wait is cumulative across partitions; VALIDATE takes `SHARE UPDATE EXCLUSIVE`              | Low      | chore      | Concurrency / PG compat     | CL-05, PC-06                |
| DDLR-22 | `ensure_*` inside a transaction block takes the table lock before failing with `2D000`                                                       | Low      | bug        | Lock retry                  | LR-04                       |
| DDLR-23 | Budget-exhausted `55P03` discards the original error and can blame the wrong relation                                                        | Low      | bug        | Lock retry                  | LR-05                       |
| DDLR-24 | `ensure_not_null` step 3 runs a full-scan `SET NOT NULL` when the validated proof has disappeared                                            | Low      | bug        | Lock retry                  | LR-06                       |
| DDLR-25 | `drop_expression` cannot handle PG 18 virtual generated columns; documented SQLSTATE is wrong                                                | Low      | bug        | PG compat                   | PC-03                       |
| DDLR-26 | PG 18+: not-null constraints are `pg_constraint` rows that the constraint helpers can drop, rename or collide with                           | Low      | bug        | PG compat                   | PC-05                       |
| DDLR-27 | `add_primary_key_using_index` does not pre-check `indnullsnotdistinct`                                                                       | Low      | bug        | PG compat                   | PC-07                       |
| DDLR-28 | Fragment scanner ignores `standard_conforming_strings = off`                                                                                 | Low      | bug        | DDL correctness             | DC-03                       |
| DDLR-29 | `add_*_using_index_if_absent` accepts a same-named constraint even when the requested index is a different, live index                       | Low      | bug        | DDL correctness             | DC-07                       |
| DDLR-30 | `rename_table` carries settings with the object, so a rename-swap leaves the live name without its override                                  | Low      | bug        | DDL correctness             | DC-08                       |
| DDLR-31 | Grant rollbacks re-grant PUBLIC EXECUTE on SECURITY DEFINER routines and global default privileges                                           | Low      | bug        | DDL correctness             | DC-09                       |
| DDLR-32 | `lock_settings_warnings` does not flag a large `ddl_lock_timeout`; settings have no upper bound                                              | Low      | bug        | DDL correctness             | DC-10                       |
| DDLR-33 | Race-based concurrency tests are probabilistic and no lock test has a timeout, so CI can hang                                                | Low      | task       | Tests                       | TQ-11                       |
| DDLR-34 | Release gate runs PG 17 only; reusable-workflow SHAs out of step with the submodule                                                          | Low      | chore      | Tests                       | TQ-12                       |
| DDLR-35 | Docs claim `execute_with_lock_retry` is the only dynamic-SQL routine; `add_identity` also uses `EXECUTE`                                     | Low      | chore      | Lock retry                  | cross-cutting note (LR, CL) |

Suggested dependencies (for `bd dep add`):

- **DDLR-01 and DDLR-02** both change `lock_foreign_key_tables`/`ensure_foreign_key`. Do them together. DDLR-06 (a
  direct `lock_foreign_key_tables` test) should land first, or with them, so the new behaviour is pinned.
- **DDLR-14** reuses the pre-lock machinery, so it is blocked by DDLR-02.
- **DDLR-03, DDLR-13 and DDLR-26** all add PG 18-gated catalog handling. Share one version-gated test helper.
- **DDLR-04, DDLR-05, DDLR-07 and DDLR-17** share a "distinct settings + held lock" assertion helper. Build it in
  DDLR-05 first.
- **DDLR-09 and DDLR-28** both change `has_unquoted_token`.
- **DDLR-10, DDLR-11 and DDLR-21** are partly docs. One README pass can cover all three.

---

## High

### DDLR-01: `ensure_foreign_key` validate step holds

`SHARE ROW EXCLUSIVE` on the referenced table for the whole scan; PostgreSQL needs only `ROW SHARE`

- **Also reported as**: CL-01, LR-01, and TQ-06 (the matching test gap)
- **Severity**: High. One reviewer argued for Critical, because the tool causes a write outage on the parent table for
  the length of the scan, in normal use.
- **Confidence**: High (*spot-checked*: `ensure_foreign_key.sql:316` passes
  `i_referenced_lock_mode => 'share row exclusive'`, and `validate_constraint` follows in the same transaction). Two
  reviewers traced this independently. The PostgreSQL lock level comes from the `ALTER TABLE` docs ("If the constraint
  is a foreign key then a ROW SHARE lock is also required on the table referenced by the constraint") and from
  `tablecmds.c` phase 3, which runs `table_open(con->refrelid, RowShareLock)`.
- **Source locations**:
    - `C/procedures/ddl_utils/ensure_foreign_key.sql:299-330`: the step 2 pre-lock (`:310` source
      `share update exclusive`, `:316` referenced `share row exclusive`), then `validate_constraint` (`:322`), then
      `COMMIT` (`:330`).
    - `C/functions/ddl_utils_lib/lock_foreign_key_tables.sql:73-101`: the self-reference branch escalates to SRE on the
      single table.
    - `C/functions/ddl_utils_lib/validate_constraint.sql`: its COMMENT wrongly claims VALIDATE takes SRE on the
      referenced table.
    - The same wrong claim in the docs: `README.md:102`, `README.md:143-147`, `README.md:165-168`,
      `C/functions/README.md:56`, `C/functions/README.md:1048-1050,1090-1094`, `C/procedures/README.md:245-248`.
    - Commit `ed34d76` introduced it ("SHARE ROW EXCLUSIVE on the referenced table to match VALIDATE CONSTRAINT").
- **Description**:
    - The whole point of NOT VALID followed by VALIDATE is a long scan that does not block DML.
    - SRE conflicts with `ROW EXCLUSIVE`. Because the lock is held until the step's `COMMIT`, every INSERT/UPDATE/DELETE
      on the referenced table, plus autovacuum and ANALYZE, is blocked for the whole scan of the referencing table. That
      can be hours.
    - `LOCK TABLE` without `ONLY` also recurses into a partitioned referenced table.
    - For a self-referencing key, the escalation blocks all writes to the table being validated. That is worse than a
      plain `ALTER TABLE ... VALIDATE CONSTRAINT`.
    - The retry budget does not bound it, because the lock is already granted.
- **Reproducible scenario**:
    1. Setup:
       ```sql
       CREATE TABLE public.fk_p (id int PRIMARY KEY);
       CREATE TABLE public.fk_c (id int PRIMARY KEY, p_id int);
       INSERT INTO public.fk_p VALUES (1);
       INSERT INTO public.fk_c VALUES (1, 1);
       ALTER TABLE public.fk_c ADD CONSTRAINT fk_c_p FOREIGN KEY (p_id) REFERENCES public.fk_p (id) NOT VALID;
       ```
    2. Baseline, Session A:
       ```sql
       BEGIN;
       ALTER TABLE public.fk_c VALIDATE CONSTRAINT fk_c_p;
       SELECT mode FROM pg_locks WHERE pid = pg_backend_pid() AND relation = 'public.fk_p'::regclass;
       ```
       This returns `RowShareLock`. Then `ROLLBACK`.
    3. Session A replays step 2 exactly as the procedure issues it:
       ```sql
       BEGIN;
       SELECT ddl_utils_lib.lock_foreign_key_tables('public','fk_c','share update exclusive',250,500,30000,'public','fk_p','share row exclusive',250,500,30000);
       SELECT ddl_utils_lib.validate_constraint('public','fk_c','fk_c_p',250,500,30000);
       ```
       `pg_locks` now shows `ShareRowExclusiveLock` on `fk_p`.
    4. Session C runs `SET lock_timeout = '500ms'; INSERT INTO public.fk_p VALUES (2);`. Expected: success, as in the
       baseline. Actual: `55P03`.
    5. End-to-end variant: give `fk_c` about 2M rows and run
       `CALL ddl_utils.ensure_foreign_key('public','fk_c','fk_c_p',ARRAY['p_id'],'public','fk_p',ARRAY['id'])` with the
       key already NOT VALID, so only step 2 runs. While it scans, which you can see in `application_name` in
       `pg_stat_activity`, inserts into `fk_p` fail.
    6. Self-reference variant: `employees(manager_id → id)`. During step 2, inserts into `employees` fail.
- **Why existing tests don't catch it**:
    - `EnsureForeignKeyProcedureTest.addsAndValidatesForeignKey`, `addsAndValidatesSelfReferencingForeignKey` and
      `failsOnOrphanRowThenSucceedsAfterFix` assert only the catalog end state. The self-reference test's Javadoc even
      describes the escalation as intended.
    - `addStepUsesReferencedTableLockSettings`, `ForeignKeyPreLockTest` and
      `ConstraintSettingsTest.addForeignKeyUsesReferencedTableLockSettings` cover only the add step.
    - No test observes the locks held during validation, or runs a writer against either table while it is in progress
      (TQ-06: changing `:310` to `'share row exclusive'` also passes).
- **Suggested fix**:
    - In step 2, drop the referenced-table pre-lock, or pre-lock it in `ROW SHARE` (add it to the allow-list in
      `lock_foreign_key_tables`). `ROW SHARE` conflicts only with `EXCLUSIVE` and `ACCESS EXCLUSIVE`, so the wait is
      bounded and does not block DML.
    - For the self-reference case, `SHARE UPDATE EXCLUSIVE` alone is enough.
    - Correct the COMMENT and every doc listed above.
- **Suggested regression test**: Pause with `AdvisoryLockStepGate.pauseAfterStep(1)`, then resume. During step 2,
  assert:
    - (a) `pg_locks` for the procedure's pid never shows a mode stronger than `RowShareLock` on the referenced table,
      nor `ShareRowExclusiveLock` on a self-referencing table;
    - (b) a concurrent INSERT with `lock_timeout = 500ms` succeeds on both tables.
    - Also add a ROW EXCLUSIVE holder (an idle-in-transaction writer) on the source during step 2, and assert that the
      validate still succeeds.

### DDLR-02: `lock_foreign_key_tables` holds the first table's lock while retrying the second for its full budget

- **Also reported as**: CL-02 and LR-02. TQ also raised it as a cross-cutting note.
- **Severity**: High
- **Confidence**:
    - High that the lock is held (*spot-checked*: two separate `execute_with_lock_retry` calls at
      `lock_foreign_key_tables.sql:108,119`; a successful call commits its subtransaction into the caller's, so the lock
      is kept).
    - Medium on the "undetected deadlock" amplification. That is a hypothesis: PostgreSQL runs the deadlock check once
      per wait, at `deadlock_timeout`.
- **Source locations**:
    - `C/functions/ddl_utils_lib/lock_foreign_key_tables.sql:104-153` (OID-ordered pair of independent retries)
    - `C/functions/ddl_utils_lib/execute_with_lock_retry.sql:62-69` (success keeps the lock) and `:87` (`pg_sleep` while
      earlier locks are held)
    - Callers: `C/functions/ddl_utils/add_foreign_key.sql`, `C/functions/ddl_utils_lib/add_foreign_key.sql`,
      `C/procedures/ddl_utils/ensure_foreign_key.sql:210-223,307-320`
    - Defaults: `C/sql_changes/003-create-lock-settings.sql:34` (100 / 1000 / 30000 ms)
    - The broken promise: `README.md:62-66` ("A retry that has given up leaves the queue empty, so queued DML gets
      through between attempts")
- **Description**:
    - The lower-OID table's lock is taken first: SRE for the add step, or SUE/SRE in the validate step. It then stays
      granted through every timeout, sleep and retry for the higher-OID table, up to that table's `statement_duration`
      (30 s by default). Writers to the first table are blocked for the whole period.
    - Deadlock variant: a transaction T holds ROW EXCLUSIVE on table 2 and then writes to table 1. With the helper's 100
      ms attempts, below the default 1 s `deadlock_timeout`, the helper never runs a deadlock check itself. T's single
      check usually lands while the helper sleeps and finds no cycle. Both stall until the helper's budget expires with
      a misleading `55P03`.
- **Reproducible scenario**:
    1. Setup: create the source first so it has the lower OID, and assert
       `'public.fk_a'::regclass::oid < 'public.fk_b'::regclass::oid`:
       ```sql
       CREATE TABLE public.fk_a (id int PRIMARY KEY, b_id int);
       CREATE TABLE public.fk_b (id int PRIMARY KEY);
       ```
    2. Session T: `BEGIN; INSERT INTO public.fk_b VALUES (1);` and leave it open (ROW EXCLUSIVE on `fk_b`).
    3. Session X:
       `SELECT ddl_utils.add_foreign_key('public','fk_a','fk_a_b',ARRAY['b_id'],'public','fk_b',ARRAY['id']);`
    4. After about 1 s, Session M:
       `SELECT mode, granted FROM pg_locks WHERE pid = <X> AND relation = 'public.fk_a'::regclass;` shows
       `ShareRowExclusiveLock, true`, and it stays that way across samples.
    5. Session W: `SET lock_timeout = '3s'; INSERT INTO public.fk_a VALUES (1, NULL);`. Expected, per the README: it
       gets through between X's attempts. Actual: `55P03`.
    6. Deadlock variant: with `set_table_lock_settings('public','fk_b',50,2000,10000)`, Session T runs
       `INSERT INTO public.fk_a VALUES (2, NULL);`. Expected: `40P01` within about 1 s. Actual (hypothesis): no deadlock
       error. After about 10 s, X fails with `55P03`.
- **Why existing tests don't catch it**: `ForeignKeyPreLockTest.reciprocalWrapperCallsDoNotDeadlock`,
  `EnsureForeignKeyProcedureTest.reciprocalCallsDoNotDeadlock`,
  `ConstraintSettingsTest.addForeignKeyUsesReferencedTableLockSettings` and
  `EnsureForeignKeyProcedureTest.addStepUsesReferencedTableLockSettings` check completion or which budget applies. None
  checks whether the already-locked table stays available. `ExecuteWithLockRetryTest.givesUpAfterTheLockRetryBudget`
  uses one relation.
- **Suggested fix**:
    - Take both locks inside one subtransaction per attempt: both `LOCK TABLE`s in OID order inside one
      `BEGIN ... EXCEPTION WHEN lock_not_available` block, with each table's `lock_timeout` set before its own `LOCK`. A
      timeout on the second then releases the first before the sleep.
    - Charge the attempt against the stricter budget. When the modes match, `LOCK TABLE a, b IN ... MODE` is a single
      statement.
- **Suggested regression test**:
    - With Session T holding ROW EXCLUSIVE on the higher-OID table, sample `pg_locks` repeatedly during the helper's
      sleeps. Assert it holds no granted lock on the lower-OID table, and that an INSERT into that table with
      `lock_timeout = '500ms'` succeeds.
    - Add the deadlock-cycle variant, asserting it resolves within about the per-attempt timeout plus the sleep.

### DDLR-03: PG 18+: `ensure_not_null` treats a

`NOT NULL ... NOT VALID` constraint as done and succeeds without validating

- **Also reported as**: PC-01, DC-01
- **Severity**: High. The procedure's contract is silently broken, and a column can keep existing NULLs. Adding a NOT
  VALID not-null and then finishing with `ensure_not_null` is the natural PG 18 workflow.
- **Confidence**: High (*spot-checked*: `column_not_null.sql:16` reads only `attnotnull`). The PG 18 premise is already
  written into the repo's own comment at `add_primary_key_using_index.sql:29-34`.
- **Source locations**:
    - `C/functions/ddl_utils_lib/column_not_null.sql:16-21`
    - `C/procedures/ddl_utils/ensure_not_null.sql:54,103` (`l_already_not_null`) and `:152,169,189,205` (every step is
      gated on it)
    - Contrast `C/functions/ddl_utils_lib/add_primary_key_using_index.sql:29-55`, which rejects this state with 55000
      "…use ensure_not_null first"
    - `C/procedures/README.md:87-91,160-176`; `C/functions/README.md:1181`
- **Description**:
    - On PG 18, `ADD CONSTRAINT x NOT NULL col NOT VALID` sets `attnotnull = true` and leaves `convalidated = false`,
      without checking existing rows.
    - `ensure_not_null` skips all four steps and returns success, so NULLs can remain.
    - `add_primary_key_using_index` then refuses and tells the user to run `ensure_not_null`, which is a no-op. The user
      is stuck in a loop.
- **Reproducible scenario** (PG 18 / 19 image):
    1.
  `CREATE TABLE public.nn_t (id int, note text); INSERT INTO public.nn_t VALUES (1, NULL); ALTER TABLE public.nn_t ADD CONSTRAINT nn_t_note_nn NOT NULL note NOT VALID;`
    2. Autocommit: `CALL ddl_utils.ensure_not_null('public', 'nn_t', 'note');`
        - Expected: 23514/23502 from validation, or the constraint ends up validated.
        - Actual: success. `convalidated = false`, and `count(*) WHERE note IS NULL = 1`.
    3. `DELETE FROM public.nn_t WHERE note IS NULL;` and run the CALL again. It still succeeds and `convalidated` is
       still `false`.
    4.
  `CREATE UNIQUE INDEX nn_t_note_idx ON public.nn_t (note); SELECT ddl_utils.add_primary_key_using_index('public','nn_t','nn_t_pk','nn_t_note_idx');`
  gives 55000 "use ensure_not_null first".
- **Why existing tests don't catch it**: `EnsureNotNullProcedureTest` (`makesColumnNotNull`, `isNoOpWhenAlreadyNotNull`,
  `failsOnExistingNullThenSucceedsAfterFix`, `handlesPartitionedParent`) and `ColumnNotNullTest.reportsNullability` use
  only plain NOT NULL. The only 18+ test, `UsingIndexConstraintTest.rejectsUnvalidatedNotNullConstraint`, stops at the
    55000. The 18 and 19 CI jobs re-run tests shaped for 16 and 17.
- **Suggested fix**:
    - Define "already NOT NULL" as
      `attnotnull AND NOT EXISTS (contype = 'n' AND NOT convalidated AND attnum = ANY(conkey))`. This is the same
      predicate as `add_primary_key_using_index`, and harmless on 16 and 17.
    - When an invalid `'n'` constraint exists, add a committed step that validates it by name (under
      `SHARE UPDATE EXCLUSIVE`, with the same advisory-lock and re-read discipline). Alternatively, fall through to the
      proof path.
- **Suggested regression test**: A version-gated case (`assumeTrue(server_version_num >= 180000)`) covering NULLs
  present (expect 23514/23502) and NULLs absent (expect `convalidated = true`, after which `add_primary_key_using_index`
  succeeds).

### DDLR-04: `ensure_*` steps are never run against a held lock

- **Also reported as**: TQ-01
- **Severity**: High
- **Confidence**: High
- **Source locations**:
    - Production: `C/procedures/ddl_utils/ensure_not_null.sql:159,181,194,217` (the settings passed per step);
      `C/procedures/ddl_utils/ensure_check_constraint.sql:94,149`;
      `C/procedures/ddl_utils/ensure_foreign_key.sql:307-330`
    - Tests: `T/EnsureNotNullProcedureTest.java` (`isNoOpWhenAlreadyNotNull`, the only lock-holding test, runs the no-op
      path); `T/EnsureCheckConstraintProcedureTest.java` (no lock-holding test); `T/EnsureForeignKeyProcedureTest.java`
      (`addStepUsesReferencedTableLockSettings` covers only step 1)
- **Description**: The procedures exist to keep a migration from queueing behind a lock, yet no test makes any
  `ensure_not_null` or `ensure_check_constraint` step give up with 55P03. The `ensure_foreign_key` validate step is
  never run against contention either. The partial-failure tests build their intermediate states with direct DDL.
- **Reproducible scenario**: Each of these mutations passes the whole suite:
    - Change `ensure_not_null.sql:159` to `i_ddl_lock_timeout => 0` (wait forever behind every reader).
    - Make `ensure_check_constraint.sql:149` pass `30000` as the budget.
    - Make `ensure_foreign_key.sql:311-319` pass the database defaults.
- **Why existing tests don't catch it**:
    - `isNoOpWhenAlreadyNotNull` skips every step.
    - The gate tests (`failsClosedWhenTheTableIsDroppedBetweenSteps`,
      `doesNotDropProofWhenTheColumnIsMadeNullableBetweenSteps`) pause only on advisory locks.
    - `concurrentCallsConverge` is serialized by the advisory lock.
    - `addStepUsesReferencedTableLockSettings` fails in step 1, so step 2 never runs.
- **Suggested test**: For each step N:
    1. `AdvisoryLockStepGate.pauseAfterStep(N-1)`.
    2. Set distinct table settings, for example (150, 40, 700).
    3. From a second connection, hold the conflicting lock:
        - ACCESS SHARE for add, `SET NOT NULL` and drop;
        - SHARE UPDATE EXCLUSIVE for a CHECK or NOT NULL validate;
        - ACCESS EXCLUSIVE on the referenced table for the FK validate.
    4. Resume, then assert:
        - 55P03, with `retry budget 700 ms` and the table name in the message;
        - elapsed time ≥ 700 ms and < 2 s;
        - the earlier committed steps are still in place;
        - no lock is left for the worker pid.
    5. Release the lock, re-run, and assert convergence.

### DDLR-05: Settings-wiring tests use 100/100/300, so swapped settings go undetected;

`table_lock_settings` has no direct test

- **Also reported as**: TQ-02
- **Severity**: High
- **Confidence**: High (*spot-checked*: `SingleTableTest.java:54` defaults to
  `assertUsesTableLockSettings(100, 100, 300, 2000, ...)`)
- **Source locations**:
    - Production: `C/functions/ddl_utils_lib/table_lock_settings.sql:155-160` (the named projection that exists to
      prevent swaps); `C/functions/ddl_utils/add_columns.sql:30-32` and the equivalent lines in every `ddl_utils.*`
      wrapper
    - Tests: `T/SingleTableTest.java:52-54`, `T/ConstraintSettingsTest.java`, `T/TableHelperSettingsTest.java`,
      `T/ConvergenceTest.java`
- **Description**:
    - Lock timeout and sleep are both set to 100, and the shared library assertion (`assertGivesUpWhileTableLocked`)
      checks only the SQLSTATE and an upper bound on elapsed time. So swapping the timeout and the sleep, or passing
      either one as the budget, is invisible. Only "used the 30 s database defaults" is caught.
    - The `*UsesDatabaseDefaults` tests hold no lock, so they pass with any settings.
    - `ddl_utils_lib.table_lock_settings` has no direct test, which the AGENTS.md direct-test rule requires.
- **Reproducible scenario**: Each of these passes every test:
    - Swap `ls.sleep_time, ls.ddl_lock_timeout` in `table_lock_settings.sql:155-156`.
    - Swap the timeout and sleep arguments in `add_columns.sql:30-31`.
    - Pass `l_settings.ddl_lock_timeout` as `i_statement_duration` at `add_columns.sql:32`.
- **Why existing tests don't catch it**: With 100/100/300, a timeout/sleep swap changes nothing, and a budget wired to
  100 ms still gives up in under 2000 ms. No settings test reads the `retry budget % ms` part of the 55P03 message.
- **Suggested test**:
    - Add a direct `TableLockSettingsLibTest` with distinct table, schema and database values, asserting each returned
      field.
    - Rework `assertUsesTableLockSettings` to use three distinct values (for example 150/40/700). Assert
      `retry budget 700 ms` in the message, elapsed time ≥ 700 ms, and that the parsed attempt count is in the range
      expected for that timeout and sleep.
    - Convert the `*UsesDatabaseDefaults` tests into contention tests with a distinctive database default.

### DDLR-06: `ForeignKeyPreLockTest` cannot detect removal of the FK pre-lock;

`lock_foreign_key_tables` has no direct test

- **Also reported as**: TQ-03
- **Severity**: High
- **Confidence**: High (*spot-checked*: `lock_foreign_key_tables` appears in the tests only in a Javadoc in
  `EnsureForeignKeyProcedureTest`). Medium on the claim that the retry hides the deadlock; it depends on `lock_timeout`
  firing before `deadlock_timeout`.
- **Source locations**:
    - Production: the `lock_foreign_key_tables` calls in `C/functions/ddl_utils/add_foreign_key.sql` and
      `C/functions/ddl_utils_lib/add_foreign_key.sql`; `C/functions/ddl_utils_lib/lock_foreign_key_tables.sql:73-101`
      (self reference), `:104-107` (OID order), `:50-59` (mode allow-list)
    - Tests: `T/ForeignKeyPreLockTest.java` (`reciprocalWrapperCallsDoNotDeadlock`),
      `T/EnsureForeignKeyProcedureTest.java` (`reciprocalCallsDoNotDeadlock`)
- **Description**:
    - Without the pre-lock, reciprocal `ADD FOREIGN KEY` calls would deadlock. But the default 100 ms `ddl_lock_timeout`
      fires before the 1 s `deadlock_timeout`. The runner catches the 55P03, rolls back the attempt (releasing the first
      lock), sleeps and retries, so both keys get created and the test passes.
    - The test is also a CyclicBarrier race.
    - The self-reference branch and the allow-list are not exercised by any lock-observing test.
- **Reproducible scenario**:
    - Delete the `PERFORM ddl_utils_lib.lock_foreign_key_tables(...)` in both `add_foreign_key` files. All tests pass.
    - Replace the self-mode `CASE` with a constant `'SHARE UPDATE EXCLUSIVE'`. All tests pass.
    - Delete the allow-list checks. All tests pass, because the callers pass constants.
- **Why existing tests don't catch it**: They assert only that both keys exist at the end. The retry hides a deadlock or
  a wrong order. The ensure variant is serialized by its advisory lock before any table lock.
- **Suggested test**: Add a deterministic `LockForeignKeyTablesTest` that calls the lib function in a transaction:
    - **OID order**: a third session holds ACCESS EXCLUSIVE on the higher-OID table. Assert the caller holds a granted
      lock on the lower-OID table only. Repeat with the arguments reversed. This also pins the DDLR-02 behaviour once it
      is fixed.
    - **Self reference**: assert exactly one granted lock row, in the expected mode.
    - **Allow-list**: assert 22023 for a mode outside it.
    - **Missing relation**: assert the fallback error.
    - **Reciprocal case**: use `ddl_lock_timeout = 3000`, above `deadlock_timeout`, so a missing pre-lock surfaces as
      40P01.

### DDLR-07: Retry mechanics weakly asserted: attempt count, sleep and lower budget bound can all break undetected

- **Also reported as**: TQ-04
- **Severity**: High
- **Confidence**: High
- **Source locations**:
    - Production: `C/functions/ddl_utils_lib/execute_with_lock_retry.sql:43` (attempt counter), `:72-73` (budget check),
      `:77-83` (message), `:87` (`pg_sleep`)
    - Tests: `T/ExecuteWithLockRetryTest.java` (`givesUpAfterTheLockRetryBudget`, `retriesUntilTheLockIsAvailable`),
      `T/AlterTableTest.java` (`givesUpAfterStatementDuration`)
- **Description**: The give-up tests check only the substrings `attempt(s)` and `retry budget 300 ms`, or only the
  SQLSTATE plus an upper bound on time. They never parse the attempt count, never check the lower bound of elapsed time,
  and never check that the context appears in the message. The Javadoc of `retriesUntilTheLockIsAvailable` admits it
  does not prove that a retry happened. Nothing observes the sleep.
- **Reproducible scenario**: Each of these passes every test:
    - Delete `:87` (`pg_sleep`), turning the loop into a busy spin against the lock queue.
    - Drop the attempt increment, so the message reads "0 attempt (s)".
    - Divide the budget at `:73` by 3.
    - Drop `i_context` from the `RAISE`.
- **Why existing tests don't catch it**: They check substrings and an upper time bound only.
- **Suggested test**:
    - With the lock held throughout and settings 50/400/1200, parse `after (\d+) attempt\(s\) in (\d+) ms`. Assert 3–4
      attempts (a busy spin would give about 24), elapsed time ≥ 1200 ms, the context as the message prefix, and the
      table unchanged.
    - Add a `ddl_lock_timeout = 0` test that makes one blocking attempt and succeeds once the lock holder releases. This
      is documented behaviour that is never exercised.

### DDLR-08: No test uses a quoted, mixed-case or non-`public` schema or table name

- **Also reported as**: TQ-05
- **Severity**: High. `alter_table` is the quoting boundary for every structured helper.
- **Confidence**: High
- **Source locations**:
    - Production: `C/functions/ddl_utils_lib/alter_table.sql:53-58` (`ALTER TABLE %I.%I`); the `LOCK TABLE` formatting
      in `lock_foreign_key_tables.sql`; `C/procedures/ddl_utils/ensure_not_null.sql:24-33,51-53` (proof name derived
      from `i_table_name`, advisory key); `get_lock_settings`
    - Tests: every DDL test uses `PUBLIC_SCHEMA` and a lowercase table name (for example `T/AlterTableTest.java`,
      `T/SingleTableTest.java`). Only column and constraint names are ever mixed-case (`T/SetNotNullTest.java`,
      `T/AddDropIdentityTest.java`, `T/ConstraintTest.java`).
- **Description**: No test exercises quoting for a schema or table that needs it, or the `ensure_not_null` proof-name
  derivation, the FK pre-lock or the per-table settings lookup with such names.
- **Reproducible scenario**: Change `alter_table.sql:54` to `'ALTER TABLE %s.%s %s'`. Every test passes. Meanwhile
  production `"Orders"` would target `orders`, and the table argument becomes an injection vector that the fragment-only
  guard never sees.
- **Why existing tests don't catch it**: The fragment-injection tests guard only the fragment.
  `boundsSchemaAndTableNameLength` uses a bare identifier.
- **Suggested test**: Add a parameterized fixture `"Ddl ""Q"".s"."Tbl.X"` (spaces, uppercase, a quote and a dot). Run
  through it:
    - one call per wrapper;
    - each `ensure_*`, including a re-run after a partial failure;
    - `set_table_lock_settings` / `get_lock_settings`, with a give-up assertion that the table's own settings were
      found;
    - a table-name injection attempt (`x; DROP TABLE y`), asserting 42P01 and that `y` still exists.

---

## Medium

### DDLR-09: Fragment scanner treats `$tag$` after an identifier as a dollar quote, so

`;`, comment and comma guards can be bypassed

- **Also reported as**: DC-02
- **Severity**: Medium. Per the project's threat model this is not privilege escalation: `execute_with_lock_retry` is
  granted to the caller and runs anything. But it breaks the documented guarantee of `alter_table` and of the
  top-level-comma guards, which matter for fragments, types or defaults passed through the structured helpers. The
  structured variant can silently turn a NOT VALID constraint into a validated one, which means a full scan under
  `ACCESS EXCLUSIVE`.
- **Confidence**: High (*spot-checked*: the `$$` and `$tag$` branches at `has_unquoted_token.sql:101-124` never consult
  `l_prev`, while the E-string branch at `:88-93` does). PostgreSQL's lexer treats `$` as an identifier-continuation
  character, so `pad$x$` is a single identifier.
- **Source locations**:
    - `C/functions/ddl_utils_lib/has_unquoted_token.sql:101-124`; contrast `:88-93`
    - `C/functions/ddl_utils_lib/alter_table.sql:44-58`
    - `C/functions/ddl_utils_lib/execute_with_lock_retry.sql:63` (plain `EXECUTE` runs every statement)
    - `C/functions/ddl_utils_lib/add_check_constraint.sql:37`, `set_column_default.sql`, `add_columns.sql:99`
- **Description**: For `x$q$` or `x$$`, the scanner enters dollar-quote state. With no closing tag it swallows the rest
  of the value, so it never sees the `;`, `--` or top-level comma that follows. PostgreSQL executes the text as several
  statements or subcommands.
- **Reproducible scenario**:
    1. `CREATE TABLE public.frag_t (id int); CREATE TABLE public.frag_victim (id int);`
    2.
  `SELECT ddl_utils_lib.alter_table('public','frag_t','ADD COLUMN pad$x$ int; DROP TABLE public.frag_victim',100,10,1000);`
    - Expected: 22023 ("statement separator or comment").
    - Actual: `frag_t.pad$x$` exists and `to_regclass('public.frag_victim')` is NULL.
        3. Structured variant: `ALTER TABLE public.frag_t ADD COLUMN c$q$ int;` then
           `SELECT ddl_utils_lib.add_check_constraint('public','frag_t','frag_ck','c$q$ IS NOT NULL)--',100,10,1000);`
            - Expected: 22023.
            - Actual: the constraint is created with `convalidated = true`, because the trailing `NOT VALID` was
              commented
              out.
        4. Scanner only: `has_unquoted_token('a$q$;', ARRAY[';'], false)` returns `false`, and
           `has_top_level_comma('a$q$, b')` returns `false`.
- **Why existing tests don't catch it**:
    - `HasUnquotedTokenTest.classifiesMalformedInputConservatively` uses `"a $q$;"`, with a space, where PostgreSQL
      agrees with the scanner.
    - `AlterTableTest.acceptsDollarIdentifierAndRejectsUnquotedComment` uses `a$b`, which has no closing `$`.
    - `rejectsDollarQuotedStatementStacking` and `HasTopLevelCommaTest.matchesTheExactDollarTag` start their dollar
      quotes after a space.
- **Suggested fix**: In both `$` branches, open a dollar quote only when `l_pos = 1` or `l_prev` is not an
  identifier-continuation character. Reuse the same `l_ident_cont_chars` / `ascii >= 128` test as the E-string branch.
- **Suggested regression test**: `'a$q$;'` and `'a$$;'` → true; `has_top_level_comma('a$q$, b')` → true; the
  `alter_table` stacking case, asserting the victim survives.

### DDLR-10: `ddl_lock_timeout` below

`deadlock_timeout` disables deadlock detection and autovacuum preemption; advisory-lock wait is unbounded

- **Also reported as**: CL-03. LR also raised the autovacuum interaction as a cross-cutting note.
- **Severity**: Medium
- **Confidence**: Medium. The hypothesis rests on PostgreSQL internals: autovacuum cancellation and deadlock detection
  both happen only in `CheckDeadLock`, which runs once a waiter reaches `deadlock_timeout`. The code paths themselves
  were traced.
- **Source locations**:
    - `C/functions/ddl_utils_lib/execute_with_lock_retry.sql:56-60,87`
    - `C/sql_changes/003-create-lock-settings.sql:34` (100 ms default)
    - `C/functions/ddl_utils_lib/acquire_operation_lock.sql:15` (blocking `pg_advisory_xact_lock`, subject only to the
      caller's `lock_timeout`, which is often 0)
    - Advisory-lock callers inside the caller's transaction:
      `C/functions/ddl_utils_lib/add_unique_constraint_using_index_if_absent.sql:35`,
      `add_primary_key_using_index_if_absent.sql:35`
    - No README mentions `deadlock_timeout` or autovacuum
- **Description**:
    - **Autovacuum.** A plain `ALTER TABLE` blocked by a non-wraparound autovacuum cancels the worker after
      `deadlock_timeout`. Helper attempts that last 100 ms never get that far, so on large, busy tables the helper
      retries until `statement_duration` and fails with a `55P03` that does not mention autovacuum.
    - **Deadlocks.** When the helper is part of a lock cycle, the other party's one-shot deadlock check usually lands
      during the helper's sleep and finds no cycle.
    - **Advisory lock.** The advisory-lock wait has no bound from the settings.
- **Reproducible scenario** (advisory-lock cycle):
    1. Setup:
       `CREATE TABLE public.u (id int, k int); CREATE UNIQUE INDEX u_k_idx ON public.u (k); SELECT ddl_utils.set_table_lock_settings('public','u',50,3000,20000);`
    2. Session A: `BEGIN; LOCK TABLE public.u IN ACCESS EXCLUSIVE MODE;`
    3. Session B: `BEGIN; SELECT ddl_utils.add_unique_constraint_using_index_if_absent('public','u','u_k','u_k_idx');` B
       now holds the advisory key and is retrying ACCESS EXCLUSIVE.
    4. Session A: the same call. A blocks on B's advisory lock with no timeout, which completes a cycle.
    5. Expected: `40P01` within about 1 s. Actual (hypothesis): `u` is fully unavailable for about 20 s, until B fails
       with `55P03`.

    - **Autovacuum variant**: start the container with `autovacuum_naptime=1` and `autovacuum_vacuum_cost_delay=100`,
      then wait until a slow `autovacuum: VACUUM public.t` is running. A plain `ALTER TABLE ... ADD COLUMN` succeeds
      after about 1 s (the log shows "canceling autovacuum task"). `ddl_utils.add_column` with the default settings
      fails with `55P03` after 30 s.
- **Why existing tests don't catch it**: `ExecuteWithLockRetryTest.givesUpAfterTheLockRetryBudget` uses an ordinary lock
  holder. `AcquireOperationLockTest` checks lock scope only.
  `ConvergenceTest.addUniqueConstraintUsingIndexIfAbsentConcurrentCallsConverge` uses autocommit callers that hold no
  prior locks.
- **Suggested fix**:
    - Document the `deadlock_timeout` interaction and flag it in `lock_settings_warnings`.
    - Optionally, when `pg_blocking_pids` shows an autovacuum worker, name it in the 55P03 message.
    - Bound the advisory wait: retry `pg_try_advisory_xact_lock` in a loop with the sleep and budget, or set
      `lock_timeout` around the advisory call.
- **Suggested regression test**: The advisory cycle, asserting the call raises within roughly the helper's own timeout
  plus its sleep. Add a warning test for the setting relationship.

### DDLR-11: Inside a caller's transaction, helpers retry while holding strong locks from earlier statements

- **Also reported as**: LR-03
- **Severity**: Medium
- **Confidence**: High on the mechanism. Medium on how often it happens.
- **Source locations**:
    - `C/functions/ddl_utils_lib/execute_with_lock_retry.sql:42-88`
    - `README.md:62-66` (the bounded-wait promise), `:369-400` (usage block chaining several helpers, including
      `add_check_constraint` then `validate_constraint`), `:414-416` ("All functions run inside the caller's
      transaction"), `:420-431` (Liquibase guidance covers procedures only)
- **Description**: Each attempt's subtransaction releases only its own locks. `ACCESS EXCLUSIVE` from earlier helpers in
  the same transaction is held through every retry and sleep that follows. This happens in a Liquibase `<sql>` changeset
  (`runInTransaction="true"` by default) or `psql -1` that calls `add_column` on `t1` and then on `t2`. While `t2`
  retries, `t1` is unreadable.
- **Reproducible scenario**:
    1. `CREATE TABLE public.lr3_a (id int); CREATE TABLE public.lr3_b (id int);`
    2. Session B: `BEGIN; SELECT 1 FROM public.lr3_b LIMIT 1;`
    3. Session A:
       `BEGIN; SELECT ddl_utils_lib.add_column('public','lr3_a','c1','int',true,100,100,5000); SELECT ddl_utils_lib.add_column('public','lr3_b','c2','int',true,100,100,5000);`
    4. Session C during A's retries: `SET lock_timeout='1s'; SELECT count(*) FROM public.lr3_a;` gives `55P03` for about
       5 s.
- **Why existing tests don't catch it**: `AlterTableTest.restoresCallerLockTimeout*` run inside a transaction but check
  only that the GUC is restored. No test combines two helpers with contention.
- **Suggested fix**: Document prominently: one lock-aware call per transaction, or per Liquibase changeset. Optionally,
  detect granted relation locks at Share or stronger on other relations (`pg_locks`, own pid) and warn, or make a single
  attempt.
- **Suggested regression test**: The scenario, asserting the documented warning or the no-retry behaviour.

### DDLR-12: `rename_table` moves the settings row after taking `ACCESS EXCLUSIVE`, with no lock timeout

- **Also reported as**: CL-04
- **Severity**: Medium
- **Confidence**: High (traced: `rename_table.sql:20-39` calls the lib rename, then `move_table_lock_settings`;
  `execute_with_lock_retry` restores the caller's `lock_timeout`, typically 0, before the move)
- **Source locations**: `C/functions/ddl_utils/rename_table.sql:20-39`;
  `C/functions/ddl_utils/move_table_lock_settings.sql:53-73`; `C/functions/ddl_utils_lib/execute_with_lock_retry.sql:67`
- **Description**: If another transaction holds an uncommitted change to the source or destination settings row, the
  move waits on it without limit while the table rename's `ACCESS EXCLUSIVE` is held. Every query on the table queues
  behind it. That is the unbounded wait the library exists to prevent.
- **Reproducible scenario**:
    1. `CREATE TABLE public.orders (id int); SELECT ddl_utils.set_table_lock_settings('public','orders',100,500,5000);`
    2. Session B: `BEGIN; SELECT ddl_utils.set_table_lock_settings('public','orders',200,500,10000);` and leave it open.
    3. Session A: `SELECT ddl_utils.rename_table('public','orders','orders_v2');`
    4. `pg_locks` shows A holding `AccessExclusiveLock` on `orders_v2`, waiting on B's `transactionid`. Session C:
       `SET lock_timeout='1s'; SELECT count(*) FROM public.orders_v2;` gives `55P03` until B ends.
- **Why existing tests don't catch it**: `MoveTableLockSettingsTest` and `RenameTableTest` are single-session.
- **Suggested fix**: Lock the settings rows (`FOR UPDATE NOWAIT` inside the retry) before taking the table lock, or keep
  the helper's `lock_timeout` in force for the move and fail closed with `55P03`.
- **Suggested regression test**: The scenario, asserting `55P03` within the table's budget and that the table is not
  renamed.

### DDLR-13: PG 18: FK/CHECK convergence ignores `conenforced` (NOT ENFORCED) and `conperiod` (temporal FKs)

- **Also reported as**: PC-02, DC-06
- **Severity**: Medium
- **Confidence**: High that the columns are never read (*spot-checked*: no reference to `conenforced` or `conperiod`
  anywhere). Medium on the PG 18 behaviour: NOT ENFORCED implies `convalidated = false`, and VALIDATE then fails with
  "cannot validate NOT ENFORCED constraint". That is recalled, not run.
- **Source locations**: `C/functions/ddl_utils_lib/foreign_key_definition_matches.sql:38-49`;
  `C/procedures/ddl_utils/ensure_foreign_key.sql:174,303-329`;
  `C/procedures/ddl_utils/ensure_check_constraint.sql:78-83,121-152`;
  `C/functions/ddl_utils_lib/constraint_state.sql:21-25`
- **Description**:
    - A same-named NOT ENFORCED FK or CHECK "matches". The procedure then locks both tables (FK) and fails at VALIDATE
      with a raw error on every re-run, instead of the documented 42710 "different definition".
    - A temporal FK `(a, PERIOD valid_at)` "matches" a request for an ordinary FK on `(a, valid_at)`. If it is already
      valid, success is reported for different semantics.
    - Any fix must also work on 16 and 17, where these columns do not exist; a plain column reference would fail
      `PlpgsqlCheckTest` there.
- **Reproducible scenario** (PG 18):
    1.
  `CREATE TABLE public.ref (id int PRIMARY KEY); CREATE TABLE public.src (id int, ref_id int); ALTER TABLE public.src ADD CONSTRAINT src_ref_fk FOREIGN KEY (ref_id) REFERENCES public.ref (id) NOT ENFORCED;`
    2. `CALL ddl_utils.ensure_foreign_key('public','src','src_ref_fk',ARRAY['ref_id'],'public','ref',ARRAY['id']);`
        - Expected: 42710.
        - Actual: a VALIDATE error raised after `public.ref` was locked in SRE. It repeats on every call.
    3. CHECK variant: `ADD CONSTRAINT pos CHECK (id > 0) NOT ENFORCED`, then
       `ensure_check_constraint(..., 'pos', 'id > 0')`.
    4. Temporal variant: with `btree_gist`, build
       `tref (id int, valid_at daterange, PRIMARY KEY (id, valid_at WITHOUT OVERLAPS))` and a `tsrc` FK
       `(id, PERIOD valid_at)`. `foreign_key_definition_matches(..., ARRAY['id','valid_at'], ARRAY['id','valid_at'])`
       returns `true`.
- **Why existing tests don't catch it**: `ForeignKeyDefinitionMatchesTest` (`matchesTheStoredDefinition`,
  `rejectsDifferentDefinitions`) and
  `EnsureForeignKeyProcedureTest.rejectsSameNamedForeignKeyWithDifferentMatchUpdateOrDeferrability` cover actions, match
  type and deferrability only. No test mentions `ENFORCED`, `PERIOD` or `WITHOUT OVERLAPS`.
- **Suggested fix**: Read the columns in a version-tolerant way
  (`coalesce((to_jsonb(c) ->> 'conenforced')::boolean, true)`,
  `coalesce((to_jsonb(c) ->> 'conperiod')::boolean, false)`). Require "enforced and not period". In
  `ensure_check_constraint`, treat a NOT ENFORCED same-named CHECK as 42710.
- **Suggested regression test**: PG 18-gated cases in the three test classes, asserting `false` / 42710 and that no
  table lock was taken.

### DDLR-14: Dropping an FK takes

`ACCESS EXCLUSIVE` on the referenced table, bounded only by the referencing table's settings

- **Also reported as**: PC-04
- **Severity**: Medium. The lock claim in the docs is misleading.
- **Confidence**: Medium. The missing pre-lock is confirmed. The PostgreSQL lock is recalled, not run:
  `dropconstraint_internal` opens `confrelid` with `AccessExclusiveLock` ("must match lock taken by RemoveTriggerById").
- **Source locations**: `C/functions/ddl_utils_lib/drop_constraint.sql:19-31`;
  `C/functions/ddl_utils_lib/drop_constraint_if_exists.sql:28-44`; `C/functions/ddl_utils/drop_constraint.sql`;
  `C/functions/README.md:1106`; `README.md:132-135` (claims all helpers other than `add_foreign_key` lock only the
  altered table). `drop_column(s)` on an FK column is affected the same way.
- **Description**: Adding a foreign key pre-locks the referenced table with that table's own settings. Dropping one does
  not, even though the drop takes the stronger lock (`ACCESS EXCLUSIVE`, which blocks reads). A hot referenced table
  with tight settings is ignored.
- **Reproducible scenario**:
    1. Create the enforced FK `src → ref` from DDLR-13.
    2. Session A: `BEGIN; SELECT * FROM public.ref;`
    3. `set_table_lock_settings('public','ref',50,50,200); set_table_lock_settings('public','src',5000,500,60000);`
    4. Session B: `SELECT ddl_utils.drop_constraint('public','src','src_ref_fk');`. It waits under `src`'s 5 s / 60 s
       settings while an `AccessExclusiveLock` request is queued on `ref` (visible in `pg_locks`), blocking every new
       reader of `ref`.
- **Why existing tests don't catch it**: `ConstraintTest.dropsConstraint` and
  `dropConstraintRejectsReferencedPrimaryKey` check only the result. `ForeignKeyPreLockTest` covers add/validate only.
  `ConstraintSettingsTest` does not contend on the referenced table.
- **Suggested fix**: When the target is an FK with `confrelid <> conrelid`, pre-lock both tables in `ACCESS EXCLUSIVE`
  through the fixed (DDLR-02) atomic pair lock, each with its own settings. Document the referenced-table lock.
- **Suggested regression test**: Hold ACCESS SHARE on the referenced table, set a tight referenced budget, and assert
  55P03 within that budget.

### DDLR-15: `add_identity`'s

`max()` is filtered by row-level security; under FORCE RLS the sequence starts below hidden rows

- **Also reported as**: DC-04
- **Severity**: Medium
- **Confidence**: High (traced; relies on standard RLS semantics)
- **Source locations**: `C/functions/ddl_utils_lib/add_identity.sql:79-89`
- **Description**: The `SELECT max(col)` runs as the invoker. The table owner bypasses RLS, but not with
  `FORCE ROW LEVEL SECURITY`, which is common in multi-tenant schemas. Under FORCE, `max()` sees only the visible rows,
  so `setval` positions the sequence below existing ids. The result is unique violations later, or silent duplicates
  where the column has no unique index.
- **Reproducible scenario**:
    1.
  `CREATE TABLE public.rls_t (id int NOT NULL, tenant text NOT NULL); INSERT INTO public.rls_t VALUES (1,'a'),(500,'b'); ALTER TABLE public.rls_t ENABLE ROW LEVEL SECURITY; ALTER TABLE public.rls_t FORCE ROW LEVEL SECURITY; CREATE POLICY p ON public.rls_t USING (tenant = current_setting('app.tenant', true));`
    2. `SET app.tenant = 'a'; SELECT ddl_utils_lib.add_identity('public','rls_t','id','by default',100,10,1000);`
    3. Expected: the sequence is at 500, or the call fails closed. Actual: `last_value = 1`, and later inserts
       eventually produce `id = 500` again.
- **Why existing tests don't catch it**: `AddDropIdentityTest.addIdentityContinuesAfterExistingMaximum` and
  `addIdentityWithZeroMaximumStartsAtOne` use tables without RLS. Nothing in the suite enables RLS.
- **Suggested fix**: Run the scan under `set_config('row_security', 'off', true)`. PostgreSQL then raises 42501 if a
  policy would filter the query, so the call fails closed. Restore the setting afterwards.
- **Suggested regression test**: The scenario, asserting either a sequence at 500 or 42501, and never
  `last_value < 500`.

### DDLR-16: `add_column(s)` with a constrained or volatile-default domain rewrites the table; this is not documented

- **Also reported as**: DC-05
- **Severity**: Medium
- **Confidence**: Medium. This is a hypothesis to confirm with a test. On PG ≤ 18, `ATExecAddColumn` forces a rewrite
  when `DomainHasConstraints(atttypid)`, and newer releases may relax that.
- **Source locations**: `C/functions/ddl_utils_lib/add_columns.sql:66-80,99`; `README.md:101`;
  `C/functions/README.md:55`
- **Description**: Any type that `to_regtype` resolves is accepted, including domains with CHECK constraints or a
  volatile DEFAULT. Adding such a column, even without `i_default_value`, can rewrite or scan the heap under
  `ACCESS EXCLUSIVE`, with no bound from the settings. The docs list a rewrite only for a volatile caller-supplied
  default.
- **Reproducible scenario**:
    1.
  `CREATE DOMAIN public.pos_int AS int CHECK (VALUE > 0); CREATE TABLE public.dom_t AS SELECT g AS id FROM generate_series(1,100000) g;`
    2. Record `pg_relation_filenode('public.dom_t')` as F1, run
       `SELECT ddl_utils.add_column('public','dom_t','d','public.pos_int',true);`, and record the filenode as F2.
    3. Expected (per the docs): F1 = F2. Actual (on affected versions): F1 ≠ F2.
    4. Repeat with `CREATE DOMAIN public.rnd AS float8 DEFAULT random();`
- **Why existing tests don't catch it**: `AddColumnTest` and `AddColumnsTest` use built-in base types only, and no test
  compares relfilenode.
- **Suggested fix**: Document the domain case in both "bounded wait does not cover" tables. Optionally warn or reject
  when `typtype = 'd'` and the domain has constraints or a volatile default, unless the caller opts in.
- **Suggested regression test**: The relfilenode comparison, version-gated, asserting the documented behaviour.

### DDLR-17: "No lock when already done" short-circuit of the convergence helpers is untested; three wrappers lack settings tests

- **Also reported as**: TQ-07
- **Severity**: Medium
- **Confidence**: High
- **Source locations**:
    - Production: `C/functions/ddl_utils_lib/drop_column_if_exists.sql:30-34`, `drop_constraint_if_exists.sql:30-`, and
      the `add_*_using_index_if_absent` pre-checks
    - Wrappers: `C/functions/ddl_utils/drop_constraint_if_exists.sql:14-18`,
      `add_primary_key_using_index_if_absent.sql:15-19`, `add_unique_constraint_using_index_if_absent.sql:15-19`
    - Tests: `T/ConvergenceTest.java`, `T/ConvergenceLibTest.java`
- **Description**: AGENTS.md justifies these helpers by "avoid the ACCESS EXCLUSIVE lock when already absent or
  present". Their idempotency tests call twice without contention, so a second call that takes the lock anyway still
  passes. Only `dropColumnIfExistsUsesTableLockSettings` covers wrapper settings.
- **Reproducible scenario**: Each of these passes every test:
    - Delete `drop_column_if_exists.sql:30-34`. The `ALTER ... IF EXISTS` still makes the call a no-op that succeeds.
    - Pass the database defaults in the `drop_constraint_if_exists` wrapper.
- **Why existing tests don't catch it**: No convergence test holds a lock during the no-op call, unlike
  `EnsureNotNullProcedureTest.isNoOpWhenAlreadyNotNull`.
- **Suggested test**: Mirror `isNoOpWhenAlreadyNotNull` for each `*_if_exists` / `*_if_absent` helper and wrapper: the
  no-op must succeed while the table is locked. Add the three missing `assertUsesTableLockSettings`, using distinct
  values (DDLR-05).

### DDLR-18: `application_name` restore is tested only in autocommit

- **Also reported as**: TQ-08
- **Severity**: Medium
- **Confidence**: High
- **Source locations**: `C/functions/ddl_utils_lib/execute_with_lock_retry.sql:68`; `T/ExecuteWithLockRetryTest.java`
  (`setsAndRestoresApplicationName`)
- **Description**: `set_config(..., true)` is transaction-local, so on an autocommit connection the implicit commit
  restores the caller's value whatever line 68 does. No test checks inside an open caller transaction, or after a 55P03
  caught by a savepoint. The equivalent `lock_timeout` tests (`AlterTableTest.restoresCallerLockTimeout*`) do this
  correctly.
- **Reproducible scenario**: Delete `:68`. The caller's transaction then shows `ddl_utils:...` in `pg_stat_activity` for
  the rest of its life, and all tests still pass.
- **Why existing tests don't catch it**: The only assertion runs after the autocommit transaction has ended.
- **Suggested test**: Inside `dsl.transaction`, run `SET LOCAL application_name = 'caller'`, call `alter_table`, and
  assert `current_setting('application_name') = 'caller'` in the same transaction. Repeat with a 55P03 caught by a
  nested savepoint.

### DDLR-19: No fault injection for 40P01, 57014, termination or raising event triggers

- **Also reported as**: TQ-09
- **Severity**: Medium
- **Confidence**: High that the gap exists. The impact is unproven.
- **Source locations**: `C/functions/ddl_utils_lib/execute_with_lock_retry.sql:62-87` (only `lock_not_available` is
  caught); the `ensure_*` procedures. No test references 40P01, 57014, `pg_cancel_backend` or `pg_terminate_backend`;
  the inherited `cancelBackend(int)` helper is unused.
- **Description**: No test pins the runner's behaviour for other errors: whether 40P01 propagates without a retry,
  whether a cancel during `pg_sleep` stops the loop at once, or whether the GUCs are restored in the caller's savepoint.
  A killed `ensure_*` backend is only simulated with direct DDL.
- **Reproducible scenario**: Each of these passes every test:
    - Wrap `:87` in `BEGIN ... EXCEPTION WHEN query_canceled THEN NULL; END`, which makes the loop uncancellable.
    - Add `WHEN deadlock_detected` to the handler, which silently retries deadlock victims.
- **Why existing tests don't catch it**: No test cancels, terminates or deadlocks a retrying call.
- **Suggested test**:
    - **Cancel during sleep**: timeout 50, sleep 2000. Wait until `wait_event = 'PgSleep'`, then `cancelBackend`. Assert
      57014 within about 200 ms, the table unchanged, and the GUCs restored.
    - **Statement timeout**: the same with `statement_timeout = 300ms`.
    - **Deadlock**: `ddl_lock_timeout = 3000`. Assert 40P01 propagates with no retry.
    - **Termination**: `pg_terminate_backend` on a gated `ensure_not_null` after step 1, then re-run and assert
      convergence.
    - **Event trigger**: a `ddl_command_end` trigger that raises. Assert no retry and a clean re-run.
    - **Lock exhaustion**: a low `max_locks_per_transaction` (in a dedicated container) against a partitioned parent
      with many partitions, asserting 53200.

### DDLR-20: Partitioned-parent paths barely tested; no test holds a lock on a single partition

- **Also reported as**: TQ-10. CL and TQ also raised a cross-cutting note about PG 16/17 support
  (see [Unconfirmed leads](#unconfirmed-leads-need-a-run-before-filing)).
- **Severity**: Medium
- **Confidence**: High
- **Source locations**:
    - Production: `C/functions/ddl_utils_lib/resolve_table_relation.sql:39-44` (accepts relkind `p` for everything);
      `C/procedures/ddl_utils/ensure_check_constraint.sql`; `ensure_foreign_key.sql`;
      `C/functions/ddl_utils_lib/add_foreign_key.sql:97-103` (`NOT VALID`)
    - Tests: `T/EnsureNotNullProcedureTest.java` (`handlesPartitionedParent`); `T/UsingIndexConstraintTest.java`. There
      are none in `EnsureCheckConstraintProcedureTest` or `EnsureForeignKeyProcedureTest`.
- **Description**: The README says partitioned parents are supported, but:
    - `ensure_check_constraint` and `ensure_foreign_key` are never run on one;
    - no wrapper is run on one;
    - no test holds a lock on one partition while the parent's ALTER recurses, which is exactly where the docs say the
      guarantees weaken (DDLR-21).
- **Reproducible scenario**:
    - Call `ensure_foreign_key` with a partitioned source table on PG 16/17 and on 18, and record the outcome. Nothing
      in the suite would notice a failure on either.
    - Hold ACCESS SHARE on one partition, then call `ensure_not_null` or `add_column` on the parent with short settings.
      The outcome is unpinned.
- **Why existing tests don't catch it**: These paths are not exercised.
- **Suggested test**:
    - Partitioned-parent variants of each `ensure_*` and of a sample of wrappers, version-gated where 16/17 legitimately
      reject them.
    - A held partition lock, asserting 55P03 within the budget and that neither the parent nor any partition changed.

---

## Low

### DDLR-21: Partitioned-parent lock docs wrong: one attempt's wait is cumulative across partitions; VALIDATE takes

`SHARE UPDATE EXCLUSIVE`

- **Also reported as**: CL-05, PC-06
- **Severity**: Low (docs). The cumulative wait can still surprise operators: for example 365 partitions × 100 ms ≈ 36 s
  in a single "100 ms" attempt.
- **Confidence**: Medium. This is from PostgreSQL behaviour, not a run: `find_all_inheritors` locks each descendant in
  turn, `lock_timeout` applies to each lock acquisition separately, and VALIDATE recurses with SHARE UPDATE EXCLUSIVE.
  The docs claims themselves were read.
- **Source locations**: `README.md:103`; `C/functions/README.md:57`; `C/procedures/README.md:185-190`; the COMMENT in
  `C/procedures/ddl_utils/ensure_not_null.sql` ("the lock/retry settings bound only the parent statement")
- **Description**:
    - The row "any of the above on a partitioned parent → ACCESS EXCLUSIVE on each partition" includes
      `validate_constraint`, which actually takes SHARE UPDATE EXCLUSIVE and does not block DML. That contradicts the
      row above it.
    - While a single attempt waits on partition k, it holds `ACCESS EXCLUSIVE` on the parent and on partitions 1..k-1.
      So one attempt can block the whole table for up to N × `ddl_lock_timeout` without ever timing out.
- **Reproducible scenario**:
    - **Staggered holders**: 50 partitions. Sessions H1..H5 each hold ROW EXCLUSIVE on a distinct partition and commit
      after about 80 ms, staggered. Run
      `ddl_utils_lib.add_check_constraint('public','pp','pp_v_ck','v >= 0',100,1000,30000)`. The attempt count stays at
      1 while the parent is AccessExclusive-locked for about 400 ms.
    - **VALIDATE**: `ALTER TABLE pp VALIDATE CONSTRAINT pp_v_ck` in an open transaction shows `ShareUpdateExclusiveLock`
      on the partitions.
- **Why existing tests don't catch it**: These are docs. `EnsureNotNullProcedureTest.handlesPartitionedParent` checks
  the end state only. `RoutineDocsDriftTest` checks signatures, not lock claims.
- **Suggested fix**: Correct the docs: show per-partition locks per operation, and the cumulative-wait caveat.
  Optionally warn on parents with many partitions.
- **Suggested regression test**: A `pg_locks` assertion on the VALIDATE recursion mode.

### DDLR-22: `ensure_*` inside a transaction block takes the table lock before failing with `2D000`

- **Also reported as**: LR-04
- **Severity**: Low (Low to Medium). The aborted transaction keeps `ACCESS EXCLUSIVE` until the client rolls back, and
  when nothing needs doing the misuse goes unnoticed.
- **Confidence**: High (*spot-checked*: in `ensure_check_constraint.sql`, the first `COMMIT` is at `:100`, after
  `add_check_constraint` at `:89`)
- **Source locations**: `C/procedures/ddl_utils/ensure_check_constraint.sql:89-100`;
  `C/procedures/ddl_utils/ensure_not_null.sql:152-163`; `C/procedures/ddl_utils/ensure_foreign_key.sql:209-237`;
  `C/procedures/README.md:99-103`
- **Description**: A CALL from `dsl.transaction`, from JDBC with autocommit off, from a transactional Liquibase
  changeset, or from a DO block runs step 1 in full, including its whole retry loop, before the `COMMIT` fails.
- **Reproducible scenario**:
    1. `CREATE TABLE public.lr4 (id int);`
    2. Session A: `BEGIN; CALL ddl_utils.ensure_check_constraint('public','lr4','lr4_chk','id > 0');` gives `2D000`. Do
       not roll back.
    3. Session C: `pg_locks` shows `AccessExclusiveLock` held by A on `lr4`.
- **Why existing tests don't catch it**: All `ensure_*` tests call in autocommit.
- **Suggested fix**: Start each procedure body with `COMMIT;`, before any lock or advisory lock. This is harmless in a
  supported autocommit CALL, and fails immediately, holding nothing, in an atomic context.
- **Suggested regression test**: CALL each procedure inside `dsl.transaction` on a target that needs work. Assert
  `2D000` and no relation lock on the target.

### DDLR-23: Budget-exhausted `55P03` discards the original error and can blame the wrong relation

- **Also reported as**: LR-05
- **Severity**: Low
- **Confidence**: High for the discard. Medium for the misattribution examples.
- **Source locations**: `C/functions/ddl_utils_lib/execute_with_lock_retry.sql:70-84`;
  `C/functions/ddl_utils_lib/alter_table.sql:66-69`
- **Description**: The final error always reads "could not acquire a lock on <target>", with no DETAIL or HINT. When the
  real blocker is the referenced table (FK validate) or a partition, the message is misleading.
- **Reproducible scenario**: Using the DDLR-01 setup, Session B runs
  `BEGIN; LOCK TABLE public.fk_p IN ACCESS EXCLUSIVE MODE;` and Session A runs
  `SELECT ddl_utils_lib.validate_constraint('public','fk_c','fk_c_p',100,100,300);`. The error names `fk_c`, but the
  blocker is `fk_p`.
- **Why existing tests don't catch it**: The give-up tests block only the named target.
- **Suggested fix**: Keep the last SQLERRM and the CONTEXT relation in `DETAIL`. Add a `HINT` pointing to
  `pg_blocking_pids()` and `explain_lock_settings`. Reword the message to "could not acquire the locks for ALTER
  TABLE <target>".
- **Suggested regression test**: The scenario, asserting that the DETAIL contains the original lock-timeout message.

### DDLR-24: `ensure_not_null` step 3 runs a full-scan `SET NOT NULL` when the validated proof has disappeared

- **Also reported as**: LR-06
- **Severity**: Low. It needs external DDL between steps, which the docs say to serialize.
- **Confidence**: High (*spot-checked*: `ensure_not_null.sql:189` gates step 3 only on `NOT l_already_not_null`)
- **Source locations**: `C/procedures/ddl_utils/ensure_not_null.sql:165-199`. Contrast
  `ensure_check_constraint.sql:126-141` and `ensure_foreign_key.sql:269-274`, which fail closed with 42704.
- **Description**: If the proof CHECK is missing at step 2/3, step 2 skips silently, and step 3 then scans the whole
  table under `ACCESS EXCLUSIVE`. That breaks the procedure's core guarantee.
- **Reproducible scenario**:
    1. Use the `EnsureNotNullProcedureTest` fixture and `gate.pauseAfterStep(2)`.
    2. Drop the proof `<table>_note_not_null_<hash>`.
    3. Run `gate.resume()`.
    4. Expected: 55000/42704, with the column still nullable. Actual: success via an unprotected full scan. To observe
       it, insert a NULL row after the drop and get 23502 at step 3, or measure the `seq_scan` delta.
- **Why existing tests don't catch it**: `doesNotDropProofWhenTheColumnIsMadeNullableBetweenSteps` covers steps 3→4
  only. `recoversFromPartialFailureAfterValidate` leaves the proof in place.
- **Suggested fix**: In step 3, require either `l_already_not_null` or a proof that exists and is validated. Otherwise
  raise 55000 ("proof constraint missing; re-run").
- **Suggested regression test**: The gate scenario.

### DDLR-25: `drop_expression` cannot handle PG 18 virtual generated columns; documented SQLSTATE is wrong

- **Also reported as**: PC-03
- **Severity**: Low
- **Confidence**: Medium (recalled: PG 18 raises 0A000 "not supported for virtual generated columns")
- **Source locations**: `C/functions/ddl_utils_lib/drop_expression.sql:22-35`; `C/functions/README.md:955`;
  `T/DropExpressionTest.java`
- **Description**: On PG 18, `GENERATED ALWAYS AS (expr)` without `STORED` creates a virtual column
  (`attgenerated = 'v'`). The docs promise 55000 or success, but the caller gets 0A000.
- **Reproducible scenario**: On PG 18,
  `CREATE TABLE public.g (a int, b int GENERATED ALWAYS AS (a * 2)); SELECT ddl_utils.drop_expression('public','g','b');`
  gives 0A000.
- **Why existing tests don't catch it**: `DropExpressionTest` uses only a `STORED` column and a plain column.
- **Suggested fix**: Pre-check `attgenerated = 'v'` and raise a documented 0A000. Document the PG 18 default.
- **Suggested regression test**: A PG 18-gated virtual-column case.

### DDLR-26: PG 18+: not-null constraints are

`pg_constraint` rows that the constraint helpers can drop, rename or collide with

- **Also reported as**: PC-05
- **Severity**: Low
- **Confidence**: Medium. That there are no `contype` filters is confirmed. The PG 18 auto-naming
  (`<table>_<column>_not_null`) is recalled.
- **Source locations**: `C/functions/ddl_utils_lib/constraint_of_other_kind_exists.sql:16-19`;
  `drop_constraint_if_exists.sql:30-33,55-59`; `drop_constraint.sql:19-31`; `rename_constraint.sql:24-36`;
  `C/procedures/ddl_utils/ensure_check_constraint.sql:59-70`; `ensure_foreign_key.sql:191-203`
- **Description**: On PG 18:
    - `drop_constraint('t_c_not_null')` silently makes the column nullable.
    - `rename_constraint` can rename these constraints.
    - `ensure_check_constraint` with the conventional name `t_c_not_null` succeeds on 17 but raises 42710 "different
      kind" on 18. A migration that passed CI on 17 then fails in production on 18.
- **Reproducible scenario**:
    1. On 17 and on 18:
       `CREATE TABLE public.t5 (id int, c text NOT NULL); CALL ddl_utils.ensure_check_constraint('public','t5','t5_c_not_null','c IS NOT NULL');`
       succeeds on 17 and gives 42710 on 18.
    2. On 18: `drop_constraint_if_exists('public','t5','t5_c_not_null')` leaves `attnotnull = false`.
- **Why existing tests don't catch it**: No test uses a not-null constraint name, and nothing branches on the server
  version.
- **Suggested fix**: Document the 18+ behaviour, and mention `'n'` in the "different kind" comments. Optionally reject
  `contype = 'n'` in `drop_constraint*` and point the caller to `drop_not_null`.
- **Suggested regression test**: Version-parameterized assertions for the calls above.

### DDLR-27: `add_primary_key_using_index` does not pre-check `indnullsnotdistinct`

- **Also reported as**: PC-07
- **Severity**: Low
- **Confidence**: Low–Medium (recalled: PG 15+ rejects a primary key on a NULLS NOT DISTINCT index)
- **Source locations**: `C/functions/ddl_utils_lib/validate_unique_index_for_attach.sql:84-96`;
  `C/functions/ddl_utils_lib/add_primary_key_using_index.sql:21-55`
- **Description**: The validator promises controlled errors before the ALTER, but this case fails inside the ALTER,
  after the lock wait, with a generic error.
- **Reproducible scenario**:
  `CREATE TABLE public.u (id int NOT NULL); CREATE UNIQUE INDEX u_idx ON public.u (id) NULLS NOT DISTINCT; SELECT ddl_utils.add_primary_key_using_index('public','u','u_pk','u_idx');`
- **Why existing tests don't catch it**: `ValidateUniqueIndexForAttachTest` and `UsingIndexConstraintTest` have no NULLS
  NOT DISTINCT case.
- **Suggested fix**: For the primary-key path, add `AND NOT ix.indnullsnotdistinct` to the validator.
- **Suggested regression test**: The scenario, asserting 42809 and that no constraint is created.

### DDLR-28: Fragment scanner ignores `standard_conforming_strings = off`

- **Also reported as**: DC-03
- **Severity**: Low. It needs a non-default but user-settable GUC.
- **Confidence**: High (traced)
- **Source locations**: `C/functions/ddl_utils_lib/has_unquoted_token.sql:148-157`; `alter_table.sql:44`;
  `assert_no_top_level_comma.sql`. The scanner is declared `IMMUTABLE` although its correct answer depends on a GUC.
- **Description**: With the setting off, `\'` inside `'...'` is an escaped quote to PostgreSQL. The scanner disagrees,
  so a separator or comma that follows can look quoted to the scanner while being code to the server.
- **Reproducible scenario**:
  `SET standard_conforming_strings = off; SELECT ddl_utils.set_column_default('public','scs_t','c',$v$'\''; DROP TABLE public.scs_victim; SELECT '\''$v$);`
  drops `scs_victim`.
- **Why existing tests don't catch it**: The tests run only with the default `on`.
- **Suggested fix**: Raise 22023 in `alter_table` and the comma assertions when the setting is `off`, or pin it on
  `execute_with_lock_retry`. Mark the scanner `STABLE` if its result depends on the GUC. Coordinate with DDLR-09.
- **Suggested regression test**: The scenario, asserting 22023 and that the victim survives.

### DDLR-29:

`add_*_using_index_if_absent` accepts a same-named constraint even when the requested index is a different, live index

- **Also reported as**: DC-07
- **Severity**: Low
- **Confidence**: High (traced)
- **Source locations**: `C/functions/ddl_utils_lib/add_unique_constraint_using_index_if_absent.sql:46-60`;
  `add_primary_key_using_index_if_absent.sql:46-60`
- **Description**: Matching by name alone is documented, because the first attach renames the index. That reasoning
  holds only when `i_index_name` no longer resolves. When it still resolves to an index other than `conindid`, the
  request is provably different, yet the call returns silently.
- **Reproducible scenario**:
  `CREATE TABLE u(tenant int NOT NULL, email text NOT NULL); ALTER TABLE u ADD CONSTRAINT u_email_uq UNIQUE (tenant, email); CREATE UNIQUE INDEX u_email_only_idx ON u(email); SELECT ddl_utils.add_unique_constraint_using_index_if_absent('public','u','u_email_uq','u_email_only_idx');`
  returns, and the new index stays unattached.
- **Why existing tests don't catch it**: The `ConvergenceTest`/`ConvergenceLibTest` cases never combine a same-named,
  same-kind constraint with a live, different index.
- **Suggested fix**: When the constraint exists and `i_index_name` resolves to an OID other than `conindid`, raise
    42710.
- **Suggested regression test**: The scenario, for both the unique and primary-key variants.

### DDLR-30: `rename_table` carries settings with the object, so a rename-swap leaves the live name without its override

- **Also reported as**: DC-08
- **Severity**: Low (a design inconsistency)
- **Confidence**: High
- **Source locations**: `C/functions/ddl_utils/rename_table.sql:28-39`;
  `C/functions/ddl_utils/move_table_lock_settings.sql:53-71`; `C/sql_changes/003-create-lock-settings.sql` (settings are
  keyed by name)
- **Description**: In the common swap (`orders` → `orders_old`, then `orders_new` → `orders`), the tuned override ends
  up on the retired table, and live `orders` falls back to the defaults. Nothing warns about this.
- **Reproducible scenario**: Set settings on `orders`, then rename `orders` → `orders_old` and `orders_new` → `orders`.
  `explain_lock_settings('public','orders')` reports the `database` source.
- **Why existing tests don't catch it**: `RenameTableTest` and `MoveTableLockSettingsTest` cover single renames only.
- **Suggested fix**: Document the swap behaviour, or add an `i_move_settings` option, or emit a NOTICE when the vacated
  name is left with no row.
- **Suggested regression test**: The swap sequence, asserting the documented behaviour.

### DDLR-31: Grant rollbacks re-grant PUBLIC EXECUTE on SECURITY DEFINER routines and global default privileges

- **Also reported as**: DC-09
- **Severity**: Low (hardening). PUBLIC has no USAGE on the schema.
- **Confidence**: High (traced)
- **Source locations**: `C/rollback/999-grant-privileges-rollback.sql:285-292,301-314,323-340,347-356,522-530`;
  `C/rollback/999-grant-privileges-for-lock-settings-health-rollback.sql:24-31`;
  `C/rollback/999-default-privileges-parity-rollback.sql:3-4`
- **Description**:
    - A partial rollback leaves the SECURITY DEFINER setters, clearers, move and prune routines executable by PUBLIC,
      contrary to AGENTS.md.
    - The parity rollback unconditionally grants global default EXECUTE to PUBLIC for the migration role, which may
      widen privileges that a sibling changelog (for example dml_utils) had already revoked.
- **Reproducible scenario**: Roll back only `999-grant-privileges-for-lock-settings-health`. Then
  `has_function_privilege('public', 'ddl_utils.prune_orphaned_lock_settings(ddl_utils.non_null_boolean, ddl_utils.non_null_boolean)', 'EXECUTE')`
  returns `true`.
- **Why existing tests don't catch it**: `PrivilegeTest` and `RoutineSecurityTest` check the forward state.
  `DefaultPrivilegesRollbackTest.rollbackRestoresPublicDefaults` asserts the PUBLIC restore as intended. The round-trip
  test is a full rollback.
- **Suggested fix**: Keep SECURITY DEFINER routines revoked from PUBLIC in the rollbacks. Note the parity rollback's
  assumption about the prior default privileges. Because this edits rollback SQL of released changesets, **confirm the
  frozen-changeset policy before acting** (README: released changesets are frozen).
- **Suggested regression test**: Roll back a single changeset, then assert that no SECURITY DEFINER routine has PUBLIC
  EXECUTE.

### DDLR-32: `lock_settings_warnings` does not flag a large `ddl_lock_timeout`; settings have no upper bound

- **Also reported as**: DC-10
- **Severity**: Low
- **Confidence**: High
- **Source locations**: `C/functions/ddl_utils/lock_settings_warnings.sql:13-26`;
  `C/sql_changes/003-create-lock-settings.sql` (only `>= 0` checks);
  `C/functions/ddl_utils/set_database_lock_settings.sql`
- **Description**: A queued ACCESS EXCLUSIVE blocks all traffic for up to `ddl_lock_timeout` on every attempt. A value
  of 30000 produces no warning. Any `ddl_utils_caller` can set values up to about 24 days database-wide.
- **Reproducible scenario**: `SELECT ddl_utils.lock_settings_warnings(30000, 1000, 30000)` returns `{}`.
- **Why existing tests don't catch it**: `LockSettingsWarningsTest` covers only the zero and overshoot cases.
- **Suggested fix**: Warn when `ddl_lock_timeout` exceeds about 2000 ms. Consider CHECK upper bounds in a new changeset.
  Include the DDLR-10 `deadlock_timeout` warning.
- **Suggested regression test**: A warning is present for (30000, 1000, 30000) and absent for (100, 1000, 30000).

### DDLR-33: Race-based concurrency tests are probabilistic and no lock test has a timeout, so CI can hang

- **Also reported as**: TQ-11
- **Severity**: Low
- **Confidence**: Medium (*spot-checked*: no `@Timeout` and no `junit.jupiter.execution.timeout.default`)
- **Source locations**: `T/EnsureCheckConstraintProcedureTest.java` (`concurrentCallsAreSerialized`),
  `T/ConvergenceTest.java`, `T/EnsureNotNullProcedureTest.java` (`concurrentCallsConverge`),
  `T/ForeignKeyPreLockTest.java`; the POMs; the reusable `maven.yml` (no `timeout-minutes`)
- **Description**: The CyclicBarrier tests detect a missing `acquire_operation_lock` only if the race window is hit. A
  mutation that never exhausts the budget hangs CI until GitHub's 6-hour limit instead of failing; for example, moving
  the `l_started_at` capture inside the loop.
- **Reproducible scenario**: Delete the `acquire_operation_lock` call in `ensure_check_constraint`.
  `concurrentCallsAreSerialized` then fails only intermittently.
- **Why existing tests don't catch it**: These tests are races, and there are no timeouts.
- **Suggested test**: Make the serialization tests deterministic by holding the advisory key (as `AdvisoryLockStepGate`
  does). Set `junit.jupiter.execution.timeout.default` (for example 60 s), or put `@Timeout` on the lock tests.

### DDLR-34: Release gate runs PG 17 only; reusable-workflow SHAs out of step with the submodule

- **Also reported as**: TQ-12
- **Severity**: Low
- **Confidence**: High
- **Source locations**: `.github/workflows/maven.yml:24-29`, `release.yml:37-40`, `postgres-bleeding-edge.yml:22`, the
  `scripts` submodule
- **Description**:
    - Pull requests run `verify` on 16–19, but the release workflow runs only 17. AGENTS.md mitigates this by allowing
      tags only on commits CI has built green.
    - The workflow pins differ: `maven.yml` 593fcd4, `release.yml` 16adb44, `postgres-bleeding-edge.yml` a67337d. The
      submodule is at e2ddad9, and AGENTS.md asks for these to be kept in step.
    - The only version-gated test is `UsingIndexConstraintTest` (≥ 18).
- **Reproducible scenario**: Compare the `uses:` SHAs in the three workflow files with `git submodule status`.
- **Why existing tests don't catch it**: This is CI configuration.
- **Suggested fix**: Run the release gate on the full matrix, or require the green PR matrix for that SHA. Align the
  pins.
- **Suggested regression test**: Optionally, a CI check that every `uses:` SHA equals the submodule commit.

### DDLR-35: Docs claim `execute_with_lock_retry` is the only dynamic-SQL routine; `add_identity` also uses `EXECUTE`

- **Also reported as**: a cross-cutting note from LR and CL
- **Severity**: Low (docs)
- **Confidence**: High (*spot-checked*: `add_identity.sql:79`
  `EXECUTE pg_catalog.format('SELECT pg_catalog.max(%I)::bigint FROM %I.%I', ...)`)
- **Source locations**: `C/functions/ddl_utils_lib/add_identity.sql:79`; `README.md` ("What is in the box": "the only
  routine that executes dynamic SQL"); AGENTS.md; the COMMENT on `execute_with_lock_retry`
- **Description**: The claim is inaccurate. The `EXECUTE` uses `%I` quoting and is safe, but reviewers and security
  audits rely on the claim.
- **Reproducible scenario**: `grep -rn "EXECUTE " C/functions` shows both routines.
- **Why existing tests don't catch it**: These are docs.
- **Suggested fix**: Reword to "the only routine that executes caller-influenced statement text", or list `add_identity`
  's catalog-built scan.
- **Suggested regression test**: None.

---

## Unconfirmed leads (need a run before filing)

1. **A partitioned source with `ensure_foreign_key` / `add_foreign_key` on PG 16/17.**
    - The helpers always add the key `NOT VALID` (`add_foreign_key.sql:103`) and accept relkind `p`.
    - PostgreSQL 18's release notes include "Allow NOT VALID foreign key constraints on partitioned tables" (recalled).
      If so, the call fails with a raw server error on 16/17, which CI covers, while the README advertises partitioned
      parents.
    - Run it on a 16 image. If confirmed, either fall back to a validated add on 16/17 (with the lock implications
      documented) or reject it up front with 0A000, and fold the result into DDLR-20.
2. **Retry storms.** The sleep has no jitter, so many sessions retrying DDL on one table could keep the lock queue
   occupied. The concurrency reviewer judged this unlikely, because Liquibase's own lock serializes migrations. File it
   only if multi-runner use is supported.
3. **Autovacuum attribution.** Whether a `55P03` caused by autovacuum is common in practice (DDLR-10) is worth measuring
   with the benchmark tables before deciding whether to add an opt-in autovacuum cancel.

## Areas reviewed with no findings

- **`execute_with_lock_retry` GUC handling.** `lock_timeout` and `application_name` are set transaction-locally, outside
  the per-attempt subtransaction. They are restored on success and reverted on rollback, with no leak across procedure
  `COMMIT`s. The behaviour is correct apart from the gap in the DDLR-18 test.
- **Per-attempt subtransaction.** A failed attempt releases every lock that statement took, including partial recursion
  into partitions. Failed lock attempts assign no XID.
- **Exception filter.** Only 55P03 is retried. 57014, 40P01 and every other error propagate unchanged. `pg_sleep` is
  cancellable. The `RAISE` uses the context as a parameter, not as a format string.
- **Budget accounting.** `clock_timestamp()` is captured once. The sleep counts toward the budget.
  `statement_duration = 0` means exactly one attempt. The overshoot is documented. Integer overflow would need more than
  24 days.
- **Advisory-lock keys.** They are JSON-encoded, sorted under `COLLATE "C"`, and xact-scoped, so they cannot leak and
  are re-entrant within a transaction. The 64-bit hash collision risk is negligible. Reciprocal `ensure_foreign_key`
  calls serialize through the sorted-pair key.
- **TOCTOU in the `*_if_absent` / `*_if_exists` / `ensure_*` checks.** The races fail closed (42710, IF EXISTS no-op,
  42P01/42704). Name-addressed retargeting is documented.
- **Identifier quoting.** Every structured helper uses `%I`/`quote_identifiers`. There are 63-byte guards on every
  identifier path, including `rename_table`'s dot rejection.
- **`assert_allowed_keyword` allow-lists.** They are case-insensitive and fail closed. `add_columns` type validation
  through `to_regtype` rejects stacked clauses.
- **Fragment scanner.** E-strings (including the identifier-suffix case), `U&` literals, nested block comments, CR line
  endings, bracket depth, and stray-closer clamping are all handled, except for DDLR-09 and DDLR-28.
- **`foreign_key_definition_matches` on PG ≤ 17.** It compares the column mapping as a multiset (EXCEPT ALL), plus
  actions, match type and deferrability.
- **Settings cascade.** It resolves whole rows, table → schema → database. There are no partial rows, because every
  column is NOT NULL. Source reporting is accurate. `move_table_lock_settings` is a single statement, and
  `prune_orphaned_lock_settings` defaults to a dry run.
- **SECURITY DEFINER routines.** They pin `search_path = pg_catalog, pg_temp` and schema-qualify their objects. Forward
  grants revoke PUBLIC everywhere. The definer allow-list is limited to the seven settings mutators.
- **Frozen changesets.** `sql_changes/00*` and `rollback/00*` are unchanged since the v1.8.0 rebaseline.
- **PostgreSQL versions.** The CI matrix runs 16–19 for pull requests. `SET COMPRESSION`, `SET STORAGE` recursion,
  identity on partitioned tables, and `ADD CONSTRAINT ... USING INDEX` rejection on partitioned indexes all behave
  consistently across the supported versions.
- **Managed services.** The changelog needs no extension. `ALTER DEFAULT PRIVILEGES` without `FOR ROLE` works without
  superuser. The `sqlCheck` preconditions use `to_regrole`/`has_database_privilege`.
- **Test-suite strengths.** `lock_timeout` restore on success and failure, the fragment-scanner unit tests, the
  identifier-length guards, the deterministic `AdvisoryLockStepGate` interleavings for `ensure_not_null`, data-error
  recovery in `ensure_*`, FK definition matching (actions, match, deferrability, mapping), and the fail-closed contract
  tests (plpgsql_check, the security-definer allow-list, signatures, rollback, round-trip, reapply).
