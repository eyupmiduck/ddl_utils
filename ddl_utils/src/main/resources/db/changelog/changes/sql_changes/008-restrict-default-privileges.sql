-- Revoke PUBLIC's default EXECUTE/USAGE for future routines and types. The
-- frozen 999-grant-privileges changeset repeats the revokes, but this changeset
-- is the reversible counterpart: its rollback runs after 999's rollback in
-- reverse order and restores the database-wide defaults.
ALTER DEFAULT PRIVILEGES REVOKE EXECUTE ON ROUTINES FROM public;
ALTER DEFAULT PRIVILEGES REVOKE USAGE ON TYPES FROM public;
