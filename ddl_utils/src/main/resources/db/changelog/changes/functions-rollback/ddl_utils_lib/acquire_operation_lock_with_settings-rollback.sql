DROP FUNCTION IF EXISTS ddl_utils_lib.acquire_operation_lock_with_settings(
    ddl_utils.non_null_text,
    ddl_utils.non_empty_non_null_text_array,
    ddl_utils.non_negative_integer
);
