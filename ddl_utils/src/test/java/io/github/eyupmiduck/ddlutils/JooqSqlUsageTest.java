package io.github.eyupmiduck.ddlutils;

import io.github.eyupmiduck.changelogvalidator.JooqSqlUsageCheck;
import io.github.eyupmiduck.changelogvalidator.testing.JooqSqlUsageContract;
import io.github.eyupmiduck.changelogvalidator.testing.ProjectProfile;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;

/**
 * Applies the shared {@link JooqSqlUsageContract} to ddl_utils: Java test
 * sources may execute raw SQL only in the documented exceptions, not against
 * the generated ddl_utils schemas, tables or routines.
 */
class JooqSqlUsageTest extends JooqSqlUsageContract {

    private static JooqSqlUsageCheck.AllowedRawSql allowed(String file, String sqlContains,
                                                           String reason) {
        return new JooqSqlUsageCheck.AllowedRawSql(
                Path.of("io", "github", "eyupmiduck", "ddlutils", file), sqlContains, reason);
    }

    /**
     * The one shared ddl_utils profile, so the generated schemas come from the
     * same managed schema list as the other contracts.
     *
     * @return the ddl_utils profile
     */
    @Override
    protected ProjectProfile projectProfile() {
        return PostgresTestBase.PROFILE;
    }

    /**
     * Project-specific owner/superuser helpers execute raw SQL from their first
     * argument, so future raw DML against generated schemas is caught too.
     *
     * @return the extra raw-SQL helper method names
     */
    @Override
    protected Collection<String> additionalRawSqlMethods() {
        return List.of("executeAsOwner", "executeAsSuperuser");
    }

    /**
     * Justified raw-SQL exceptions: SQL default-argument omission that jOOQ's
     * generated routines require explicitly, malformed non-1-based or typed
     * NULL array literals that Java arrays cannot bind, and a composite return
     * type that is not generated as a UDT.
     *
     * @return the allow-list entries
     */
    @Override
    protected Collection<JooqSqlUsageCheck.AllowedRawSql> allowedRawSql() {
        return List.of(
                allowed("AddColumnTest.java", "ddl_utils_lib.add_column",
                        "the test omits the optional parameter to verify the SQL default; jOOQ's generated routine requires every parameter"),
                allowed("AddColumnsTest.java", "ddl_utils_lib.add_columns",
                        "0-based nullable/name array literals exercise the 1-based guard and cannot be expressed as Java arrays"),
                allowed("AssertEqualCardinalityTest.java",
                        "ddl_utils_lib.assert_equal_cardinality",
                        "jOOQ's generated routine renders a NULL array for the polymorphic anyarray parameter as the invalid cast any[], so NULL-array cases supply typed SQL NULL literals"),
                allowed("AssertNonBlankElementsTest.java",
                        "ddl_utils_lib.assert_non_blank_elements",
                        "the 0-based array literal exercises the 1-based guard and cannot be expressed as a Java array"),
                allowed("AssertOneBasedTest.java", "ddl_utils_lib.assert_one_based",
                        "0-based/2-based array literals and a typed NULL array exercise the lower-bound guard and cannot be bound through the generated anyarray routine"),
                allowed("DropRenameColumnTest.java", "ddl_utils_lib.drop_columns",
                        "the 0-based array literal exercises the 1-based guard and cannot be expressed as a Java array"),
                allowed("PruneLockSettingsTest.java", "ddl_utils.prune_orphaned_lock_settings()",
                        "the no-argument call verifies the SQL defaults; jOOQ's generated routine requires every parameter"),
                allowed("QuoteIdentifiersTest.java", "ddl_utils_lib.quote_identifiers",
                        "the call omits the optional prefix to verify the SQL default; jOOQ's generated routine requires every parameter"),
                allowed("TableLockSettingsLibTest.java", "ddl_utils_lib.table_lock_settings",
                        "the composite return type ddl_utils.lock_settings is not generated as a UDT, so its fields cannot be projected through jOOQ"));
    }
}
