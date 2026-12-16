-- Caller access for the bounded advisory-lock helper. This is a separate
-- changeset because 999-grant-privileges is frozen.
REVOKE EXECUTE ON FUNCTION ddl_utils_lib.acquire_operation_lock_with_settings(
    ddl_utils.non_null_text,
    ddl_utils.non_empty_non_null_text_array,
    ddl_utils.non_negative_integer
    ) FROM public;
GRANT EXECUTE ON FUNCTION ddl_utils_lib.acquire_operation_lock_with_settings(
    ddl_utils.non_null_text,
    ddl_utils.non_empty_non_null_text_array,
    ddl_utils.non_negative_integer
    ) TO ddl_utils_caller;
