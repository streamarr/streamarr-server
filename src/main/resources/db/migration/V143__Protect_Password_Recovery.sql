-- Identifies the current password; a login that only upgrades the hash keeps it.
ALTER TABLE user_account
    ADD COLUMN password_revision UUID NOT NULL DEFAULT gen_random_uuid();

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

-- A password write that locks household_guard deadlocks with Profile selection, which locks the
-- guard before the session. No invariant reads the columns that such a write changes.
CREATE OR REPLACE FUNCTION enforce_user_account_invariants()
    RETURNS TRIGGER
    LANGUAGE plpgsql
AS
$$
DECLARE
    households UUID[] := ARRAY []::UUID[];
    accounts   UUID[] := ARRAY []::UUID[];
    profiles   UUID[] := ARRAY []::UUID[];
    hid        UUID;
    aid        UUID;
    pid        UUID;
BEGIN
    IF TG_OP = 'UPDATE'
        AND (NEW.id, NEW.household_id, NEW.household_role,
             NEW.personal_profile_id, NEW.server_admin, NEW.enabled)
            IS NOT DISTINCT FROM
            (OLD.id, OLD.household_id, OLD.household_role,
             OLD.personal_profile_id, OLD.server_admin, OLD.enabled) THEN
        RETURN NULL;
    END IF;
    IF TG_OP IN ('UPDATE', 'DELETE') THEN
        households := array_append(households, OLD.household_id);
        accounts := array_append(accounts, OLD.id);
        profiles := array_append(profiles, OLD.personal_profile_id);
        SELECT array_agg(profile_id) INTO profiles FROM (SELECT unnest(profiles) AS profile_id UNION SELECT profile_id FROM profile_manager WHERE account_id = OLD.id) managed;
    END IF;
    IF TG_OP IN ('INSERT', 'UPDATE') THEN
        households := array_append(households, NEW.household_id);
        accounts := array_append(accounts, NEW.id);
        profiles := array_append(profiles, NEW.personal_profile_id);
        SELECT array_agg(profile_id) INTO profiles FROM (SELECT unnest(profiles) AS profile_id UNION SELECT profile_id FROM profile_manager WHERE account_id = NEW.id) managed;
    END IF;
    PERFORM bump_household_guards(households);
    FOREACH hid IN ARRAY households LOOP
        PERFORM assert_household_retains_admin(hid, TG_OP IN ('UPDATE', 'DELETE'));
        PERFORM assert_restricted_shares_supervised(hid);
    END LOOP;
    FOREACH aid IN ARRAY accounts LOOP
        PERFORM assert_personal_profile_structurally_shared(aid);
        PERFORM assert_restricted_account_holds_no_authority(aid);
        PERFORM assert_device_registrations_supported(aid);
    END LOOP;
    FOREACH pid IN ARRAY profiles LOOP
        PERFORM assert_profile_home_anchor(pid);
    END LOOP;
    PERFORM assert_enabled_server_admin_remains();
    RETURN NULL;
END;
$$;
