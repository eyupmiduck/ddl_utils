-- Rollback of the advisory-lock helper caller grants.
REVOKE EXECUTE ON FUNCTION ddl_utils_lib.acquire_operation_lock_with_settings(
    ddl_utils.non_null_text,
    ddl_utils.non_empty_non_null_text_array,
    ddl_utils.non_negative_integer
    ) FROM ddl_utils_caller;
GRANT EXECUTE ON FUNCTION ddl_utils_lib.acquire_operation_lock_with_settings(
    ddl_utils.non_null_text,
    ddl_utils.non_empty_non_null_text_array,
    ddl_utils.non_negative_integer
    ) TO public;
