# PostgreSQL activity before #1219

Part 0 of [#1219](https://github.com/streamarr/streamarr-server/issues/1219) measures how often two
server instances query PostgreSQL on `main`, before parts A to E merge. The team repeats the same
command after parts A to C and compares the tables.

## What the measurement shows

- **Idle.** The two instances send 24.8 statements per second. Scheduler checks make 11.9 of them:
  6 per second per instance, as the issue says. The `BEGIN` that opens each check makes 12.1 more.
  Checks for missed heartbeats run 0.40 times per second, progress reports 0.27 times and
  `SessionReaper`'s read of the server settings 0.13 times. No heartbeats run.
- **Scan.** The scan of 200 movies took 14.9 s. The probe scheduler checked 139 times and the
  primary artwork scheduler 135 times, about 9 checks per second each across both instances,
  against 2 when idle. db-scheduler checks again when an execution finishes and its last check
  claimed its full limit. A local request also prompts a check (`immediate-execution-enabled`). The
  other four schedulers kept 2 checks per second.
- `ArtworkRunWaiter`'s check of each task's artwork every 100 ms ran 1,175 times, with 2 statements
  each: 155 statements per second, the largest named source. Its check of the operation's primary
  artwork every 2 s ran once.
- `findProbeStates` ran 202 times and `hasStoredStop` 405 times. Most of these reads run once per
  file: when the scan requests the file's probe (200), when the walk admits the next file (200) and
  when the server saves a movie's credits (200). That leaves about 2 probe state reads and 5 stop
  reads for `ProbeRuns`' wait and the operation's end. The fixture probes in milliseconds, so the
  scan barely waited for probes.
- The scan sent 21 heartbeats. Its scheduled work kept the scheduler tables busy for 89 s after the
  scan ended, outside any window.
- **Playback.** The playback session started 0.47 s after the request, and the first media segment
  arrived after 0.83 s. PostgreSQL ran 139 statements in that time. 8 were scheduler checks: 3 checks
  of the probe scheduler, the claim of the probe and 4 checks of other schedulers. 1 read the probe
  state. 4 scheduled, read, raised and completed the probe's execution. 76 were Other, mostly
  authentication checks and the probe result's reads and writes.

## Setup

- `main` at `c41839cd4e`, run as the published image
  `streamarr/streamarr-server:sha-c41839cd4eb165a2152d9301bd207c9d55dbb24e`
  (`sha256:40dc43ad4f17…`, the digest of `0.0.12-SNAPSHOT` on 2026-12-19). The worker is the pin in
  `worker-image.env`.
- `docker-compose.yml` runs unchanged. [`postgres-activity.compose.yml`](postgres-activity.compose.yml)
  adds a second server instance and a second worker. Each worker shares its server instance's
  network, as the shipped file does. Both instances share PostgreSQL, NATS and the artwork and
  subtitle volumes. The file also loads `pg_stat_statements` and points both instances at the
  script's fake TMDB. Its host ports differ from the shipped ones.
- Every server setting keeps its shipped default: schedulers check every 1 s, heartbeats run every
  15 s, `probe.result-check-interval` and `artwork.runs.result-check-interval` are 2 s, and
  `artwork.runs.task-result-check-interval` is 100 ms. Compose exports metrics every 10 s, so the
  count of waiting bitrate scans also runs every 10 s.
- The scanned library holds copies of `src/test/resources/BigBuckBunny_320x180_10s.mp4`, named with
  the titles of `LargeMovieLibraryScanIT`. The fake TMDB matches every title and gives each movie a
  poster and a backdrop. The images are a frame of the fixture, written by the worker's FFmpeg.
- The script reads PostgreSQL as its own role, `activity_reader`, and leaves that role's statements
  out of the tables.

## Command

From the repository root, with Docker Compose and Python 3:

```sh
STREAMARR_SERVER_IMAGE=streamarr/streamarr-server:sha-<commit> \
  python3 docs/research/measure-postgres-activity.py
```

[`measure-postgres-activity.py`](measure-postgres-activity.py) starts the Compose project
`streamarr-pg-activity`, runs the three scenarios and removes the project and its volumes. It writes
`results.md`, `results.json` and `compose.log` to `target/postgres-activity`. `--movies`,
`--idle-seconds`, `--output` and `--keep` change the defaults. `--render <results.json>` groups an
earlier run's statements again, for example after a change to the patterns. Without
`STREAMARR_SERVER_IMAGE`, Compose runs the image that `docker-compose.yml` names. The run took
12 minutes.

Before each scenario the script calls `pg_stat_statements_reset()`. After it, the script reads
`pg_stat_statements`. A rate is the calls divided by the scenario's window.

1. **Idle.** Both instances hold a worker session and the ServerAdmin exists. No library exists.
   The script waits 600 s.
2. **Scan.** The script adds a movie library of 200 files on the first instance. Adding a library
   starts its scan. The window ends when the script sees `library.scan_completed_on`, which the
   server sets when the library operation ends. The script reads it every second. The script then
   waits until all six scheduler tables are empty, outside any window.
3. **Playback.** The script picks one scanned file. It deletes the file's probe result and probe
   request, as `V097__Delete_Probe_Results_Before_Version_4.sql` deletes results. The server then
   holds no probe outcome for the file. The window runs from `createPlaybackSession` on the first
   instance until the first media segment arrives.

The scan and playback windows are short, so compare their calls rather than their rates.

## How the script groups statements

`pg_stat_statements` does not record which code sent a statement. The script groups each statement
by its text. The patterns live in `source()` in the script.

| Group | Statements |
| --- | --- |
| Scheduler checks | db-scheduler's lock-and-fetch on the six scheduler tables: `select … for update skip locked`, and the `update … set picked` that claims each execution found |
| Heartbeats | `update <table> set last_heartbeat = $1 where …` |
| Checks for missed heartbeats | `select * from <table> where picked = $1 and last_heartbeat <= $2` |
| Result checks in waits | `ArtworkRunWaiter`: `countPrimaryImagesAwaitingResultForLibraryOperation` and both reads of `findCompletionEvidence` |
| Probe state and stop reads | `findProbeStates` and `hasStoredStop`. `ProbeRuns` and the playback probe wait send them, and so does other code once per file (see above) |
| Progress reports | `ArtworkProgressReporter`'s backlog every 30 s. `BitrateScansWaiting`'s count every 10 s in Compose |
| Transaction control | `BEGIN`, `COMMIT`, `SET`, `SHOW` and `set_config`. No source can be named |
| Other statements on scheduler tables | Scheduling, completing and rescheduling executions, and reading one execution |
| Other | Everything else, such as the scan's own reads and writes, playback, authentication and `SessionReaper`'s read of the server settings every 15 s |

Two limits apply to the counts.

- `pg_stat_statements` records almost no `COMMIT`: 2 in the idle window, against 7,137 `BEGIN`.
  Transaction control therefore undercounts round trips.
- The playback probe wait also reads the stored probe through JPA (`select mfci1_0.… from
  media_file_container_info`). Playback reads the same row for other reasons, so that statement
  stays in Other.

## Comparing after parts A to C

- Run the same command with the image of the new `main` and compare the group tables.
- If parts B and C still read through `findProbeStates` and `hasStoredStop`, subtract one probe
  state read and about two stop reads per scanned file to estimate the waits' share.
- A new statement lands in Other until `source()` names it. Add its pattern, then regroup both runs
  with `--render`.
- Part D keeps each `library_operation` row. The script detects the end of a scan through
  `library.scan_completed_on`, which part D keeps.

## Machine load

The host has 10 cores, and Docker has about 16 GB. Other workers ran builds and tests on the same
host during the run. When the script sampled, only this project's 8 containers ran. The host's
1-minute load average was 37 when the idle window began, 19 to 20 during the scan and 10 during the
playback. Timed checks kept their rates: 11.9 scheduler checks per second against the 12 that the
settings give. Load can lengthen the scan and the playback, so compare their durations with care.
Each scenario below lists the load average before and after it.

## Results

### Both instances idle for 600 s

Window: 600.0 s. evictedStatements 0.
Host load average (1, 5, 15 min) before: [36.98, 21.83, 19.53], after: [18.96, 20.62, 19.91]. Running containers: 8.

| Source | Distinct statements | Calls | Calls per second |
| --- | ---: | ---: | ---: |
| Scheduler checks | 6 | 7135 | 11.89 |
| Heartbeats | 0 | 0 | 0.00 |
| Checks for missed heartbeats | 6 | 240 | 0.40 |
| Result checks in waits | 0 | 0 | 0.00 |
| Probe state and stop reads | 0 | 0 | 0.00 |
| Progress reports | 2 | 160 | 0.27 |
| Transaction control | 3 | 7259 | 12.10 |
| Other statements on scheduler tables | 0 | 0 | 0.00 |
| Other | 3 | 84 | 0.14 |
| **Total** | 20 | 14878 | 24.80 |

| Calls per second | Calls | Source | Statement |
| ---: | ---: | --- | --- |
| 1.98 | 1190 | Scheduler checks | `SELECT * FROM subtitle_extraction_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKE...` |
| 1.98 | 1190 | Scheduler checks | `SELECT * FROM background_artwork_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED...` |
| 1.98 | 1189 | Scheduler checks | `SELECT * FROM library_operation_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED ...` |
| 1.98 | 1189 | Scheduler checks | `SELECT * FROM scheduled_tasks WHERE picked = $1 AND execution_time <= $2 AND (priority >= $3 or (task_name, task_instance) in (select task_name, task_instanc...` |
| 1.98 | 1189 | Scheduler checks | `SELECT * FROM primary_artwork_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED LI...` |
| 1.98 | 1188 | Scheduler checks | `SELECT * FROM keyframe_scan_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED LIMI...` |
| 0.07 | 40 | Checks for missed heartbeats | `select * from library_operation_scheduled_tasks where picked = $1 and last_heartbeat <= $2 order by last_heartbeat asc` |
| 0.07 | 40 | Checks for missed heartbeats | `select * from primary_artwork_scheduled_tasks where picked = $1 and last_heartbeat <= $2 order by last_heartbeat asc` |
| 0.07 | 40 | Checks for missed heartbeats | `select * from keyframe_scan_scheduled_tasks where picked = $1 and last_heartbeat <= $2 order by last_heartbeat asc` |
| 0.07 | 40 | Checks for missed heartbeats | `select * from scheduled_tasks where picked = $1 and last_heartbeat <= $2 order by last_heartbeat asc` |
| 0.07 | 40 | Checks for missed heartbeats | `select * from background_artwork_scheduled_tasks where picked = $1 and last_heartbeat <= $2 order by last_heartbeat asc` |
| 0.07 | 40 | Checks for missed heartbeats | `select * from subtitle_extraction_scheduled_tasks where picked = $1 and last_heartbeat <= $2 order by last_heartbeat asc` |
| 0.20 | 120 | Progress reports | `select count(*) from keyframe_scan_scheduled_tasks where (task_name = $1 and picked = $2)` |
| 0.07 | 40 | Progress reports | `select artwork_request.target_type, sum(greatest((artwork_request.image_count - (select count(*) from item_result where (item_result.item_id = artwork_reques...` |
| 11.89 | 7137 | Transaction control | `BEGIN` |
| 0.20 | 120 | Transaction control | `BEGIN READ ONLY` |
| 0.13 | 80 | Other | `select ss1_0.id,ss1_0.created_by,ss1_0.created_on,ss1_0.encoder_preset,ss1_0.idle_segment_retention_minutes,ss1_0.last_modified_by,ss1_0.last_modified_on fro...` |
| 0.00 | 2 | Transaction control | `COMMIT` |
| 0.00 | 2 | Other | `select subtitle_extraction.media_file_id, subtitle_extraction.attempt_id from subtitle_extraction` |
| 0.00 | 2 | Other | `delete from credential_attempt where credential_attempt.attempted_at < cast($1 as timestamp(6) with time zone)` |

### Scan of a library of 200 movies

Window: 15.2 s. library 33f0a176-4945-47fe-b43d-db363a0945d3, scanSeconds 14.9, mediaFiles 200, evictedStatements 0, backgroundWorkAfterScanSeconds 89.
Host load average (1, 5, 15 min) before: [18.96, 20.62, 19.91], after: [19.89, 20.75, 19.97]. Running containers: 8.

| Source | Distinct statements | Calls | Calls per second |
| --- | ---: | ---: | ---: |
| Scheduler checks | 10 | 821 | 54.01 |
| Heartbeats | 3 | 21 | 1.38 |
| Checks for missed heartbeats | 0 | 0 | 0.00 |
| Result checks in waits | 3 | 2351 | 154.67 |
| Probe state and stop reads | 2 | 607 | 39.93 |
| Progress reports | 2 | 3 | 0.20 |
| Transaction control | 8 | 10547 | 693.88 |
| Other statements on scheduler tables | 12 | 1627 | 107.04 |
| Other | 76 | 15737 | 1035.33 |
| **Total** | 116 | 31714 | 2086.45 |

| Calls per second | Calls | Source | Statement |
| ---: | ---: | --- | --- |
| 13.16 | 200 | Scheduler checks | `update scheduled_tasks set picked = $1, picked_by = $2, last_heartbeat = $3, version = version + $6 where task_name = $4 and task_instance = $5` |
| 13.16 | 200 | Scheduler checks | `update primary_artwork_scheduled_tasks set picked = $1, picked_by = $2, last_heartbeat = $3, version = version + $6 where task_name = $4 and task_instance = $5` |
| 9.14 | 139 | Scheduler checks | `SELECT * FROM scheduled_tasks WHERE picked = $1 AND execution_time <= $2 AND (priority >= 90 or (task_name, task_instance) in (select task_name, task_instanc...` |
| 8.88 | 135 | Scheduler checks | `SELECT * FROM primary_artwork_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED LI...` |
| 2.04 | 31 | Scheduler checks | `SELECT * FROM library_operation_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED ...` |
| 2.04 | 31 | Scheduler checks | `SELECT * FROM background_artwork_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED...` |
| 1.97 | 30 | Scheduler checks | `SELECT * FROM subtitle_extraction_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKE...` |
| 1.97 | 30 | Scheduler checks | `SELECT * FROM keyframe_scan_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED LIMIT 1` |
| 1.58 | 24 | Scheduler checks | `update subtitle_extraction_scheduled_tasks set picked = $1, picked_by = $2, last_heartbeat = $3, version = version + $6 where task_name = $4 and task_instanc...` |
| 0.07 | 1 | Scheduler checks | `update library_operation_scheduled_tasks set picked = $1, picked_by = $2, last_heartbeat = $3, version = version + $6 where task_name = $4 and task_instance ...` |
| 1.05 | 16 | Heartbeats | `update primary_artwork_scheduled_tasks set last_heartbeat = $1 where task_name = $2 and task_instance = $3 and version = $4` |
| 0.26 | 4 | Heartbeats | `update scheduled_tasks set last_heartbeat = $1 where task_name = $2 and task_instance = $3 and version = $4` |
| 0.07 | 1 | Heartbeats | `update library_operation_scheduled_tasks set last_heartbeat = $1 where task_name = $2 and task_instance = $3 and version = $4` |
| 77.30 | 1175 | Result checks in waits | `select artwork_request.target_id, artwork_request.target_type, artwork_request.generation, artwork_request.library_operation_id from artwork_request where ar...` |
| 77.30 | 1175 | Result checks in waits | `select item_result.item_id, item_result.item_type, item_result.step, item_result.image_type, item_result.outcome, item_result.failure_reason, item_result.det...` |
| 0.07 | 1 | Result checks in waits | `select coalesce(sum(greatest((artwork_request.image_count - (select count(*) from item_result where (item_result.item_id = artwork_request.target_id and item...` |
| 26.64 | 405 | Probe state and stop reads | `select exists (select $2 from library_operation where (library_operation.id = cast($1 as uuid) and library_operation.stop_requested))` |
| 13.29 | 202 | Probe state and stop reads | `select media_file.id, media_file_probe_task_request.source_size, media_file_probe_task_request.source_modified_epoch_second, media_file_probe_task_request.so...` |
| 0.13 | 2 | Progress reports | `select count(*) from keyframe_scan_scheduled_tasks where (task_name = $1 and picked = false)` |
| 0.07 | 1 | Progress reports | `select artwork_request.target_type, sum(greatest((artwork_request.image_count - (select count(*) from item_result where (item_result.item_id = artwork_reques...` |
| 13.16 | 200 | Other statements on scheduler tables | `insert into subtitle_extraction_scheduled_tasks(task_name, task_instance, task_data, execution_time, picked, version, priority) values($1, $2, $3, $4, $5, $6...` |
| 13.16 | 200 | Other statements on scheduler tables | `select * from subtitle_extraction_scheduled_tasks where task_name = $1 and task_instance = $2` |
| 13.16 | 200 | Other statements on scheduler tables | `delete from scheduled_tasks where task_name = $1 and task_instance = $2 and version = $3` |
| 13.16 | 200 | Other statements on scheduler tables | `select * from scheduled_tasks where task_name = $1 and task_instance = $2` |
| 13.16 | 200 | Other statements on scheduler tables | `insert into primary_artwork_scheduled_tasks(task_name, task_instance, task_data, execution_time, picked, version) values($1, $2, $3, $4, $5, $6 )` |
| 13.16 | 200 | Other statements on scheduler tables | `insert into scheduled_tasks(task_name, task_instance, task_data, execution_time, picked, version, priority) values($1, $2, $3, $4, $5, $6 , $7)` |
| 13.16 | 200 | Other statements on scheduler tables | `delete from primary_artwork_scheduled_tasks where task_name = $1 and task_instance = $2 and version = $3` |
| 13.16 | 200 | Other statements on scheduler tables | `select * from primary_artwork_scheduled_tasks where task_name = $1 and task_instance = $2` |
| 1.58 | 24 | Other statements on scheduler tables | `delete from subtitle_extraction_scheduled_tasks where task_name = $1 and task_instance = $2 and version = $3` |
| 0.07 | 1 | Other statements on scheduler tables | `select * from library_operation_scheduled_tasks where task_name = $1 and task_instance = $2` |
| 0.07 | 1 | Other statements on scheduler tables | `insert into library_operation_scheduled_tasks(task_name, task_instance, task_data, execution_time, picked, version) values($1, $2, $3, $4, $5, $6 )` |
| 0.07 | 1 | Other statements on scheduler tables | `delete from library_operation_scheduled_tasks where task_name = $1 and task_instance = $2 and version = $3` |
| 188.75 | 2869 | Transaction control | `BEGIN READ ONLY` |
| 161.51 | 2455 | Transaction control | `select set_config('streamarr.actor_id', $1, true)` |
| 160.99 | 2447 | Transaction control | `BEGIN` |
| 105.26 | 1600 | Other | `insert into image (id, entity_id, entity_type, image_type, variant, width, height, blur_hash, key, content_sha256, ambient_top_left, ambient_top_right, ambie...` |
| 52.89 | 804 | Transaction control | `set local lock_timeout = $1` |
| 42.63 | 648 | Transaction control | `SHOW TRANSACTION ISOLATION LEVEL` |
| 42.63 | 648 | Other | `select mfci1_0.media_file_id,mfci1_0.average_rate_denominator,mfci1_0.average_rate_numerator,mfci1_0.base_rate_denominator,mfci1_0.base_rate_numerator,mfci1_...` |
| 42.63 | 648 | Transaction control | `SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL REPEATABLE READ` |
| 42.63 | 648 | Transaction control | `SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL READ COMMITTED` |
| 42.63 | 648 | Other | `select media_file.id from media_file where media_file.id = cast($1 as uuid) for update` |

### Playback of a file the server has never probed

Window: 0.8 s. mediaFile a76387c8-e7e5-4f65-ae5b-c017cafd3f31, playbackSession 5378173c-944b-4304-bac4-b12f5a1aa4a9, sessionSeconds 0.47, firstSegmentBytes 634732, firstSegmentSeconds 0.83, evictedStatements 0.
Host load average (1, 5, 15 min) before: [9.82, 17.47, 18.81], after: [9.82, 17.47, 18.81]. Running containers: 8.

| Source | Distinct statements | Calls | Calls per second |
| --- | ---: | ---: | ---: |
| Scheduler checks | 6 | 8 | 10.00 |
| Heartbeats | 0 | 0 | 0.00 |
| Checks for missed heartbeats | 0 | 0 | 0.00 |
| Result checks in waits | 0 | 0 | 0.00 |
| Probe state and stop reads | 1 | 1 | 1.25 |
| Progress reports | 0 | 0 | 0.00 |
| Transaction control | 6 | 50 | 62.50 |
| Other statements on scheduler tables | 4 | 4 | 5.00 |
| Other | 37 | 76 | 95.00 |
| **Total** | 54 | 139 | 173.75 |

| Calls per second | Calls | Source | Statement |
| ---: | ---: | --- | --- |
| 3.75 | 3 | Scheduler checks | `SELECT * FROM scheduled_tasks WHERE picked = $1 AND execution_time <= $2 AND (priority >= 90 or (task_name, task_instance) in (select task_name, task_instanc...` |
| 1.25 | 1 | Scheduler checks | `update scheduled_tasks set picked = $1, picked_by = $2, last_heartbeat = $3, version = version + $6 where task_name = $4 and task_instance = $5` |
| 1.25 | 1 | Scheduler checks | `SELECT * FROM library_operation_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED ...` |
| 1.25 | 1 | Scheduler checks | `SELECT * FROM subtitle_extraction_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKE...` |
| 1.25 | 1 | Scheduler checks | `SELECT * FROM background_artwork_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED...` |
| 1.25 | 1 | Scheduler checks | `SELECT * FROM primary_artwork_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED LI...` |
| 1.25 | 1 | Probe state and stop reads | `select media_file.id, media_file_probe_task_request.source_size, media_file_probe_task_request.source_modified_epoch_second, media_file_probe_task_request.so...` |
| 1.25 | 1 | Other statements on scheduler tables | `delete from scheduled_tasks where task_name = $1 and task_instance = $2 and version = $3` |
| 1.25 | 1 | Other statements on scheduler tables | `update scheduled_tasks set priority = $1 where (task_name = $2 and task_instance = $3 and priority < $4)` |
| 1.25 | 1 | Other statements on scheduler tables | `select * from scheduled_tasks where task_name = $1 and task_instance = $2` |
| 1.25 | 1 | Other statements on scheduler tables | `insert into scheduled_tasks(task_name, task_instance, task_data, execution_time, picked, version, priority) values($1, $2, $3, $4, $5, $6 , $7)` |
| 20.00 | 16 | Transaction control | `BEGIN READ ONLY` |
| 12.50 | 10 | Transaction control | `BEGIN` |
| 8.75 | 7 | Transaction control | `SHOW TRANSACTION ISOLATION LEVEL` |
| 8.75 | 7 | Other | `select mfci1_0.media_file_id,mfci1_0.average_rate_denominator,mfci1_0.average_rate_numerator,mfci1_0.base_rate_denominator,mfci1_0.base_rate_numerator,mfci1_...` |
| 8.75 | 7 | Transaction control | `SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL REPEATABLE READ` |
| 8.75 | 7 | Transaction control | `SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL READ COMMITTED` |
| 6.25 | 5 | Other | `select exists (select $5 as one from auth_session where (auth_session.id = cast($1 as uuid) and auth_session.account_id = cast($2 as uuid) and auth_session.c...` |
| 6.25 | 5 | Other | `select profile.id, profile.created_on, profile.created_by, profile.last_modified_on, profile.last_modified_by, profile.household_id, profile.name, profile.ki...` |
| 6.25 | 5 | Other | `select user_account.enabled, user_account.server_admin from user_account where user_account.id = cast($1 as uuid)` |
| 6.25 | 5 | Other | `select exists (select 1 as one from user_account where (user_account.id = cast($1 as uuid) and (user_account.household_id = cast($2 as uuid) or exists (selec...` |
