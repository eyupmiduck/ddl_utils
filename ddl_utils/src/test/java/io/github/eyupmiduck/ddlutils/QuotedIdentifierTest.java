package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.ddlutils.jooq.ddl_utils.Routines;
import io.github.eyupmiduck.ddlutils.jooq.ddl_utils.tables.records.ExplainLockSettingsRecord;
import org.jooq.Record;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the quoting boundary with a schema and table that contain spaces,
 * uppercase letters, an embedded quote and dots:
 * {@code "Ddl ""Q"".s"."Tbl.X"}. Every wrapper, every ensure_* procedure
 * (including recovery from a partial state), the per-table settings lookup, the
 * foreign-key pre-lock and an injection-shaped table name run through it.
 */
class QuotedIdentifierTest extends PostgresTestBase {

    private static final String SCHEMA = "Ddl \"Q\".s";
    private static final String TABLE = "Tbl.X";
    private static final String REFERENCED = "Ref.Y";
    private static final String SECOND = "Second.Z";
    private static final String RENAMED = "Tbl Renamed \"Q\"";

    private static String qualified(String schema, String table) {
        return quoteIdentifier(schema) + "." + quoteIdentifier(table);
    }

    @BeforeEach
    void createQuotedObjects() throws Exception {
        executeAsSuperuser("CREATE SCHEMA " + quoteIdentifier(SCHEMA)
                + " AUTHORIZATION " + quoteIdentifier(TEST_USER));
        dsl.execute("CREATE TABLE " + qualified(SCHEMA, TABLE) + " ("
                + quoteIdentifier("Id") + " int NOT NULL, "
                + quoteIdentifier("Note") + " text, "
                + quoteIdentifier("Parent Id") + " int, "
                + quoteIdentifier("Parent2 Id") + " int, "
                + quoteIdentifier("Code") + " text, "
                + quoteIdentifier("Ident") + " int NOT NULL)");
        dsl.execute("CREATE TABLE " + qualified(SCHEMA, REFERENCED) + " ("
                + quoteIdentifier("Id") + " int NOT NULL PRIMARY KEY)");
        dsl.execute("CREATE TABLE " + qualified(SCHEMA, SECOND) + " ("
                + quoteIdentifier("Id") + " int NOT NULL, "
                + quoteIdentifier("Code") + " text)");
    }

    @AfterEach
    void dropQuotedObjects() throws Exception {
        clearTableLockSettings(SCHEMA, TABLE);
        clearTableLockSettings(SCHEMA, RENAMED);
        clearTableLockSettings(SCHEMA, REFERENCED);
        clearTableLockSettings(SCHEMA, SECOND);
        clearSchemaLockSettings(SCHEMA);
        executeAsSuperuser("DROP SCHEMA IF EXISTS " + quoteIdentifier(SCHEMA) + " CASCADE");
    }

    /**
     * Column, table, identity, expression and constraint wrappers each reach the
     * quoted schema/table and preserve quoted column and constraint names.
     */
    @Test
    void wrappersOperateOnQuotedSchemaAndTableNames() {
        Routines.addColumn(dsl.configuration(), SCHEMA, TABLE, "Added", "int", true, null);
        assertTrue(hasColumn(SCHEMA, TABLE, "Added"));

        Routines.addColumns(dsl.configuration(), SCHEMA, TABLE,
                new String[]{"Added1", "Added 2"}, new String[]{"int", "text"},
                new String[]{null, null}, new Boolean[]{true, true});
        assertTrue(hasColumn(SCHEMA, TABLE, "Added1"));
        assertTrue(hasColumn(SCHEMA, TABLE, "Added 2"));

        Routines.renameColumn(dsl.configuration(), SCHEMA, TABLE, "Added1", "Renamed 1");
        assertFalse(hasColumn(SCHEMA, TABLE, "Added1"));
        assertTrue(hasColumn(SCHEMA, TABLE, "Renamed 1"));

        Routines.setColumnDefault(dsl.configuration(), SCHEMA, TABLE, "Added 2", "'x'");
        assertColumnDefault(SCHEMA, TABLE, "Added 2", "'x'");
        Routines.dropColumnDefault(dsl.configuration(), SCHEMA, TABLE, "Added 2");
        assertNoColumnDefault(SCHEMA, TABLE, "Added 2");

        Routines.setColumnStorage(dsl.configuration(), SCHEMA, TABLE, "Added 2", "EXTERNAL");
        assertEquals("external", columnStorage(SCHEMA, TABLE, "Added 2"));
        Routines.setColumnCompression(dsl.configuration(), SCHEMA, TABLE, "Added 2", "lz4");
        assertEquals("lz4", columnCompression(SCHEMA, TABLE, "Added 2"));

        Routines.setNotNull(dsl.configuration(), SCHEMA, TABLE, "Note");
        assertNotNullable(SCHEMA, TABLE, "Note");
        Routines.dropNotNull(dsl.configuration(), SCHEMA, TABLE, "Note");
        assertNullable(SCHEMA, TABLE, "Note");

        Routines.dropColumn(dsl.configuration(), SCHEMA, TABLE, "Added");
        assertFalse(hasColumn(SCHEMA, TABLE, "Added"));
        Routines.dropColumns(dsl.configuration(), SCHEMA, TABLE, new String[]{"Renamed 1", "Added 2"});
        assertFalse(hasColumn(SCHEMA, TABLE, "Renamed 1"));
        assertFalse(hasColumn(SCHEMA, TABLE, "Added 2"));

        Routines.addColumn(dsl.configuration(), SCHEMA, TABLE, "Temp", "int", true, null);
        Routines.dropColumnIfExists(dsl.configuration(), SCHEMA, TABLE, "Temp");
        assertFalse(hasColumn(SCHEMA, TABLE, "Temp"));
        Routines.dropColumnIfExists(dsl.configuration(), SCHEMA, TABLE, "Absent");

        dsl.execute("ALTER TABLE " + qualified(SCHEMA, TABLE) + " ADD COLUMN "
                + quoteIdentifier("Generated") + " int GENERATED ALWAYS AS ("
                + quoteIdentifier("Id") + " * 2) STORED");
        Routines.dropExpression(dsl.configuration(), SCHEMA, TABLE, "Generated");
        assertFalse(isGenerated(SCHEMA, TABLE, "Generated"));

        Routines.addIdentity(dsl.configuration(), SCHEMA, TABLE, "Ident", "BY DEFAULT");
        assertEquals("d", columnIdentity(SCHEMA, TABLE, "Ident"));
        Routines.dropIdentity(dsl.configuration(), SCHEMA, TABLE, "Ident", true);
        assertEquals("", columnIdentity(SCHEMA, TABLE, "Ident"));

        Routines.addCheckConstraint(dsl.configuration(), SCHEMA, TABLE, "Mixed Check",
                quoteIdentifier("Id") + " > 0");
        assertNotValidated(SCHEMA, TABLE, "Mixed Check");
        io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines.validateConstraint(
                dsl.configuration(), SCHEMA, TABLE, "Mixed Check",
                DDL_LOCK_TIMEOUT, SLEEP_TIME, STATEMENT_DURATION);
        assertValidated(SCHEMA, TABLE, "Mixed Check");
        Routines.renameConstraint(dsl.configuration(), SCHEMA, TABLE, "Mixed Check", "Renamed Check");
        assertFalse(constraintExists(SCHEMA, TABLE, "Mixed Check"));
        assertTrue(constraintExists(SCHEMA, TABLE, "Renamed Check"));
        Routines.dropConstraint(dsl.configuration(), SCHEMA, TABLE, "Renamed Check");
        assertFalse(constraintExists(SCHEMA, TABLE, "Renamed Check"));

        Routines.addCheckConstraint(dsl.configuration(), SCHEMA, TABLE, "DropMe",
                quoteIdentifier("Id") + " > 0");
        Routines.dropConstraintIfExists(dsl.configuration(), SCHEMA, TABLE, "DropMe");
        assertFalse(constraintExists(SCHEMA, TABLE, "DropMe"));
        Routines.dropConstraintIfExists(dsl.configuration(), SCHEMA, TABLE, "Absent");
    }

    /**
     * Foreign-key and USING INDEX wrappers use the quoted schema/table names,
     * including the FK pre-lock and the if-absent convergence helpers.
     */
    @Test
    void foreignKeyAndIndexWrappersOperateOnQuotedNames() {
        dsl.execute("INSERT INTO " + qualified(SCHEMA, REFERENCED) + " ("
                + quoteIdentifier("Id") + ") VALUES (1)");
        dsl.execute("INSERT INTO " + qualified(SCHEMA, TABLE) + " ("
                + quoteIdentifier("Id") + ", " + quoteIdentifier("Note") + ", "
                + quoteIdentifier("Parent Id") + ", " + quoteIdentifier("Ident")
                + ") VALUES (1, 'a', 1, 0)");

        Routines.addForeignKey(dsl.configuration(), SCHEMA, TABLE, "Quoted FK",
                new String[]{"Parent Id"}, SCHEMA, REFERENCED, new String[]{"Id"});
        assertTrue(constraintExists(SCHEMA, TABLE, "Quoted FK"));
        assertNotValidated(SCHEMA, TABLE, "Quoted FK");
        io.github.eyupmiduck.ddlutils.jooq.ddl_utils_lib.Routines.validateConstraint(
                dsl.configuration(), SCHEMA, TABLE, "Quoted FK",
                DDL_LOCK_TIMEOUT, SLEEP_TIME, STATEMENT_DURATION);
        assertValidated(SCHEMA, TABLE, "Quoted FK");

        dsl.execute("CREATE UNIQUE INDEX " + quoteIdentifier("source_pk_idx") + " ON "
                + qualified(SCHEMA, TABLE) + " (" + quoteIdentifier("Id") + ")");
        Routines.addPrimaryKeyUsingIndex(dsl.configuration(), SCHEMA, TABLE, "Quoted PK", "source_pk_idx");
        assertEquals("p", constraintType(SCHEMA, "Quoted PK"));

        dsl.execute("CREATE UNIQUE INDEX code_idx ON " + qualified(SCHEMA, TABLE)
                + " (" + quoteIdentifier("Code") + ")");
        Routines.addUniqueConstraintUsingIndex(dsl.configuration(), SCHEMA, TABLE, "Quoted UQ", "code_idx");
        assertEquals("u", constraintType(SCHEMA, "Quoted UQ"));

        dsl.execute("CREATE UNIQUE INDEX " + quoteIdentifier("second_id_idx") + " ON "
                + qualified(SCHEMA, SECOND) + " (" + quoteIdentifier("Id") + ")");
        Routines.addPrimaryKeyUsingIndexIfAbsent(dsl.configuration(), SCHEMA, SECOND,
                "Second PK", "second_id_idx");
        Routines.addPrimaryKeyUsingIndexIfAbsent(dsl.configuration(), SCHEMA, SECOND,
                "Second PK", "second_id_idx");
        assertEquals("p", constraintType(SCHEMA, "Second PK"));

        dsl.execute("CREATE UNIQUE INDEX second_code_idx ON " + qualified(SCHEMA, SECOND)
                + " (" + quoteIdentifier("Code") + ")");
        Routines.addUniqueConstraintUsingIndexIfAbsent(dsl.configuration(), SCHEMA, SECOND,
                "Second UQ", "second_code_idx");
        Routines.addUniqueConstraintUsingIndexIfAbsent(dsl.configuration(), SCHEMA, SECOND,
                "Second UQ", "second_code_idx");
        assertEquals("u", constraintType(SCHEMA, "Second UQ"));
    }

    /**
     * Each ensure_* procedure resolves the quoted names, creates/uses its own
     * generated constraint names safely (including the ensure_not_null proof
     * hash), and recovers from a NOT VALID partial state on a re-run.
     */
    @Test
    void ensureProceduresUseQuotedNamesAndRecoverFromPartialState() {
        dsl.execute("INSERT INTO " + qualified(SCHEMA, REFERENCED) + " ("
                + quoteIdentifier("Id") + ") VALUES (1)");
        dsl.execute("INSERT INTO " + qualified(SCHEMA, TABLE) + " ("
                + quoteIdentifier("Id") + ", " + quoteIdentifier("Note") + ", "
                + quoteIdentifier("Parent Id") + ", " + quoteIdentifier("Ident")
                + ") VALUES (1, 'a', 1, 0)");

        simulateNotNullCheckAdded(SCHEMA, TABLE, "Note");
        assertEquals(1, notNullProofConstraintCount(SCHEMA, TABLE, "Note"));
        Routines.ensureNotNull(dsl.configuration(), SCHEMA, TABLE, "Note");
        assertNotNullable(SCHEMA, TABLE, "Note");
        assertEquals(0, notNullProofConstraintCount(SCHEMA, TABLE, "Note"));
        Routines.ensureNotNull(dsl.configuration(), SCHEMA, TABLE, "Note");

        dsl.execute("ALTER TABLE " + qualified(SCHEMA, TABLE) + " ADD CONSTRAINT "
                + quoteIdentifier("Quoted Check") + " CHECK (" + quoteIdentifier("Id") + " > 0) NOT VALID");
        Routines.ensureCheckConstraint(dsl.configuration(), SCHEMA, TABLE, "Quoted Check",
                quoteIdentifier("Id") + " > 0");
        assertValidated(SCHEMA, TABLE, "Quoted Check");

        dsl.execute("ALTER TABLE " + qualified(SCHEMA, TABLE) + " ADD CONSTRAINT "
                + quoteIdentifier("Quoted Ensure FK") + " FOREIGN KEY (" + quoteIdentifier("Parent Id")
                + ") REFERENCES " + qualified(SCHEMA, REFERENCED) + " (" + quoteIdentifier("Id")
                + ") NOT VALID");
        Routines.ensureForeignKey(dsl.configuration(), SCHEMA, TABLE, "Quoted Ensure FK",
                new String[]{"Parent Id"}, SCHEMA, REFERENCED, new String[]{"Id"});
        assertValidated(SCHEMA, TABLE, "Quoted Ensure FK");
        Routines.ensureForeignKey(dsl.configuration(), SCHEMA, TABLE, "Quoted Ensure FK",
                new String[]{"Parent Id"}, SCHEMA, REFERENCED, new String[]{"Id"});
    }

    /**
     * The table-level settings row is found for quoted names, a give-up under a
     * lock uses that table's own distinct budget and names the quoted table,
     * and rename_table moves the row to the quoted destination name.
     */
    @Test
    void settingsAndRenameUseQuotedNames() throws Exception {
        setTableLockSettings(SCHEMA, TABLE, DISTINCT_DDL_LOCK_TIMEOUT,
                DISTINCT_SLEEP_TIME, DISTINCT_STATEMENT_DURATION);
        assertNotNull(getTableLockSettings(SCHEMA, TABLE));
        assertLockSettings(getLockSettings(SCHEMA, TABLE),
                DISTINCT_DDL_LOCK_TIMEOUT, DISTINCT_SLEEP_TIME, DISTINCT_STATEMENT_DURATION);
        ExplainLockSettingsRecord explained =
                Routines.explainLockSettings(dsl.configuration(), SCHEMA, TABLE).getFirst();
        assertEquals("table", explained.getSource());
        assertEquals(DISTINCT_DDL_LOCK_TIMEOUT, explained.getDdlLockTimeout());

        long tableOid = relationOid(qualified(SCHEMA, TABLE));
        try (Connection holder = openTestConnection()) {
            holder.setAutoCommit(false);
            executeStatement(holder, "LOCK TABLE " + qualified(SCHEMA, TABLE) + " IN ACCESS SHARE MODE");
            int holderPid = backendPid(holder);
            awaitRelationLock(holderPid, tableOid, "AccessShareLock");

            long started = System.nanoTime();
            DataAccessException failure = assertThrows(DataAccessException.class,
                    () -> Routines.addColumn(dsl.configuration(), SCHEMA, TABLE,
                            "Blocked", "int", true, null));
            long elapsed = (System.nanoTime() - started) / 1_000_000;

            assertEquals("55P03", failure.sqlState());
            assertTrue(elapsed >= DISTINCT_STATEMENT_DURATION,
                    () -> "the quoted table's own distinct budget was not used: " + elapsed + " ms");
            assertTrue(elapsed < DISTINCT_GIVE_UP_MILLIS);
            String message = failure.getMessage();
            assertTrue(message.contains("retry budget " + DISTINCT_STATEMENT_DURATION + " ms"),
                    () -> "the quoted table's settings were not found: " + message);
            assertTrue(message.contains(quoteIdentifier(SCHEMA) + "." + quoteIdentifier(TABLE)),
                    () -> "the error should name the quoted table: " + message);
            Matcher matcher = Pattern.compile(
                    "after (\\d+) attempt\\(s\\) in \\d+ ms \\(retry budget "
                            + DISTINCT_STATEMENT_DURATION + " ms\\)").matcher(message);
            assertTrue(matcher.find(), () -> "unexpected message: " + message);
            int attempts = Integer.parseInt(matcher.group(1));
            assertTrue(attempts >= 3 && attempts <= 4,
                    () -> "unexpected attempt count for the quoted table's settings: " + attempts);
            assertFalse(hasColumn(SCHEMA, TABLE, "Blocked"));
            holder.rollback();
        }

        Routines.renameTable(dsl.configuration(), SCHEMA, TABLE, RENAMED);
        assertFalse(tableExists(SCHEMA, TABLE));
        assertTrue(tableExists(SCHEMA, RENAMED));
        assertNull(getTableLockSettings(SCHEMA, TABLE));
        Record moved = getTableLockSettings(SCHEMA, RENAMED);
        assertNotNull(moved, "the settings row must move to the quoted new name");
        assertLockSettings(moved, DISTINCT_DDL_LOCK_TIMEOUT, DISTINCT_SLEEP_TIME,
                DISTINCT_STATEMENT_DURATION);
    }

    /**
     * A table name that looks like an injection is quoted as one identifier:
     * the missing relation fails with 42P01 and the victim table survives.
     */
    @Test
    void injectionShapedTableNameIsQuotedAsOneIdentifier() {
        dsl.execute("CREATE TABLE " + qualified(SCHEMA, "y") + " (id int)");

        assertSqlState("42P01", () -> Routines.addColumn(dsl.configuration(), SCHEMA,
                "x; DROP TABLE y", "c", "int", true, null));

        assertTrue(tableExists(SCHEMA, "y"), "the injected DROP TABLE must not run");
    }

    private void awaitRelationLock(int pid, long relationOid, String mode) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Boolean held = Objects.requireNonNull(dsl.fetchOne("""
                    SELECT EXISTS (
                        SELECT 1 FROM pg_locks
                        WHERE pid = ? AND locktype = 'relation'
                          AND relation = ? AND mode = ? AND granted
                    )
                    """, pid, relationOid, mode)).get(0, Boolean.class);
            if (Boolean.TRUE.equals(held)) {
                return;
            }
            Thread.sleep(20);
        }
        fail("the holder did not acquire " + mode + " on the quoted table");
    }
}
