-- A caption track reads the captions that a video stream carries (streamarr/streamarr-server#505).
-- Every track still names exactly one source: a subtitle stream, a subtitle file or those captions.
ALTER TABLE subtitle_extraction_track
    ADD COLUMN caption_video_stream_index INTEGER CHECK (caption_video_stream_index >= 0),
    DROP CONSTRAINT track_names_one_source,
    ADD CONSTRAINT track_names_one_source
        CHECK (num_nonnulls(stream_index, subtitle_file_uri, caption_video_stream_index) = 1),
    ADD CONSTRAINT subtitle_extraction_track_captions_key
        UNIQUE (media_file_id, caption_video_stream_index);
