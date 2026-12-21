ALTER TYPE media_file_status ADD VALUE 'EPISODE_NOT_LISTED';

ALTER TABLE episode ADD COLUMN listed_by_provider boolean;
