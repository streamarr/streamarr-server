-- A playback report that a viewer shares with the ServerAdmins from the playback-data panel
-- (ADR 0088). A figure is NULL when the player did not know it. The server deletes a report
-- 30 days after it was shared, and together with the Profile that shared it.
CREATE TABLE playback_report
(
    id                                  UUID                     NOT NULL DEFAULT gen_random_uuid(),
    created_on                          TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    created_by                          UUID,
    last_modified_on                    TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    last_modified_by                    UUID,
    shared_at                           TIMESTAMP WITH TIME ZONE NOT NULL,
    read_at                             TIMESTAMP WITH TIME ZONE,
    profile_id                          UUID                     NOT NULL,
    playback_session_id                 UUID                     NOT NULL,
    stream_session_id                   UUID                     NOT NULL,
    -- The client makes one for each press of Share and sends it again after a lost answer.
    submission_id                       UUID                     NOT NULL,
    -- No foreign key: a removed file would lock its reports, and could deadlock with the retention
    -- sweep. A report whose file is gone reads as one without a file.
    media_file_id                       UUID                     NOT NULL,
    note                                TEXT,
    -- What the server decided, as the protobuf message streamarr.playback.v1.DecidedPlayback.
    decided_playback                    BYTEA                    NOT NULL,
    -- The client capability declaration as the server validated it (ADR 0049). NULL when the
    -- playback session had started again without one (ADR 0119).
    capability_declaration              JSONB,
    quality_step_number                 INTEGER,
    quality_step_count                  INTEGER,
    quality_step_height                 INTEGER,
    quality_step_bitrate                INTEGER,
    observed_bitrate                    DOUBLE PRECISION,
    buffer_seconds                      DOUBLE PRECISION,
    dropped_frames                      INTEGER,
    stalls                              INTEGER,
    resolution_width                    INTEGER,
    resolution_height                   INTEGER,
    video_codec                         TEXT,
    hdr_mode                            TEXT,
    audio_codec                         TEXT,
    audio_channels                      INTEGER,
    audio_floor_channels                INTEGER,
    audio_low_frequency_channels        INTEGER,
    audio_height_channels               INTEGER,
    audio_dolby_atmos                   BOOLEAN,
    display_width                       INTEGER,
    display_height                      INTEGER,
    display_hdr_mode                    TEXT,
    display_refresh_rate                DOUBLE PRECISION,
    display_dynamic_range_matched       BOOLEAN,
    display_frame_rate_matched          BOOLEAN,
    display_match_content_enabled       BOOLEAN,
    audio_output_route                  TEXT,
    audio_output_channels               INTEGER,
    screen_width                        INTEGER,
    screen_height                       INTEGER,
    screen_pixel_ratio                  DOUBLE PRECISION,
    screen_hdr                          BOOLEAN,
    browser_name                        TEXT,
    browser_version                     TEXT,
    CONSTRAINT playback_report_pkey PRIMARY KEY (id),
    CONSTRAINT uq_playback_report_submission UNIQUE (profile_id, playback_session_id, submission_id),
    CONSTRAINT fk_playback_report_profile FOREIGN KEY (profile_id)
        REFERENCES profile (id) ON DELETE CASCADE,
    CONSTRAINT chk_playback_report_note_length CHECK (char_length(note) BETWEEN 1 AND 280),
    CONSTRAINT chk_playback_report_quality_step CHECK (
        num_nulls(quality_step_number, quality_step_count, quality_step_bitrate) IN (0, 3)
        AND quality_step_number BETWEEN 1 AND quality_step_count
        AND (quality_step_number IS NOT NULL OR quality_step_height IS NULL)),
    CONSTRAINT chk_playback_report_resolution CHECK (
        num_nulls(resolution_width, resolution_height) IN (0, 2)),
    CONSTRAINT chk_playback_report_audio CHECK (
        audio_codec IS NOT NULL
        OR num_nonnulls(audio_channels, audio_floor_channels, audio_dolby_atmos) = 0),
    CONSTRAINT chk_playback_report_audio_channel_layout CHECK (
        num_nulls(audio_floor_channels, audio_low_frequency_channels,
                  audio_height_channels) IN (0, 3)
        AND audio_floor_channels::BIGINT + audio_low_frequency_channels + audio_height_channels
            = audio_channels),
    CONSTRAINT chk_playback_report_display_size CHECK (
        num_nulls(display_width, display_height) IN (0, 2)),
    CONSTRAINT chk_playback_report_audio_output CHECK (
        audio_output_route IS NOT NULL OR audio_output_channels IS NULL),
    CONSTRAINT chk_playback_report_screen CHECK (
        num_nulls(screen_width, screen_height, screen_pixel_ratio, screen_hdr) IN (0, 4)),
    CONSTRAINT chk_playback_report_browser CHECK (
        num_nulls(browser_name, browser_version) IN (0, 2))
);

-- The list's order, and what the retention sweep deletes.
CREATE INDEX idx_playback_report_shared_at ON playback_report (shared_at, id);

-- What the limit of a Profile counts, and what a deleted Profile looks up.
CREATE INDEX idx_playback_report_profile ON playback_report (profile_id, shared_at);

CREATE TRIGGER fill_audit_columns BEFORE INSERT OR UPDATE ON playback_report
    FOR EACH ROW EXECUTE FUNCTION fill_audit_columns();
