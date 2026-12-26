-- The glossary calls a request to share a Profile with a Household a share request, and a
-- Household declines it. The names and the stored text below still said "offer" and "reject".
SELECT set_config('streamarr.actor_id', 'b634c755-3c6a-4ff1-a0a7-3e812d0ed1b9', true);

ALTER TYPE profile_share_status RENAME VALUE 'REJECTED' TO 'DECLINED';

ALTER TABLE profile_household_share
    RENAME COLUMN offered_by_account_id TO requested_by_account_id;
ALTER TABLE profile_household_share
    RENAME CONSTRAINT fk_profile_household_share_offered_by
        TO fk_profile_household_share_requested_by;

ALTER TABLE account_invitation_reoffer
    RENAME TO account_invitation_share_household;
ALTER TABLE account_invitation_share_household
    RENAME CONSTRAINT account_invitation_reoffer_pkey
        TO account_invitation_share_household_pkey;
ALTER TABLE account_invitation_share_household
    RENAME CONSTRAINT uq_account_invitation_reoffer_household
        TO uq_account_invitation_share_household_household;
ALTER TABLE account_invitation_share_household
    RENAME CONSTRAINT fk_account_invitation_reoffer_invitation
        TO fk_account_invitation_share_household_invitation;
ALTER TABLE account_invitation_share_household
    RENAME CONSTRAINT fk_account_invitation_reoffer_household
        TO fk_account_invitation_share_household_household;

-- A function's body names its tables as text, which renaming a table leaves as it was. Without a
-- new function, no active share could end anymore.
DROP TRIGGER invalidate_account_invitation_reoffers_when_share_ends ON profile_household_share;
DROP FUNCTION invalidate_account_invitation_reoffers_when_share_ends();

-- An Account invitation keeps the Households that get a new share request when it is accepted.
-- Once such a Household no longer has the Profile, the invitation must not ask it again, not even
-- after the Profile is shared there once more.
CREATE FUNCTION delete_account_invitation_share_households_when_share_ends()
RETURNS TRIGGER
LANGUAGE plpgsql
AS
$$
BEGIN
    IF OLD.status <> 'ACTIVE' THEN
        RETURN COALESCE(NEW, OLD);
    END IF;

    IF TG_OP = 'UPDATE' AND NEW.status = 'ACTIVE' THEN
        RETURN NEW;
    END IF;

    DELETE FROM account_invitation_share_household recorded
    USING account_invitation invitation
    WHERE recorded.invitation_id = invitation.id
      AND invitation.profile_id = OLD.profile_id
      AND recorded.household_id = OLD.household_id;

    RETURN COALESCE(NEW, OLD);
END;
$$;

CREATE TRIGGER delete_account_invitation_share_households_when_share_ends
    AFTER UPDATE OF status OR DELETE
    ON profile_household_share
    FOR EACH ROW
EXECUTE FUNCTION delete_account_invitation_share_households_when_share_ends();

-- An old kind would hide its Notification from the recipient. The server reads a page of
-- Notifications in one step, so one old answer or side would fail the recipient's whole list.
UPDATE notification
SET kind = 'PROFILE_SHARE_REQUESTED'
WHERE kind = 'PROFILE_SHARE_OFFERED';

UPDATE notification
SET snapshot = jsonb_set(snapshot, '{answer}', '"DECLINED"')
WHERE kind IN ('PROFILE_SHARE_REQUESTED', 'PROFILE_SHARE_ANSWERED')
  AND snapshot ->> 'answer' = 'REJECTED';

UPDATE notification
SET snapshot = jsonb_set(snapshot, '{endedBy}', '"PROFILE_SIDE"')
WHERE kind = 'PROFILE_SHARE_ENDED'
  AND snapshot ->> 'endedBy' = 'OFFERING_SIDE';

-- A ProfileManager reads why the server withdrew a share request.
UPDATE profile_household_share
SET invalidation_reason = CASE invalidation_reason
        WHEN 'offerer no longer authorized' THEN 'requester can no longer share this Profile'
        WHEN 'offering manager lost management' THEN 'requester no longer manages this Profile'
        ELSE 'requester''s Account was deleted'
    END
WHERE invalidation_reason IN (
    'offerer no longer authorized',
    'offering manager lost management',
    'offering manager deleted');
