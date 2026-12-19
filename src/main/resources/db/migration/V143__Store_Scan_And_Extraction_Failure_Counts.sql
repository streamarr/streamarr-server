-- Each row stands for a media file's scheduled keyframe packet scan, bitrate scan or subtitle
-- extraction until its execution ends. It counts the failed attempts at the inputs that the
-- execution's task data names, which the task data held before.
CREATE TABLE media_file_keyframe_packet_scan_task_request
(
    media_file_id UUID PRIMARY KEY REFERENCES media_file (id) ON DELETE CASCADE,
    failed_scans  INTEGER NOT NULL DEFAULT 0 CHECK (failed_scans >= 0)
);

-- failed_attempts counts the failed attempts of the chunk that starts at failed_keyframe_interval.
CREATE TABLE media_file_bitrate_scan_task_request
(
    media_file_id            UUID PRIMARY KEY REFERENCES media_file (id) ON DELETE CASCADE,
    failed_attempts          INTEGER NOT NULL DEFAULT 0 CHECK (failed_attempts >= 0),
    failed_keyframe_interval INTEGER NOT NULL DEFAULT 0 CHECK (failed_keyframe_interval >= 0),
    failed_assemblies        INTEGER NOT NULL DEFAULT 0 CHECK (failed_assemblies >= 0)
);

-- failed_attempts counts the failed attempts that read the inputs of failed_inputs_digest.
CREATE TABLE subtitle_extraction_task_request
(
    media_file_id        UUID PRIMARY KEY REFERENCES media_file (id) ON DELETE CASCADE,
    failed_attempts      INTEGER NOT NULL DEFAULT 0 CHECK (failed_attempts >= 0),
    failed_inputs_digest TEXT CHECK (failed_inputs_digest ~ '^[0-9a-f]{64}$')
);

INSERT INTO media_file_keyframe_packet_scan_task_request (media_file_id, failed_scans)
SELECT media_file.id, coalesce((task.data ->> 'failedScans')::integer, 0)
FROM (SELECT task_instance, convert_from(task_data, 'UTF8')::jsonb AS data
      FROM keyframe_scan_scheduled_tasks
      WHERE task_name = 'media-file-keyframe-scan') task
         JOIN media_file ON media_file.id = task.task_instance::uuid;

INSERT INTO media_file_bitrate_scan_task_request (media_file_id,
                                                  failed_attempts,
                                                  failed_keyframe_interval,
                                                  failed_assemblies)
SELECT media_file.id,
       coalesce((task.data ->> 'failedAttempts')::integer, 0),
       coalesce((task.data ->> 'failedKeyframeInterval')::integer, 0),
       coalesce((task.data ->> 'failedAssemblies')::integer, 0)
FROM (SELECT task_instance, convert_from(task_data, 'UTF8')::jsonb AS data
      FROM keyframe_scan_scheduled_tasks
      WHERE task_name = 'media-file-bitrate-scan') task
         JOIN media_file ON media_file.id = task.task_instance::uuid;

INSERT INTO subtitle_extraction_task_request (media_file_id, failed_attempts, failed_inputs_digest)
SELECT media_file.id,
       coalesce((task.data ->> 'failedAttempts')::integer, 0),
       nullif(task.data ->> 'failedInputsDigest', '')
FROM (SELECT task_instance, convert_from(task_data, 'UTF8')::jsonb AS data
      FROM subtitle_extraction_scheduled_tasks
      WHERE task_name = 'media-file-subtitle-extraction') task
         JOIN media_file ON media_file.id = task.task_instance::uuid;
