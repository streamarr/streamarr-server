-- Probe version 10 states whether the chosen video stream carries CEA-608 or CEA-708 caption data.
-- Every earlier result, and every stream that is not video, holds UNSPECIFIED.
ALTER TABLE media_file_stream_info
    ADD COLUMN caption_data TEXT NOT NULL DEFAULT 'UNSPECIFIED';
