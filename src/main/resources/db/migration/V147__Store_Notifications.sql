-- Notifications (ADR 0063): what each recipient was told when something happened to a subject. The
-- recipient and the subject are a type and an id, not foreign keys, because the module learns of
-- deletions from events. The snapshot is the kind's own record, so a new kind needs no migration.

CREATE TYPE notification_form AS ENUM ('REQUEST', 'NEWS');

CREATE TYPE request_resolution AS ENUM ('DECIDED', 'WITHDRAWN', 'EXPIRED');

CREATE TABLE notification
(
    id               UUID                     NOT NULL DEFAULT gen_random_uuid(),
    created_on       TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    created_by       UUID,
    last_modified_on TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    last_modified_by UUID,
    recipient_type   TEXT                     NOT NULL,
    recipient_id     UUID                     NOT NULL,
    kind             TEXT                     NOT NULL,
    form             notification_form        NOT NULL,
    subject_type     TEXT                     NOT NULL,
    subject_id       UUID                     NOT NULL,
    snapshot         JSONB                    NOT NULL,
    latest_event_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    read_at          TIMESTAMP WITH TIME ZONE,
    -- A request's state: null while no event has resolved it, and its subject's expiry, from which
    -- it reads as expired before any event says so.
    resolution       request_resolution,
    resolved_at      TIMESTAMP WITH TIME ZONE,
    expires_at       TIMESTAMP WITH TIME ZONE,
    CONSTRAINT notification_pkey PRIMARY KEY (id),
    CONSTRAINT chk_notification_news_has_no_request_state
        CHECK (form = 'REQUEST'
            OR (resolution IS NULL AND resolved_at IS NULL AND expires_at IS NULL)),
    CONSTRAINT chk_notification_resolution_and_time_together
        CHECK ((resolution IS NULL) = (resolved_at IS NULL))
);

-- One unread news of a kind about a subject for each recipient: a later event of the kind updates
-- it in place, and two events at the same moment update one.
CREATE UNIQUE INDEX uq_notification_unread_news
    ON notification (recipient_type, recipient_id, kind, subject_type, subject_id)
    WHERE form = 'NEWS' AND read_at IS NULL;

-- One request of a kind about a subject for each recipient: a request never updates in place, and
-- a tell published twice makes no second request.
CREATE UNIQUE INDEX uq_notification_request
    ON notification (recipient_type, recipient_id, kind, subject_type, subject_id)
    WHERE form = 'REQUEST';

-- The recipient's list, newest latest event first.
CREATE INDEX idx_notification_recipient_latest_event
    ON notification (recipient_type, recipient_id, latest_event_at DESC, id DESC);

-- The recipient's unread count.
CREATE INDEX idx_notification_recipient_unread
    ON notification (recipient_type, recipient_id)
    WHERE read_at IS NULL AND resolution IS NULL;

-- Resolutions and dismissals by subject.
CREATE INDEX idx_notification_subject ON notification (subject_type, subject_id);

-- Retention.
CREATE INDEX idx_notification_latest_event ON notification (latest_event_at);

CREATE TRIGGER fill_audit_columns BEFORE INSERT OR UPDATE ON notification
    FOR EACH ROW EXECUTE FUNCTION fill_audit_columns();
