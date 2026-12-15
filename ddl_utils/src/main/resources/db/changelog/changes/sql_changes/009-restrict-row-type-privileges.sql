-- PostgreSQL does not apply database-wide default ACLs to table and view row
-- types, so revoke their implicit PUBLIC USAGE explicitly and grant the caller
-- explicit USAGE like the other managed types.
REVOKE USAGE ON TYPE ddl_utils.database_lock_settings FROM public;
GRANT USAGE ON TYPE ddl_utils.database_lock_settings TO ddl_utils_caller;
REVOKE USAGE ON TYPE ddl_utils.schema_lock_settings FROM public;
GRANT USAGE ON TYPE ddl_utils.schema_lock_settings TO ddl_utils_caller;
REVOKE USAGE ON TYPE ddl_utils.table_lock_settings FROM public;
GRANT USAGE ON TYPE ddl_utils.table_lock_settings TO ddl_utils_caller;
REVOKE USAGE ON TYPE ddl_utils.lock_settings_orphans FROM public;
GRANT USAGE ON TYPE ddl_utils.lock_settings_orphans TO ddl_utils_caller;
