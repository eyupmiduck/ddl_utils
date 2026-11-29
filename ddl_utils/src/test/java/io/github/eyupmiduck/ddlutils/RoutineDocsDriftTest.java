package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.changelogvalidator.testing.TestResources;
import org.jooq.Record;
import org.jooq.Result;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that the routine documentation tracks the routines the changelog
 * actually creates: every heading in {@code changes/functions/README.md} names a
 * function that exists, every function has a heading there, and the same holds
 * for {@code changes/procedures/README.md} and procedures. Headings that
 * abbreviate the explicit lock-settings tail (for example {@code settings...})
 * are checked for the routine name only, because the abbreviation is deliberate.
 */
class RoutineDocsDriftTest extends PostgresTestBase {

    private static final String FUNCTIONS_README = "db/changelog/changes/functions/README.md";
    private static final String PROCEDURES_README = "db/changelog/changes/procedures/README.md";

    /** Matches a routine reference such as {@code ddl_utils_lib.add_column(...)}. */
    private static final Pattern ROUTINE_HEADING =
            Pattern.compile("\\b(ddl_utils(?:_lib)?\\.[a-z0-9_]+)\\(([^)]*)\\)");

    private static final String CATALOG_QUERY = """
            SELECT n.nspname || '.' || p.proname AS name,
                   p.prokind::text AS kind,
                   pg_catalog.array_to_string(p.proargnames[1:p.pronargs], ',') AS args
            FROM pg_catalog.pg_proc AS p
            JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
            WHERE n.nspname IN ('ddl_utils', 'ddl_utils_lib')
            """;

    /**
     * Every function the changelog creates has a heading in the functions README
     * and every routine heading there names a real function, with matching
     * argument names unless the heading abbreviates the settings tail.
     *
     * @throws IOException if the README cannot be read
     */
    @Test
    void functionsReadmeMatchesCatalog() throws IOException {
        assertDocumentationMatches(FUNCTIONS_README, "f");
    }

    /**
     * Every procedure the changelog creates has a heading in the procedures
     * README and every routine heading there names a real procedure. A routine
     * documented under the wrong kind (the 1.10 {@code set_not_null} mix-up) is
     * reported by this test.
     *
     * @throws IOException if the README cannot be read
     */
    @Test
    void proceduresReadmeMatchesCatalog() throws IOException {
        assertDocumentationMatches(PROCEDURES_README, "p");
    }

    private void assertDocumentationMatches(String resource, String kind) throws IOException {
        Map<String, List<String>> documented = documentedRoutines(resource);
        Map<String, List<String>> catalog = catalogRoutines(kind);

        assertEquals(new TreeSet<>(catalog.keySet()), new TreeSet<>(documented.keySet()),
                () -> "the " + resource + " headings and the " + kind + " routines have drifted apart");

        documented.forEach((name, arguments) -> {
            List<String> catalogArguments = catalog.get(name);
            if (arguments == null) {
                return;
            }
            assertNotNull(catalogArguments, () -> name + " is documented but has no catalog signature");
            assertEquals(catalogArguments, arguments,
                    () -> "the heading argument names for " + name + " have drifted from the catalog");
        });
    }

    /**
     * Reads the routine headings and their argument lists from one README. A
     * heading may put the routine reference on the following line, which the
     * formatter does for long signatures.
     *
     * @param resource the classpath resource of the README
     * @return routine name to argument names, or to {@code null} when the heading
     *         abbreviates the settings tail
     * @throws IOException if the resource cannot be read
     */
    private Map<String, List<String>> documentedRoutines(String resource) throws IOException {
        List<String> lines = TestResources.read(resource).lines().toList();
        Map<String, List<String>> routines = new LinkedHashMap<>();
        for (int index = 0; index < lines.size(); index++) {
            String heading = lines.get(index).strip();
            if (!heading.startsWith("###")) {
                continue;
            }
            String candidate = heading.substring(3).strip();
            if (!candidate.contains("(")) {
                int next = index + 1;
                while (next < lines.size() && lines.get(next).isBlank()) {
                    next++;
                }
                if (next == lines.size()) {
                    continue;
                }
                candidate = lines.get(next).strip();
            }
            Matcher matcher = ROUTINE_HEADING.matcher(candidate);
            if (!matcher.find()) {
                continue;
            }
            routines.put(matcher.group(1), documentedArguments(matcher.group(2)));
        }
        assertTrue(routines.size() > 0, () -> "no routine headings found in " + resource);
        return routines;
    }

    /**
     * Splits a heading's argument list into names. Returns {@code null} for the
     * abbreviated {@code settings...} form, which names the explicit tail only in
     * prose.
     *
     * @param arguments the text between the heading's parentheses
     * @return the argument names, or {@code null} when abbreviated
     */
    private static List<String> documentedArguments(String arguments) {
        if (arguments.contains("...")) {
            return null;
        }
        return Arrays.stream(arguments.replace("[", "").replace("]", "").split(","))
                .map(String::strip)
                .filter(argument -> !argument.isEmpty())
                .map(argument -> argument.split("\\s+")[0])
                .toList();
    }

    private Map<String, List<String>> catalogRoutines(String kind) {
        Result<Record> rows = dsl.fetch(CATALOG_QUERY);
        Map<String, List<String>> routines = new LinkedHashMap<>();
        rows.forEach(row -> {
            if (!kind.equals(row.get("kind", String.class))) {
                return;
            }
            String args = row.get("args", String.class);
            routines.put(row.get("name", String.class),
                    args == null || args.isEmpty() ? List.of() : Arrays.asList(args.split(",")));
        });
        return routines;
    }
}
