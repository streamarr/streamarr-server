-- Each provider id row carries its item's library, so that a unique index keeps one movie or series
-- per TMDB id in each library across server instances.
SELECT set_config('streamarr.actor_id', 'b634c755-3c6a-4ff1-a0a7-3e812d0ed1b9', true);

ALTER TABLE external_identifier ADD COLUMN library_id UUID;

UPDATE external_identifier
SET library_id = base_collectable.library_id
FROM base_collectable
WHERE base_collectable.id = external_identifier.entity_id;

-- When several items in a library link to one TMDB id, only the oldest link row stays, or on a tie
-- the row with the lowest id. Each other item loses only that link. It keeps its files and other
-- provider ids, and becomes unmatched when it has no other provider id.
DELETE FROM external_identifier duplicate
USING external_identifier kept
WHERE duplicate.external_source_type = 'TMDB'
  AND kept.external_source_type = 'TMDB'
  AND kept.library_id = duplicate.library_id
  AND kept.external_id = duplicate.external_id
  AND (kept.created_on, kept.id) < (duplicate.created_on, duplicate.id);

-- Every write that attaches a provider id to an item records the item's library. A provider id that
-- no item holds has no library, so it keeps no item from taking its TMDB id.
CREATE FUNCTION record_item_library_on_provider_id() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    NEW.library_id := (SELECT library_id FROM base_collectable WHERE id = NEW.entity_id);
    RETURN NEW;
END $$;

CREATE TRIGGER record_item_library_on_provider_id
    BEFORE INSERT OR UPDATE OF entity_id ON external_identifier
    FOR EACH ROW EXECUTE FUNCTION record_item_library_on_provider_id();

CREATE UNIQUE INDEX external_identifier_library_tmdb_id_key
    ON external_identifier (library_id, external_id)
    WHERE external_source_type = 'TMDB';
