# PostgreSQL activity before #1219

Part 0 of [#1219](https://github.com/streamarr/streamarr-server/issues/1219) measures how often two
server instances query PostgreSQL on `main`, before parts A to E merge. After parts A to C, the team
runs the same script on the new code and compares the two results files statement by statement.
[`postgres-activity-before-1219.json`](postgres-activity-before-1219.json) holds this run: every
statement's full normalized SQL, calls, rows and execution time, the window of each scenario and
both images.

## What the measurement shows

- **Idle.** In the window of 600.22 s the two instances sent 14,814 statements, 24.68 per second.
  - Scheduler checks, db-scheduler's selects of due executions, made 7,104 of them: 11.84 per
    second. The settings give 12: six schedulers on each instance, each checking once per second.
  - Transaction control made 7,226: 7,106 plain `BEGIN` (11.84 per second) and 120
    `BEGIN READ ONLY`. `pg_stat_statements` does not record which code sent a `BEGIN`.
  - Checks for missed heartbeats made 240 (0.40 per second), progress reports 160 (0.27) and
    `SessionReaper`'s read of the server settings 80 (0.13). No heartbeat or claim ran.
- **Scan.** The scan of 200 movies took 24.9 s by the library's own timestamps. Its window of
  25.57 s held 33,173 statements.
  - The probe scheduler checked for due executions 162 times and the primary artwork scheduler 149
    times: about 6 checks per second each across both instances, against 2 when idle. db-scheduler
    checks again when an execution finishes and its last check claimed its full limit. A local
    request also prompts a check (`immediate-execution-enabled`). The other four schedulers kept
    about 2 checks per second.
  - The schedulers claimed 439 executions: 200 probes, 200 primary artwork tasks, 38 subtitle
    extractions and the library operation.
  - `ArtworkRunWaiter` read the result of an artwork task 1,424 times, with the 2 statements of
    `findCompletionEvidence` each time: 2,848 statements, 111 per second, the largest named source.
    The count holds all of these reads: each wait's first read and its repeats every 100 ms.
    `pg_stat_statements` cannot tell them apart. Its check of the operation's primary artwork every
    2 s ran once.
  - `findProbeStates` ran 201 times and `hasStoredStop` 404 times. The counts fit one read per file
    where the server reads once per file: `findProbeStates` when the scan requests the file's probe,
    and `hasStoredStop` when the walk admits the file and when the server saves the movie's credits.
    That leaves about 1 probe state read and 4 stop reads for `ProbeRuns`' wait and the operation's
    end. The fixture probes in milliseconds, so the scan barely waited for probes.
  - The scan sent 26 heartbeats. Its scheduled work kept the scheduler tables busy for 83 s after
    the scan ended, outside any window.
- **Playback.** The playback session started 2.08 s after the request, and the first media segment
  arrived after 3.07 s. The window of 3.42 s held 264 statements.
  - 48 were scheduler checks and 2 were claims: the probe, and the subtitle extraction that the probe
    requested.
  - 1 read the probe state. 9 scheduled, read and completed the executions of the probe and the
    extraction. The server tried to raise both executions' priority, but only the extraction's
    update changed a row. The probe's changed none.
  - 106 were transaction control. 98 were Other: mostly the probe result's and the extraction's
    reads and writes, the bitrate measurement and authentication checks.

Parts A to C aim to cut repeated checks. `pg_stat_statements` counts every call, so only the change
between this run and the later one shows how many repeats the parts removed.

## Setup

- `main` at `c41839cd4e`, run as the published image
  `streamarr/streamarr-server:sha-c41839cd4eb165a2152d9301bd207c9d55dbb24e` (repository digest
  `sha256:40dc43ad4f17…`, image ID `sha256:21f6fb5580e1…`). The worker is the pin in
  `worker-image.env`. The results file records the name and image ID of both.
- `docker-compose.yml` runs unchanged. [`postgres-activity.compose.yml`](postgres-activity.compose.yml)
  adds a second server instance and a second worker. Each worker shares its server instance's
  network, as the shipped file does. Both instances share PostgreSQL, NATS and the artwork and
  subtitle volumes. The file also loads `pg_stat_statements` and points both instances at the
  script's fake TMDB. Its host ports differ from the shipped ones.
- Every server setting keeps its shipped default: schedulers check every 1 s, heartbeats run every
  15 s, `probe.result-check-interval` and `artwork.runs.result-check-interval` are 2 s, and
  `artwork.runs.task-result-check-interval` is 100 ms. Compose exports metrics every 10 s, so the
  count of waiting bitrate scans also runs every 10 s.
- The scanned library holds 200 copies of `src/test/resources/BigBuckBunny_320x180_10s.mp4`, named
  with the titles of `LargeMovieLibraryScanIT`. The fake TMDB matches every title and gives each
  movie a poster and a backdrop, but no cast, crew, genres or companies. The images are a frame of
  the fixture, written by the worker's FFmpeg. `LargeMovieLibraryScanIT` also gives each movie 40
  credits, delays each TMDB answer by 200 ms and each movie insert by 500 ms. This scan has none of
  that, so it is not that test's workload.
- The script reads PostgreSQL as its own role, `activity_reader`, and leaves that role's statements
  out of the counts.

## Command

From the repository root, with Docker Compose and Python 3:

```sh
STREAMARR_SERVER_IMAGE=streamarr/streamarr-server:sha-<commit> \
  python3 docs/research/measure-postgres-activity.py --output target/postgres-activity-<name>
```

[`measure-postgres-activity.py`](measure-postgres-activity.py) creates the output folder and stops
if the folder exists. Without `--output` it uses `target/postgres-activity`. It starts a new Compose
project, `streamarr-pg-activity-` and a random suffix, runs the three scenarios and then removes that
project and its volumes, even when a step or saving the logs fails. If the removal fails, the error
names the project. It writes `results.md`, `results.json` and `compose.log`. It ignores the shell's
`STREAMARR_`, `POSTGRES_`, `TMDB_`, `COMPOSE_` and `AUTH_TOKEN_` settings, except
`STREAMARR_SERVER_IMAGE` and the two instances' host ports, `STREAMARR_MEASURE_PORT` and
`STREAMARR_MEASURE_PORT_2` (18080 and 18081 by default). So a run never uses an installation's data,
token keys or another worker. Without `STREAMARR_SERVER_IMAGE`, Compose runs the image that
`docker-compose.yml` names.
`--movies` and `--idle-seconds` change the defaults. `--render <results.json>` groups an earlier
run's statements again. `--compare` compares two runs (see below). The run took about 12 minutes.

Before each scenario the script calls `pg_stat_statements_reset()`. After it, one statement reads
the counters and PostgreSQL's time since the reset. That time is the window. It holds the scenario,
the script's own commands around it, 0.22 s in the idle window, and every statement that
`pg_stat_statements` counted. A rate is the calls divided by the window.

1. **Idle.** Both instances hold a worker session and the ServerAdmin exists. No library exists.
   The script waits 600 s.
2. **Scan.** The script adds a movie library of 200 files on the first instance. Adding a library
   starts its scan. The window ends when the script sees `library.scan_completed_on`, which it reads
   every second. The server sets that column when the library operation ends, even when the scan
   fails. So the script then waits until all six scheduler tables are empty, outside any window,
   and requires a healthy library, 200 matched files and 400 saved posters and backdrops.
   Otherwise it stops and records no scan.
3. **Playback.** The script picks one scanned file. It deletes the file's rows from every table with
   a foreign key to `media_file`. On `main` these are `media_file_container_info` (with its streams,
   keyframe positions and chapters), `media_file_probe_task_request`, `subtitle_extraction`,
   `media_file_stream_measurement`, `media_file_bitrate_scan_chunk`,
   `media_file_learned_stream_end` and `session_progress`. It stops if a row or a scheduled
   execution is left. The server then holds nothing that an earlier probe produced for the file, so
   playback probes the file and requests its subtitle extraction, as for a new file. The window
   starts just before `createPlaybackSession` on the first instance and ends after the first media
   segment arrives.

The scan and playback windows are short, and the host was loaded. Compare their calls rather than
their rates or durations.

## How the script groups statements

`pg_stat_statements` does not record which code sent a statement. The script groups each statement
by its text. The patterns live in `source()` in the script.

| Group | Statements |
| --- | --- |
| Scheduler checks | db-scheduler's select of due executions on the six scheduler tables: `select … where picked = $1 and execution_time <= $2 … for update skip locked` |
| Scheduler claims | The `update … set picked` that claims each execution a check found |
| Heartbeats | `update <table> set last_heartbeat = $1 where …` |
| Checks for missed heartbeats | `select * from <table> where picked = $1 and last_heartbeat <= $2` |
| Result checks in waits | `ArtworkRunWaiter`: `countPrimaryImagesAwaitingResultForLibraryOperation` and both reads of `findCompletionEvidence` |
| Probe state and stop reads | `findProbeStates` and `hasStoredStop`. `ProbeRuns` and the playback probe wait send them, and so does other code once per file (see above) |
| Progress reports | `ArtworkProgressReporter`'s backlog every 30 s. `BitrateScansWaiting`'s count every 10 s in Compose |
| Transaction control | `BEGIN`, `COMMIT`, `SET`, `SHOW` and `set_config`. No source can be named |
| Other statements on scheduler tables | Scheduling, completing and rescheduling executions, and reading one execution |
| Other | Everything else, such as the scan's own reads and writes, playback, authentication and `SessionReaper`'s read of the server settings every 15 s |

Three limits apply to the counts.

- `pg_stat_statements` recorded no `COMMIT` in the idle window, against 7,106 `BEGIN`. Transaction
  control therefore undercounts round trips.
- The playback probe wait also reads the stored probe through JPA (`select mfci1_0.… from
  media_file_container_info`). Playback reads the same row for other reasons, so that statement
  stays in Other.
- PostgreSQL keeps the literals in the text of a statement prepared before the reset. In two runs
  of this image the same statement read `set_config('streamarr.actor_id', $1, true)` in one and
  `set_config($2, $1, $3)` in the other. Both had the same `queryid`.

## Comparing after parts A to C

Measure the top of the #1219 stack after all parts land, from a checkout of that commit:

```sh
STREAMARR_SERVER_IMAGE=<image of that commit> \
  python3 docs/research/measure-postgres-activity.py --output target/postgres-activity-after-1219
python3 docs/research/measure-postgres-activity.py --compare \
  docs/research/postgres-activity-before-1219.json target/postgres-activity-after-1219/results.json
```

- `--compare` prints, for each scenario, both windows, each group's calls and rate in both runs, and
  every statement of either run in full with its calls before and after, the change and its rate in
  each run. It keeps one row for each `queryid`. It pairs the two runs' statements by `queryid`
  first, so a statement whose stored text differs still shows as one row. Then it pairs a statement
  by text when no other unpaired statement in either run has that text. Distinct statements can
  share a text, such as `select $1`, so a row names its queryids when another row shows the same
  text. A statement whose SQL changed shows as one row that falls to 0 and one new row.
- `--compare` stops with an error if a file holds fewer than the three scenarios, the runs differ
  in idle time or library size, or PostgreSQL evicted statements, whose calls would be missing. A
  run that fails keeps the results of the scenarios it finished for diagnosis.
- Compare each scenario's calls first. The idle window lasts about 600 s in both runs, so its rates
  per second compare too. Report the host load of both runs beside the results.
- An earlier run of the same image, with the script before the review fixes, counted 14,878 idle
  and 31,714 scan statements, against 14,814 and 33,173 here. Treat a change of a few percent as
  noise.
- A new statement lands in Other until `source()` names it. `--compare` groups both runs with the
  current patterns, so add the pattern and compare again.
- If parts B and C still read through `findProbeStates` and `hasStoredStop`, subtract one probe
  state read and about two stop reads per scanned file to estimate the waits' share.
- The playback deletes the file's rows from every table with a foreign key to `media_file`, so it
  also clears a table that a later part adds.
- Part D keeps each `library_operation` row. The script detects the end of a scan through
  `library.scan_completed_on` and checks the library status, which part D keeps.

## Machine load

The host has 10 cores, and Docker has about 16 GB. Other workers ran integration tests on the same
host during the run. The script saw 10 running containers: this project's 8 and 2 others. The
host's 1-minute load average was 31 when the idle window began, 26 to 41 during the scan and 33 to
37 during the playback. Timed checks almost kept their rates: 11.84 scheduler checks per second
against the 12 that the settings give. Load can lengthen the scan and the playback and add
scheduler checks during them, so compare their statement counts rather than their durations. Each
scenario below lists the load average before and after it.

## Results

The tables below are the output of `--render postgres-activity-before-1219.json`. Each statement
table lists every statement outside Other and Transaction control and the ten most frequent inside
them, with the SQL cut at 160 characters. The JSON file holds every statement in full.

Server image: `streamarr/streamarr-server:sha-c41839cd4eb165a2152d9301bd207c9d55dbb24e sha256:21f6fb5580e138748c930fc418f84186cdca003c9f9f21010685e6109afa2304`. Worker image: `streamarr/streamarr-transcode-worker:0.1.0@sha256:3e1db18cddbe69eb9e3b46d51d345bd602a8581023419f4703794f2bd541cb7c sha256:039d3ffe16456a30a87b6057681f91fbce5b6fe93f712ad64fb174ee40d38c84`.

### Both instances idle for 600 s

Window: 600.22 s. evictedStatements 0.
Host load average (1, 5, 15 min) before: [31.08, 25.3, 18.44], after: [26.4, 28.44, 23.91]. Running containers: 10.

| Source | Distinct statements | Calls | Calls per second |
| --- | ---: | ---: | ---: |
| Scheduler checks | 6 | 7104 | 11.84 |
| Scheduler claims | 0 | 0 | 0.00 |
| Heartbeats | 0 | 0 | 0.00 |
| Checks for missed heartbeats | 6 | 240 | 0.40 |
| Result checks in waits | 0 | 0 | 0.00 |
| Probe state and stop reads | 0 | 0 | 0.00 |
| Progress reports | 2 | 160 | 0.27 |
| Transaction control | 2 | 7226 | 12.04 |
| Other statements on scheduler tables | 0 | 0 | 0.00 |
| Other | 3 | 84 | 0.14 |
| **Total** | 19 | 14814 | 24.68 |

| Calls per second | Calls | Source | Statement |
| ---: | ---: | --- | --- |
| 1.98 | 1186 | Scheduler checks | `SELECT * FROM subtitle_extraction_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKE...` |
| 1.97 | 1185 | Scheduler checks | `SELECT * FROM background_artwork_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED...` |
| 1.97 | 1184 | Scheduler checks | `SELECT * FROM library_operation_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED ...` |
| 1.97 | 1184 | Scheduler checks | `SELECT * FROM primary_artwork_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED LI...` |
| 1.97 | 1184 | Scheduler checks | `SELECT * FROM keyframe_scan_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED LIMI...` |
| 1.97 | 1181 | Scheduler checks | `SELECT * FROM scheduled_tasks WHERE picked = $1 AND execution_time <= $2 AND (priority >= $3 or (task_name, task_instance) in (select task_name, task_instanc...` |
| 0.07 | 40 | Checks for missed heartbeats | `select * from library_operation_scheduled_tasks where picked = $1 and last_heartbeat <= $2 order by last_heartbeat asc` |
| 0.07 | 40 | Checks for missed heartbeats | `select * from primary_artwork_scheduled_tasks where picked = $1 and last_heartbeat <= $2 order by last_heartbeat asc` |
| 0.07 | 40 | Checks for missed heartbeats | `select * from keyframe_scan_scheduled_tasks where picked = $1 and last_heartbeat <= $2 order by last_heartbeat asc` |
| 0.07 | 40 | Checks for missed heartbeats | `select * from scheduled_tasks where picked = $1 and last_heartbeat <= $2 order by last_heartbeat asc` |
| 0.07 | 40 | Checks for missed heartbeats | `select * from background_artwork_scheduled_tasks where picked = $1 and last_heartbeat <= $2 order by last_heartbeat asc` |
| 0.07 | 40 | Checks for missed heartbeats | `select * from subtitle_extraction_scheduled_tasks where picked = $1 and last_heartbeat <= $2 order by last_heartbeat asc` |
| 0.20 | 120 | Progress reports | `select count(*) from keyframe_scan_scheduled_tasks where (task_name = $1 and picked = $2)` |
| 0.07 | 40 | Progress reports | `select artwork_request.target_type, sum(greatest((artwork_request.image_count - (select count(*) from item_result where (item_result.item_id = artwork_reques...` |
| 11.84 | 7106 | Transaction control | `BEGIN` |
| 0.20 | 120 | Transaction control | `BEGIN READ ONLY` |
| 0.13 | 80 | Other | `select ss1_0.id,ss1_0.created_by,ss1_0.created_on,ss1_0.encoder_preset,ss1_0.idle_segment_retention_minutes,ss1_0.last_modified_by,ss1_0.last_modified_on fro...` |
| 0.00 | 2 | Other | `select subtitle_extraction.media_file_id, subtitle_extraction.attempt_id from subtitle_extraction` |
| 0.00 | 2 | Other | `delete from credential_attempt where credential_attempt.attempted_at < cast($1 as timestamp(6) with time zone)` |

### Scan of a library of 200 movies

Window: 25.57 s. library 23039d23-eb76-411e-8508-e50578cfb041, scanSeconds 24.9, evictedStatements 0, backgroundWorkAfterScanSeconds 83.
Host load average (1, 5, 15 min) before: [26.4, 28.44, 23.91], after: [41.23, 31.66, 25.2]. Running containers: 10.

| Source | Distinct statements | Calls | Calls per second |
| --- | ---: | ---: | ---: |
| Scheduler checks | 6 | 506 | 19.79 |
| Scheduler claims | 4 | 439 | 17.17 |
| Heartbeats | 4 | 26 | 1.02 |
| Checks for missed heartbeats | 0 | 0 | 0.00 |
| Result checks in waits | 3 | 2849 | 111.41 |
| Probe state and stop reads | 2 | 605 | 23.66 |
| Progress reports | 2 | 5 | 0.20 |
| Transaction control | 8 | 11095 | 433.87 |
| Other statements on scheduler tables | 12 | 1641 | 64.17 |
| Other | 76 | 16007 | 625.95 |
| **Total** | 117 | 33173 | 1297.22 |

| Calls per second | Calls | Source | Statement |
| ---: | ---: | --- | --- |
| 6.33 | 162 | Scheduler checks | `SELECT * FROM scheduled_tasks WHERE picked = $1 AND execution_time <= $2 AND (priority >= 90 or (task_name, task_instance) in (select task_name, task_instanc...` |
| 5.83 | 149 | Scheduler checks | `SELECT * FROM primary_artwork_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED LI...` |
| 1.96 | 50 | Scheduler checks | `SELECT * FROM library_operation_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED ...` |
| 1.92 | 49 | Scheduler checks | `SELECT * FROM background_artwork_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED...` |
| 1.88 | 48 | Scheduler checks | `SELECT * FROM subtitle_extraction_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKE...` |
| 1.88 | 48 | Scheduler checks | `SELECT * FROM keyframe_scan_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED LIMIT 1` |
| 7.82 | 200 | Scheduler claims | `update scheduled_tasks set picked = $1, picked_by = $2, last_heartbeat = $3, version = version + $6 where task_name = $4 and task_instance = $5` |
| 7.82 | 200 | Scheduler claims | `update primary_artwork_scheduled_tasks set picked = $1, picked_by = $2, last_heartbeat = $3, version = version + $6 where task_name = $4 and task_instance = $5` |
| 1.49 | 38 | Scheduler claims | `update subtitle_extraction_scheduled_tasks set picked = $1, picked_by = $2, last_heartbeat = $3, version = version + $6 where task_name = $4 and task_instanc...` |
| 0.04 | 1 | Scheduler claims | `update library_operation_scheduled_tasks set picked = $1, picked_by = $2, last_heartbeat = $3, version = version + $6 where task_name = $4 and task_instance ...` |
| 0.47 | 12 | Heartbeats | `update scheduled_tasks set last_heartbeat = $1 where task_name = $2 and task_instance = $3 and version = $4` |
| 0.43 | 11 | Heartbeats | `update primary_artwork_scheduled_tasks set last_heartbeat = $1 where task_name = $2 and task_instance = $3 and version = $4` |
| 0.08 | 2 | Heartbeats | `update subtitle_extraction_scheduled_tasks set last_heartbeat = $1 where task_name = $2 and task_instance = $3 and version = $4` |
| 0.04 | 1 | Heartbeats | `update library_operation_scheduled_tasks set last_heartbeat = $1 where task_name = $2 and task_instance = $3 and version = $4` |
| 55.69 | 1424 | Result checks in waits | `select artwork_request.target_id, artwork_request.target_type, artwork_request.generation, artwork_request.library_operation_id from artwork_request where ar...` |
| 55.69 | 1424 | Result checks in waits | `select item_result.item_id, item_result.item_type, item_result.step, item_result.image_type, item_result.outcome, item_result.failure_reason, item_result.det...` |
| 0.04 | 1 | Result checks in waits | `select coalesce(sum(greatest((artwork_request.image_count - (select count(*) from item_result where (item_result.item_id = artwork_request.target_id and item...` |
| 15.80 | 404 | Probe state and stop reads | `select exists (select $2 from library_operation where (library_operation.id = cast($1 as uuid) and library_operation.stop_requested))` |
| 7.86 | 201 | Probe state and stop reads | `select media_file.id, media_file_probe_task_request.source_size, media_file_probe_task_request.source_modified_epoch_second, media_file_probe_task_request.so...` |
| 0.16 | 4 | Progress reports | `select count(*) from keyframe_scan_scheduled_tasks where (task_name = $1 and picked = $2)` |
| 0.04 | 1 | Progress reports | `select artwork_request.target_type, sum(greatest((artwork_request.image_count - (select count(*) from item_result where (item_result.item_id = artwork_reques...` |
| 7.82 | 200 | Other statements on scheduler tables | `insert into subtitle_extraction_scheduled_tasks(task_name, task_instance, task_data, execution_time, picked, version, priority) values($1, $2, $3, $4, $5, $6...` |
| 7.82 | 200 | Other statements on scheduler tables | `select * from subtitle_extraction_scheduled_tasks where task_name = $1 and task_instance = $2` |
| 7.82 | 200 | Other statements on scheduler tables | `delete from scheduled_tasks where task_name = $1 and task_instance = $2 and version = $3` |
| 7.82 | 200 | Other statements on scheduler tables | `select * from scheduled_tasks where task_name = $1 and task_instance = $2` |
| 7.82 | 200 | Other statements on scheduler tables | `insert into primary_artwork_scheduled_tasks(task_name, task_instance, task_data, execution_time, picked, version) values($1, $2, $3, $4, $5, $6 )` |
| 7.82 | 200 | Other statements on scheduler tables | `insert into scheduled_tasks(task_name, task_instance, task_data, execution_time, picked, version, priority) values($1, $2, $3, $4, $5, $6 , $7)` |
| 7.82 | 200 | Other statements on scheduler tables | `delete from primary_artwork_scheduled_tasks where task_name = $1 and task_instance = $2 and version = $3` |
| 7.82 | 200 | Other statements on scheduler tables | `select * from primary_artwork_scheduled_tasks where task_name = $1 and task_instance = $2` |
| 1.49 | 38 | Other statements on scheduler tables | `delete from subtitle_extraction_scheduled_tasks where task_name = $1 and task_instance = $2 and version = $3` |
| 0.04 | 1 | Other statements on scheduler tables | `select * from library_operation_scheduled_tasks where task_name = $1 and task_instance = $2` |
| 0.04 | 1 | Other statements on scheduler tables | `insert into library_operation_scheduled_tasks(task_name, task_instance, task_data, execution_time, picked, version) values($1, $2, $3, $4, $5, $6 )` |
| 0.04 | 1 | Other statements on scheduler tables | `delete from library_operation_scheduled_tasks where task_name = $1 and task_instance = $2 and version = $3` |
| 123.49 | 3158 | Transaction control | `BEGIN READ ONLY` |
| 101.09 | 2585 | Transaction control | `BEGIN` |
| 97.10 | 2483 | Transaction control | `select set_config($2, $1, $3)` |
| 62.57 | 1600 | Other | `insert into image (id, entity_id, entity_type, image_type, variant, width, height, blur_hash, key, content_sha256, ambient_top_left, ambient_top_right, ambie...` |
| 31.44 | 804 | Transaction control | `set local lock_timeout = $1` |
| 26.43 | 676 | Transaction control | `SHOW TRANSACTION ISOLATION LEVEL` |
| 26.43 | 676 | Other | `select mfci1_0.media_file_id,mfci1_0.average_rate_denominator,mfci1_0.average_rate_numerator,mfci1_0.base_rate_denominator,mfci1_0.base_rate_numerator,mfci1_...` |
| 26.43 | 676 | Transaction control | `SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL REPEATABLE READ` |
| 26.43 | 676 | Transaction control | `SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL READ COMMITTED` |
| 26.43 | 676 | Other | `select media_file.id from media_file where media_file.id = cast($1 as uuid) for update` |

### Playback of a file the server has never probed

Window: 3.42 s. mediaFile 0c47b566-2726-4c37-bb69-ffae51173046, playbackSession bc8cfef1-fb5a-4665-bef4-ae3d24024aea, sessionSeconds 2.08, firstSegmentBytes 635307, firstSegmentSeconds 3.07, evictedStatements 0.
Host load average (1, 5, 15 min) before: [32.53, 30.99, 25.54], after: [36.97, 31.94, 25.91]. Running containers: 10.

| Source | Distinct statements | Calls | Calls per second |
| --- | ---: | ---: | ---: |
| Scheduler checks | 6 | 48 | 14.03 |
| Scheduler claims | 2 | 2 | 0.58 |
| Heartbeats | 0 | 0 | 0.00 |
| Checks for missed heartbeats | 0 | 0 | 0.00 |
| Result checks in waits | 0 | 0 | 0.00 |
| Probe state and stop reads | 1 | 1 | 0.29 |
| Progress reports | 0 | 0 | 0.00 |
| Transaction control | 6 | 106 | 30.99 |
| Other statements on scheduler tables | 8 | 9 | 2.63 |
| Other | 42 | 98 | 28.65 |
| **Total** | 65 | 264 | 77.17 |

| Calls per second | Calls | Source | Statement |
| ---: | ---: | --- | --- |
| 2.63 | 9 | Scheduler checks | `SELECT * FROM scheduled_tasks WHERE picked = $1 AND execution_time <= $2 AND (priority >= 90 or (task_name, task_instance) in (select task_name, task_instanc...` |
| 2.34 | 8 | Scheduler checks | `SELECT * FROM library_operation_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED ...` |
| 2.34 | 8 | Scheduler checks | `SELECT * FROM background_artwork_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED...` |
| 2.34 | 8 | Scheduler checks | `SELECT * FROM primary_artwork_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED LI...` |
| 2.34 | 8 | Scheduler checks | `SELECT * FROM keyframe_scan_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED LIMIT 1` |
| 2.05 | 7 | Scheduler checks | `SELECT * FROM subtitle_extraction_scheduled_tasks WHERE picked = $1 AND execution_time <= $2 ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKE...` |
| 0.29 | 1 | Scheduler claims | `update scheduled_tasks set picked = $1, picked_by = $2, last_heartbeat = $3, version = version + $6 where task_name = $4 and task_instance = $5` |
| 0.29 | 1 | Scheduler claims | `update subtitle_extraction_scheduled_tasks set picked = $1, picked_by = $2, last_heartbeat = $3, version = version + 1 where task_name = $4 and task_instance...` |
| 0.29 | 1 | Probe state and stop reads | `select media_file.id, media_file_probe_task_request.source_size, media_file_probe_task_request.source_modified_epoch_second, media_file_probe_task_request.so...` |
| 0.58 | 2 | Other statements on scheduler tables | `select * from subtitle_extraction_scheduled_tasks where task_name = $1 and task_instance = $2` |
| 0.29 | 1 | Other statements on scheduler tables | `insert into subtitle_extraction_scheduled_tasks(task_name, task_instance, task_data, execution_time, picked, version, priority) values($1, $2, $3, $4, $5, $6...` |
| 0.29 | 1 | Other statements on scheduler tables | `delete from scheduled_tasks where task_name = $1 and task_instance = $2 and version = $3` |
| 0.29 | 1 | Other statements on scheduler tables | `update scheduled_tasks set priority = $1 where (task_name = $2 and task_instance = $3 and priority < $4)` |
| 0.29 | 1 | Other statements on scheduler tables | `select * from scheduled_tasks where task_name = $1 and task_instance = $2` |
| 0.29 | 1 | Other statements on scheduler tables | `insert into scheduled_tasks(task_name, task_instance, task_data, execution_time, picked, version, priority) values($1, $2, $3, $4, $5, $6 , $7)` |
| 0.29 | 1 | Other statements on scheduler tables | `update subtitle_extraction_scheduled_tasks set priority = $1 where (task_name = $2 and task_instance = $3 and priority < $4)` |
| 0.29 | 1 | Other statements on scheduler tables | `delete from subtitle_extraction_scheduled_tasks where task_name = $1 and task_instance = $2 and version = $3` |
| 15.49 | 53 | Transaction control | `BEGIN` |
| 6.14 | 21 | Transaction control | `BEGIN READ ONLY` |
| 2.63 | 9 | Transaction control | `SHOW TRANSACTION ISOLATION LEVEL` |
| 2.63 | 9 | Other | `select mfci1_0.media_file_id,mfci1_0.average_rate_denominator,mfci1_0.average_rate_numerator,mfci1_0.base_rate_denominator,mfci1_0.base_rate_numerator,mfci1_...` |
| 2.63 | 9 | Transaction control | `SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL REPEATABLE READ` |
| 2.63 | 9 | Transaction control | `SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL READ COMMITTED` |
| 2.05 | 7 | Other | `select subtitle_extraction.media_file_id, subtitle_extraction.attempt_id, subtitle_extraction.source_size, subtitle_extraction.source_modified_epoch_second, ...` |
| 1.75 | 6 | Other | `select mf1_0.id,mf1_0.created_by,mf1_0.created_on,mf1_0.failure_reason,mf1_0.filename,mf1_0.filepath_uri,mf1_0.last_modified_by,mf1_0.last_modified_on,mf1_0....` |
| 1.46 | 5 | Other | `select exists (select $5 as one from auth_session where (auth_session.id = cast($1 as uuid) and auth_session.account_id = cast($2 as uuid) and auth_session.c...` |
| 1.46 | 5 | Other | `select media_file_container_info.media_file_id, media_file_container_info.chapter_status, media_file_chapter.chapter_index, media_file_chapter.start_seconds,...` |
