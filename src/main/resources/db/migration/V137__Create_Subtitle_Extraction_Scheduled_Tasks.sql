-- db-scheduler's task table, as published for PostgreSQL by the library, for the scheduler that
-- runs subtitle extractions (ADR 0113). An extraction holds its thread while a worker reads the
-- file, so it never takes a thread that runs probes. The server never queries this table directly.
CREATE TABLE subtitle_extraction_scheduled_tasks
(
    task_name            TEXT                     NOT NULL,
    task_instance        TEXT                     NOT NULL,
    task_data            BYTEA,
    execution_time       TIMESTAMP WITH TIME ZONE NOT NULL,
    picked               BOOLEAN                  NOT NULL,
    picked_by            TEXT,
    last_success         TIMESTAMP WITH TIME ZONE,
    last_failure         TIMESTAMP WITH TIME ZONE,
    consecutive_failures INT,
    last_heartbeat       TIMESTAMP WITH TIME ZONE,
    version              BIGINT                   NOT NULL,
    priority             SMALLINT,
    PRIMARY KEY (task_name, task_instance)
);

CREATE INDEX subtitle_extraction_scheduled_tasks_execution_time_idx
    ON subtitle_extraction_scheduled_tasks (execution_time);
CREATE INDEX subtitle_extraction_scheduled_tasks_last_heartbeat_idx
    ON subtitle_extraction_scheduled_tasks (last_heartbeat);
-- Claims sort by priority, then execution time.
CREATE INDEX subtitle_extraction_scheduled_tasks_priority_execution_time_idx
    ON subtitle_extraction_scheduled_tasks (priority DESC, execution_time ASC);
