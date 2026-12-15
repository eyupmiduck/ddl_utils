-- Roll back the explicit row-type ACLs to PostgreSQL's default PUBLIC USAGE.
REVOKE USAGE ON TYPE ddl_utils.database_lock_settings FROM ddl_utils_caller;
GRANT USAGE ON TYPE ddl_utils.database_lock_settings TO public;
REVOKE USAGE ON TYPE ddl_utils.schema_lock_settings FROM ddl_utils_caller;
GRANT USAGE ON TYPE ddl_utils.schema_lock_settings TO public;
REVOKE USAGE ON TYPE ddl_utils.table_lock_settings FROM ddl_utils_caller;
GRANT USAGE ON TYPE ddl_utils.table_lock_settings TO public;
REVOKE USAGE ON TYPE ddl_utils.lock_settings_orphans FROM ddl_utils_caller;
GRANT USAGE ON TYPE ddl_utils.lock_settings_orphans TO public;
