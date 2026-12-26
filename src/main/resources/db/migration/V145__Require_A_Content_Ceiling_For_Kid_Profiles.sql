SELECT set_config('streamarr.actor_id', 'b634c755-3c6a-4ff1-a0a7-3e812d0ed1b9', true);

UPDATE profile
SET maximum_allowed_rating_age = 10
WHERE kind = 'KID'
  AND maximum_allowed_rating_age IS NULL;

-- PostgreSQL refuses to alter a table while its deferred triggers wait.
SET CONSTRAINTS ALL IMMEDIATE;

ALTER TABLE profile
    ADD CONSTRAINT chk_profile_kid_has_content_ceiling
        CHECK (kind <> 'KID' OR maximum_allowed_rating_age IS NOT NULL);

UPDATE account_invitation
SET maximum_allowed_rating_age = 10
WHERE status = 'PENDING'
  AND profile_kind = 'KID'
  AND maximum_allowed_rating_age IS NULL;

-- Decided invitations keep what they offered.
ALTER TABLE account_invitation
    ADD CONSTRAINT chk_account_invitation_kid_has_content_ceiling
        CHECK (status <> 'PENDING' OR profile_kind <> 'KID' OR maximum_allowed_rating_age IS NOT NULL);
