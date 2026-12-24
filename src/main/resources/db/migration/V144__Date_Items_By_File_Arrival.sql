SELECT set_config('streamarr.actor_id', 'b634c755-3c6a-4ff1-a0a7-3e812d0ed1b9', true);

CREATE TYPE first_scan_period AS ENUM ('OPEN', 'CLOSED');

ALTER TABLE library ADD COLUMN first_scan_period first_scan_period NOT NULL DEFAULT 'CLOSED';
ALTER TABLE library ALTER COLUMN first_scan_period SET DEFAULT 'OPEN';

DROP INDEX idx_base_collectable_library_created_id;

ALTER TABLE base_collectable
    ADD COLUMN added_at TIMESTAMPTZ,
    ADD COLUMN lost_files_at TIMESTAMPTZ,
    ADD COLUMN returned BOOLEAN NOT NULL DEFAULT FALSE;

-- Items that already lack files lost them at an unknown time, so date the loss before the grace window.
-- Use a finite timestamp that Hibernate can bind on refresh.
UPDATE base_collectable item
SET added_at = created_on,
    lost_files_at = CASE WHEN NOT EXISTS (SELECT FROM media_file WHERE media_id = item.id)
                         THEN TIMESTAMPTZ '0001-01-01 00:00:00+00' END
WHERE id IN (SELECT id FROM movie UNION ALL SELECT id FROM episode);

WITH arrivals AS (
    SELECT season.id AS season_id, season.series_id, MAX(item.added_at) AS newest
    FROM season
    JOIN episode ON episode.season_id = season.id
    JOIN base_collectable item ON item.id = episode.id
    WHERE EXISTS (SELECT FROM media_file WHERE media_id = episode.id)
    GROUP BY season.id, season.series_id
), parents AS (
    SELECT season_id AS id, newest FROM arrivals
    UNION ALL
    SELECT series_id, MAX(newest) FROM arrivals GROUP BY series_id
)
UPDATE base_collectable item SET added_at = parents.newest
FROM parents WHERE item.id = parents.id;

CREATE TABLE deleted_item (
    library_id UUID NOT NULL REFERENCES library ON DELETE CASCADE,
    provider_id TEXT NOT NULL,
    added_at TIMESTAMPTZ NOT NULL,
    lost_files_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (library_id, provider_id)
);

CREATE INDEX idx_deleted_item_lost_files_at ON deleted_item (lost_files_at);

-- Both directions seek on an ascending tuple. Negate only the exact epoch seconds for newest first.
-- Infinity sorts missing dates after every finite date while leaving the title and ID comparable.
CREATE FUNCTION library_added_order(arrival TIMESTAMPTZ, newest_first BOOLEAN)
RETURNS NUMERIC LANGUAGE SQL IMMUTABLE PARALLEL SAFE
RETURN COALESCE(
    EXTRACT(EPOCH FROM arrival AT TIME ZONE 'UTC') * CASE WHEN newest_first THEN -1 ELSE 1 END,
    'Infinity'::NUMERIC
);

CREATE INDEX idx_library_added_newest ON base_collectable (
    library_id, library_added_order(added_at, TRUE), COALESCE(LOWER(title_sort COLLATE "C"), ''), id
);

CREATE INDEX idx_library_added_oldest ON base_collectable (
    library_id, library_added_order(added_at, FALSE), COALESCE(LOWER(title_sort COLLATE "C"), ''), id
);
