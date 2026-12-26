-- A ServerAdmin sets how long a share code stays live (ADR 0024 §Share codes); a change applies to
-- codes issued after it. share_code.code_digest now holds the plain SHA-256 digest of the
-- normalised code, not the keyed digest that the header of V146 names.
ALTER TABLE server_settings
    ADD COLUMN share_code_lifetime_hours INTEGER NOT NULL DEFAULT 168,
    ADD CONSTRAINT chk_server_settings_share_code_lifetime_hours
        CHECK (share_code_lifetime_hours BETWEEN 1 AND 720);
