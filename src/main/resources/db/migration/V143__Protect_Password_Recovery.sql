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

-- A known client has its own login limit, so its ID is part of an attempt's target.
ALTER TABLE credential_attempt
    ADD COLUMN known_client_id UUID,
    ADD CONSTRAINT chk_credential_attempt_known_client CHECK (
        known_client_id IS NULL
            OR (credential_kind = 'ACCOUNT_LOGIN' AND num_nulls(account_id, credential_id) = 0)
    );

DROP INDEX idx_credential_attempt_target_completed;
DROP INDEX idx_credential_attempt_target_pending;
CREATE INDEX idx_credential_attempt_target_completed
    ON credential_attempt
        (credential_kind, account_id, profile_id, credential_id, known_client_id, completed_at DESC)
    WHERE completed_at IS NOT NULL;
CREATE INDEX idx_credential_attempt_target_pending
    ON credential_attempt
        (credential_kind, account_id, profile_id, credential_id, known_client_id, attempted_at DESC)
    WHERE completed_at IS NULL;
