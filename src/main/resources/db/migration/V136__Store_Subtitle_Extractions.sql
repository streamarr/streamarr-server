-- A media file's subtitle extraction (ADR 0112, ADR 0113). It references the media file, never the
-- stored probe outcome, whose row every new probe replaces; the server uses it only while the stored
-- probe outcome holds its source snapshot. attempt_id names the accepted attempt, whose folder under
-- subtitle.storage-path holds the subtitle documents and fonts. inputs_digest identifies the
-- requested inputs. A FAILED extraction holds one failure for the whole extraction and no track or
-- font.
CREATE TABLE subtitle_extraction
(
    media_file_id                UUID PRIMARY KEY REFERENCES media_file (id) ON DELETE CASCADE,
    attempt_id                   UUID    NOT NULL,
    source_size                  BIGINT  NOT NULL CHECK (source_size >= 0),
    source_modified_epoch_second BIGINT  NOT NULL,
    source_modified_nanos        INTEGER NOT NULL CHECK (source_modified_nanos BETWEEN 0 AND 999999999),
    extraction_version           INTEGER NOT NULL CHECK (extraction_version > 0),
    inputs_digest                TEXT    NOT NULL CHECK (inputs_digest ~ '^[0-9a-f]{64}$'),
    status                       TEXT    NOT NULL CHECK (status IN ('EXTRACTED', 'FAILED')),
    failure_reason               TEXT CHECK (failure_reason IN (
        'UNSUPPORTED_VERSION', 'INVALID_REQUEST', 'EXECUTION_FAILED', 'ENDED_WITHOUT_REPORT')),
    CONSTRAINT failed_extraction_names_its_reason
        CHECK ((status = 'FAILED') = (failure_reason IS NOT NULL)),
    CONSTRAINT subtitle_extraction_status_key UNIQUE (media_file_id, status)
);

-- A track inside the media file names its stream_index; a subtitle file beside the media file names
-- its subtitle_file_uri. An EXTRACTED track counts its WebVTT document's cues, possibly none, and a
-- SubRip, ASS or SSA track names its original document's format.
CREATE TABLE subtitle_extraction_track
(
    media_file_id            UUID    NOT NULL,
    extraction_status        TEXT    GENERATED ALWAYS AS ('EXTRACTED') STORED,
    track_number             INTEGER NOT NULL CHECK (track_number >= 0),
    stream_index             INTEGER CHECK (stream_index >= 0),
    subtitle_file_uri        TEXT,
    language_tag             TEXT,
    right_to_left            BOOLEAN NOT NULL,
    status                   TEXT    NOT NULL CHECK (status IN ('EXTRACTED', 'FAILED')),
    cue_count                BIGINT CHECK (cue_count >= 0),
    original_document_format TEXT CHECK (original_document_format IN ('SUBRIP', 'ASS')),
    failure_reason           TEXT CHECK (failure_reason IN (
        'SOURCE_UNAVAILABLE', 'NOT_A_SUBTITLE_STREAM', 'IMAGE_SUBTITLE_CODEC', 'UNSUPPORTED_CODEC',
        'EXTRACTION_FAILED', 'DOCUMENT_TOO_LARGE')),
    PRIMARY KEY (media_file_id, track_number),
    CONSTRAINT track_names_one_source
        CHECK ((stream_index IS NULL) <> (subtitle_file_uri IS NULL)),
    CONSTRAINT extracted_track_counts_its_cues
        CHECK ((status = 'EXTRACTED') = (cue_count IS NOT NULL)),
    CONSTRAINT failed_track_names_its_reason
        CHECK ((status = 'FAILED') = (failure_reason IS NOT NULL)),
    CONSTRAINT failed_track_has_no_original_document
        CHECK (status = 'EXTRACTED' OR original_document_format IS NULL),
    CONSTRAINT subtitle_extraction_track_stream_key UNIQUE (media_file_id, stream_index),
    CONSTRAINT subtitle_extraction_track_file_key UNIQUE (media_file_id, subtitle_file_uri),
    CONSTRAINT subtitle_extraction_track_status_key UNIQUE (media_file_id, track_number, status),
    CONSTRAINT tracks_require_extracted_extraction
        FOREIGN KEY (media_file_id, extraction_status)
            REFERENCES subtitle_extraction (media_file_id, status)
            ON DELETE CASCADE
);

-- One row for each reason for which an extracted track lost lines. reason holds the name of a
-- LostLineReason without a list of values, so a new reason needs no migration.
CREATE TABLE subtitle_extraction_lost_lines
(
    media_file_id UUID    NOT NULL,
    track_number  INTEGER NOT NULL,
    track_status  TEXT    GENERATED ALWAYS AS ('EXTRACTED') STORED,
    reason        TEXT    NOT NULL CHECK (reason ~ '^[A-Z][A-Z0-9_]*$'),
    line_count    BIGINT  NOT NULL CHECK (line_count > 0),
    PRIMARY KEY (media_file_id, track_number, reason),
    CONSTRAINT lost_lines_require_extracted_track
        FOREIGN KEY (media_file_id, track_number, track_status)
            REFERENCES subtitle_extraction_track (media_file_id, track_number, status)
            ON DELETE CASCADE
);

-- A font of the media file, named by its attachment stream's index. file_name and media_type are
-- what the worker reported, and the server never reads either as a path.
CREATE TABLE subtitle_extraction_font
(
    media_file_id     UUID    NOT NULL,
    extraction_status TEXT    GENERATED ALWAYS AS ('EXTRACTED') STORED,
    stream_index      INTEGER NOT NULL CHECK (stream_index >= 0),
    file_name         TEXT,
    media_type        TEXT,
    length_bytes      BIGINT CHECK (length_bytes > 0),
    failure_reason    TEXT CHECK (failure_reason IN ('TOO_LARGE', 'UNREADABLE')),
    PRIMARY KEY (media_file_id, stream_index),
    CONSTRAINT font_is_delivered_or_failed
        CHECK ((length_bytes IS NULL) <> (failure_reason IS NULL)),
    CONSTRAINT fonts_require_extracted_extraction
        FOREIGN KEY (media_file_id, extraction_status)
            REFERENCES subtitle_extraction (media_file_id, status)
            ON DELETE CASCADE
);
