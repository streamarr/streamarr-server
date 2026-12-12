-- A FLAC encode and a packet copy have independent outcomes for the same file (ADR 0054).
CREATE TABLE media_file_flac_measurement
(
    media_file_id                UUID PRIMARY KEY REFERENCES media_file (id) ON DELETE CASCADE,
    source_size                  BIGINT  NOT NULL,
    source_modified_epoch_second BIGINT  NOT NULL,
    source_modified_nanos        INTEGER NOT NULL,
    measurement_version          INTEGER NOT NULL,
    keyframe_positions_digest    BYTEA   NOT NULL,
    status                       TEXT    NOT NULL CHECK (status IN ('MEASURED', 'UNAVAILABLE')),
    unavailable_reason           TEXT CHECK (unavailable_reason IN ('FAILED_ATTEMPTS', 'INVALID_SAMPLE_RATE')),
    CONSTRAINT flac_unavailable_names_reason
        CHECK ((status = 'UNAVAILABLE') = (unavailable_reason IS NOT NULL)),
    UNIQUE (media_file_id, status)
);

-- Each FLAC frame is one packet. Duration counts samples at sample_rate_hz and interval counts
-- follow KeyframeIntervalCountsCodec, version 1.
CREATE TABLE media_file_measured_flac_stream
(
    media_file_id                  UUID     NOT NULL,
    status                         TEXT     GENERATED ALWAYS AS ('MEASURED') STORED,
    stream_index                   INTEGER  NOT NULL CHECK (stream_index >= 0),
    channel_layout                 TEXT     NOT NULL CHECK (channel_layout IN
        ('MONO', 'STEREO', 'THREE_POINT_ZERO', 'QUAD', 'FIVE_POINT_ZERO_SIDE',
         'FIVE_POINT_ONE_SIDE', 'SIX_POINT_ONE', 'SEVEN_POINT_ONE')),
    bit_depth                      INTEGER  NOT NULL CHECK (bit_depth IN (16, 24)),
    sample_rate_hz                 INTEGER  NOT NULL CHECK (sample_rate_hz >= 20),
    measured_bytes                 BIGINT   NOT NULL CHECK (measured_bytes > 0),
    frame_count                    BIGINT   NOT NULL CHECK (frame_count > 0),
    measured_samples               BIGINT   NOT NULL CHECK (measured_samples > 0),
    keyframe_interval_count        INTEGER  NOT NULL CHECK (keyframe_interval_count > 0),
    encoded_interval_bytes         BYTEA    NOT NULL,
    encoded_interval_frame_counts  BYTEA    NOT NULL,
    PRIMARY KEY (media_file_id, stream_index),
    CONSTRAINT flac_stream_covers_each_interval
        CHECK (octet_length(encoded_interval_bytes) = 1 + 4 * keyframe_interval_count
            AND octet_length(encoded_interval_frame_counts) = octet_length(encoded_interval_bytes)),
    FOREIGN KEY (media_file_id, status)
        REFERENCES media_file_flac_measurement (media_file_id, status) ON DELETE CASCADE
);

-- A packet chunk has no FLAC output. The parent chunk carries the measurement version.
ALTER TABLE media_file_bitrate_scan_chunk_stream
    ADD COLUMN flac_channel_layout TEXT,
    ADD COLUMN flac_bit_depth INTEGER,
    ADD COLUMN flac_sample_rate_hz INTEGER,
    ADD CONSTRAINT complete_flac_chunk_output
        CHECK (num_nonnulls(flac_channel_layout, flac_bit_depth, flac_sample_rate_hz) IN (0, 3)
            AND flac_bit_depth IN (16, 24)
            AND flac_sample_rate_hz >= 20
            AND (flac_sample_rate_hz IS NULL OR
                (time_base_numerator = 1 AND time_base_denominator = flac_sample_rate_hz))) NOT VALID;
