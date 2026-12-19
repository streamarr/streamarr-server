-- A library operation's row stays after the operation ends, until its library is removed, so a
-- ServerAdmin can read the library's history. The end sets ended_at and the conclusion together.
CREATE TYPE library_operation_conclusion AS ENUM ('FINISHED', 'FAILED', 'STOPPED');

ALTER TABLE library_operation
    ADD COLUMN ended_at   TIMESTAMP WITH TIME ZONE,
    ADD COLUMN conclusion library_operation_conclusion,
    ADD CONSTRAINT library_operation_end_check CHECK ((ended_at IS NULL) = (conclusion IS NULL)),
    DROP CONSTRAINT library_operation_library_id_key;

-- A library has at most one open operation: one that has not ended.
CREATE UNIQUE INDEX library_operation_open_library_id_key
    ON library_operation (library_id)
    WHERE ended_at IS NULL;

-- Serves the library's history, most recent end first, and the delete that removeLibrary cascades.
CREATE INDEX library_operation_library_id_ended_at_idx
    ON library_operation (library_id, ended_at, id);
