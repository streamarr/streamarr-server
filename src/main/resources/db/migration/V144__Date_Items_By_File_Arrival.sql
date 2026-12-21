SELECT set_config('streamarr.actor_id', 'b634c755-3c6a-4ff1-a0a7-3e812d0ed1b9', true);

ALTER TABLE library ADD COLUMN first_scan_complete BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE library ALTER COLUMN first_scan_complete SET DEFAULT FALSE;

DROP INDEX idx_base_collectable_library_created_id;

ALTER TABLE base_collectable ADD COLUMN added_at TIMESTAMPTZ, ADD COLUMN left_at TIMESTAMPTZ;

-- Unknown departures predate the grace window. Use a finite timestamp that Hibernate can bind on refresh.
UPDATE base_collectable item
SET added_at = created_on,
    left_at = CASE WHEN NOT EXISTS (SELECT FROM media_file WHERE media_id = item.id)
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

CREATE TABLE departed_title (
    library_id UUID NOT NULL REFERENCES library ON DELETE CASCADE,
    provider_id TEXT NOT NULL,
    added_at TIMESTAMPTZ NOT NULL,
    left_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (library_id, provider_id)
);

CREATE INDEX departed_title_left_at ON departed_title (left_at);

CREATE INDEX idx_library_added_page ON base_collectable (
    library_id, added_at DESC NULLS LAST, COALESCE(LOWER(title_sort COLLATE "C"), ''), id
);
