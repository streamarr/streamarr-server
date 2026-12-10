-- A PGS track reads a PGS stream of the media file (streamarr/streamarr-server#506). Its only
-- document is its original SUP document, and no other track keeps one.
ALTER TABLE subtitle_extraction_track
    ADD COLUMN pgs_stream_index INTEGER CHECK (pgs_stream_index >= 0),
    DROP CONSTRAINT track_names_one_source,
    ADD CONSTRAINT track_names_one_source
        CHECK (num_nonnulls(stream_index, subtitle_file_uri, caption_video_stream_index,
                            pgs_stream_index) = 1),
    ADD CONSTRAINT subtitle_extraction_track_pgs_stream_key UNIQUE (media_file_id, pgs_stream_index),
    DROP CONSTRAINT subtitle_extraction_track_original_document_format_check,
    ADD CONSTRAINT subtitle_extraction_track_original_document_format_check
        CHECK (original_document_format IN ('SUBRIP', 'ASS', 'PGS')),
    ADD CONSTRAINT original_document_matches_the_source
        CHECK (original_document_format IS NULL
            OR (original_document_format = 'PGS') = (pgs_stream_index IS NOT NULL));
