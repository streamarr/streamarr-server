-- Identifies the current password; a login that only upgrades the hash keeps it.
ALTER TABLE user_account
    ADD COLUMN password_revision UUID NOT NULL DEFAULT gen_random_uuid();

ALTER TABLE user_account
    ADD COLUMN login_proof_revision UUID,
    ADD COLUMN login_proof_digest BYTEA,
    ADD COLUMN login_proof_expires_at TIMESTAMP WITH TIME ZONE;

ALTER TYPE credential_kind ADD VALUE 'RECOVERY_CODE';
ALTER TYPE credential_attempt_result ADD VALUE 'CANCELLED';

ALTER TABLE user_account
    ADD COLUMN recovery_id UUID,
    ADD COLUMN recovery_public_id TEXT UNIQUE,
    ADD COLUMN recovery_digest BYTEA,
    ADD CONSTRAINT chk_recovery_code CHECK (
        num_nonnulls(recovery_id, recovery_public_id, recovery_digest) IN (0, 3)
    );

ALTER TABLE server_settings
    ADD COLUMN unresolved_login_key UUID NOT NULL DEFAULT gen_random_uuid();
