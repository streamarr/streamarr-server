"""Check measure-postgres-activity.py without starting the measured deployment.

A fake `docker` command stands in for Docker. It records each call, and it answers `compose up`
by saving the tested fields of the configuration that the real Compose resolves, then fails, so no
container starts. The fixture tests run SQL in a throwaway PostgreSQL container. Run from the
repository root:
python3 -m unittest discover -s docs/research -p 'test_*.py'
"""

import contextlib
import errno
import io
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
SCRIPT = HERE / "measure-postgres-activity.py"
ROOT = HERE.parents[1]
program = runpy.run_path(str(SCRIPT))
WORKER_PIN = dict(line.split("=", 1) for line in (ROOT / "worker-image.env").read_text().split())[
    "STREAMARR_WORKER_IMAGE"]
FAKE_DOCKER = """
import json, os, subprocess, sys
arguments = sys.argv[1:]
with open(LOG, "a") as log:
    log.write(json.dumps(arguments) + "\\n")
if "down" in arguments and os.environ.get("FAKE_DOCKER_DOWN_FAILS"):
    sys.exit("Cannot connect to the Docker daemon")
if arguments[0] == "inspect":
    sys.exit(f"Error: No such object: {arguments[-1]}")
if "up" in arguments:
    up = arguments.index("up")
    resolved = subprocess.run([DOCKER, *arguments[:up], "config", "--format", "json"],
                              capture_output=True, text=True)
    # Only the fields under test: the resolved configuration holds every setting it inherits.
    services = {name: {
        "image": service["image"],
        "binds": [volume["source"] for volume in service.get("volumes", [])
                  if volume["type"] == "bind"],
        "workerSlots": service.get("environment", {}).get("TRANSCODE_WORKER_SLOTS"),
        "tokenSettings": [key for key, value in service.get("environment", {}).items()
                          if key.startswith("AUTH_TOKEN_") and value is not None]}
        for name, service in json.loads(resolved.stdout or "{}").get("services", {}).items()}
    with open(CONFIG, "w") as config:
        config.write(json.dumps(services) if services else resolved.stderr)
    sys.exit(1)
"""


class FakeDocker:
    def __init__(self, folder):
        self.log = folder / "docker-calls.jsonl"
        self.config = folder / "resolved-config.json"
        command = folder / "bin" / "docker"
        command.parent.mkdir()
        command.write_text(f"#!{sys.executable}\nLOG, CONFIG, DOCKER = {str(self.log)!r},"
                           f" {str(self.config)!r}, {shutil.which('docker')!r}" + FAKE_DOCKER)
        command.chmod(0o755)
        self.path = f"{command.parent}{os.pathsep}{os.environ['PATH']}"

    def calls(self):
        if not self.log.exists():
            return []
        return [json.loads(line) for line in self.log.read_text().splitlines()]

    def lifecycle(self):
        """Each `compose up` and `compose down` with its project, in order."""
        return [(subcommand_of(call), project_of(call)) for call in self.calls()
                if call[0] == "compose" and subcommand_of(call) in ("up", "down")]

    def run_script(self, *arguments, **environment):
        return subprocess.run([sys.executable, str(SCRIPT), *arguments], cwd=ROOT,
                              env=dict(os.environ, PATH=self.path, **environment),
                              capture_output=True, text=True, timeout=120)


def project_of(call):
    return call[call.index("--project-name") + 1]


def subcommand_of(call):
    return call[call.index("worker-image.env") + 1]


class OutputFolderTests(unittest.TestCase):
    """Output folder"""

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name).resolve()
        self.docker = FakeDocker(self.folder)

    def test_should_refuse_the_folder_and_keep_its_files_when_the_output_folder_exists(self):
        existing = self.folder / "earlier-run"
        existing.mkdir()
        (existing / "results.json").write_text("{}")
        (self.folder / "link").symlink_to(existing)

        for output in (existing, self.folder / "link"):
            with self.subTest(output=output.name):
                result = self.docker.run_script("--output", str(output), "--movies", "1")

                self.assertEqual(result.returncode, 2, result.stderr)
                self.assertIn("exists", result.stderr)
                self.assertEqual((existing / "results.json").read_text(), "{}")
                self.assertEqual(self.docker.calls(), [])


class ComposeEnvironmentTests(unittest.TestCase):
    """Compose environment"""

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name).resolve()
        self.docker = FakeDocker(self.folder)

    def test_should_resolve_private_volumes_and_the_pinned_worker_when_the_shell_exports_settings(
            self):
        self.docker.run_script("--output", str(self.folder / "run"), "--movies", "1",
                               STREAMARR_DATA_PATH="/example/existing",
                               STREAMARR_WORKER_IMAGE="example/worker:local",
                               STREAMARR_WORKER_SLOTS="4", COMPOSE_PROFILES="observability")

        services = json.loads(self.docker.config.read_text())
        binds = {source for service in services.values() for source in service["binds"]}
        self.assertEqual(binds, {str(self.folder / "run" / "media")})
        self.assertEqual(services["transcode-worker"]["image"], WORKER_PIN)
        self.assertEqual(services["transcode-worker"]["workerSlots"], "1")
        self.assertNotIn("otel-collector", services)

    def test_should_let_the_servers_keep_their_own_signing_key_when_the_shell_exports_token_keys(
            self):
        self.docker.run_script("--output", str(self.folder / "run"), "--movies", "1",
                               AUTH_TOKEN_SIGNING_KEY="dummy-signing-key",
                               AUTH_TOKEN_VERIFICATION_KEYS="dummy-verification-keys")

        services = json.loads(self.docker.config.read_text())
        for server in ("streamarr-server", "streamarr-server-2"):
            self.assertEqual(services[server]["tokenSettings"], [], server)

    def test_should_run_the_shell_s_server_image_when_streamarr_server_image_is_set(self):
        self.docker.run_script("--output", str(self.folder / "run"), "--movies", "1",
                               STREAMARR_SERVER_IMAGE="example/server:measured")

        services = json.loads(self.docker.config.read_text())
        for server in ("streamarr-server", "streamarr-server-2"):
            self.assertEqual(services[server]["image"], "example/server:measured", server)

    def assert_each_run_removed_the_project_it_started(self, runs):
        lifecycle = self.docker.lifecycle()
        started = [project for subcommand, project in lifecycle if subcommand == "up"]
        self.assertEqual(len(set(started)), runs, lifecycle)
        self.assertEqual(lifecycle, [(subcommand, project) for project in started
                                     for subcommand in ("up", "down")])

    def test_should_remove_only_the_project_it_started_when_two_runs_fail(self):
        for run in ("first", "second"):
            self.docker.run_script("--output", str(self.folder / run), "--movies", "1")

        self.assert_each_run_removed_the_project_it_started(runs=2)

    def test_should_remove_the_project_it_started_when_saving_the_logs_fails(self):
        full_disk = OSError(errno.ENOSPC, "No space left on device")
        arguments = ["measure", "--output", str(self.folder / "run"), "--movies", "1"]

        with (patch.dict(os.environ, PATH=self.docker.path), patch.object(sys, "argv", arguments),
              patch.object(Path, "write_text", side_effect=full_disk),
              contextlib.redirect_stdout(io.StringIO()), self.assertRaises(OSError)):
            program["main"]()

        self.assert_each_run_removed_the_project_it_started(runs=1)

    def test_should_stop_when_docker_cannot_inspect_the_image_of_a_service(self):
        compose = program["Compose"]("streamarr-pg-activity-test", {"PATH": self.docker.path})

        with (patch.dict(os.environ, PATH=self.docker.path),
              self.assertRaisesRegex(RuntimeError, "transcode-worker.*No such object")):
            program["image_of"](compose, "transcode-worker")

    def test_should_name_the_project_left_behind_when_its_removal_fails(self):
        result = self.docker.run_script("--output", str(self.folder / "run"), "--movies", "1",
                                        FAKE_DOCKER_DOWN_FAILS="1")

        (_, project), _ = self.docker.lifecycle()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(f"down --volumes failed in Compose project {project}", result.stderr)


class Clock(program["Compose"]):
    """Answers the reset and the read of pg_stat_statements as PostgreSQL does, on a clock that
    each command advances while it starts."""

    COMMAND_START = 0.1

    def __init__(self, calls):
        self.calls = calls
        self.now = 0.0
        self.reset_at = None

    def run(self, *arguments, check=True):
        statement = arguments[-1]
        self.now += self.COMMAND_START
        if "pg_stat_statements_reset()" in statement:
            self.reset_at = self.now
            self.now += 0.05
            return ""
        return json.dumps({"seconds": self.now - self.reset_at, "evicted": 0, "statements": [
            {"queryid": 1, "calls": self.calls, "total_exec_time": 1.0, "rows": 0,
             "query": "BEGIN"}]})


class WindowTests(unittest.TestCase):
    """Measurement window"""

    def test_should_divide_calls_by_the_database_time_between_reset_and_read_when_commands_take_time(
            self):
        database = Clock(calls=139)
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        docker = FakeDocker(Path(folder.name))

        def playback():
            database.now += 0.83

        with patch.dict(os.environ, PATH=docker.path):
            scenario = program["measure"](database, "Playback", playback)

        self.assertAlmostEqual(scenario["windowSeconds"], 0.98, places=6)
        report = program["markdown"]({"serverImage": "image", "workerImage": "worker",
                                      "scenarios": [scenario]})
        self.assertIn("| **Total** | 1 | 139 | 141.84 |", report)


class Database(program["Compose"]):
    """A Compose whose `postgres` service is a throwaway PostgreSQL container."""

    def __init__(self, container):
        self.container = container

    def run(self, *arguments, check=True):
        if arguments[:3] != ("exec", "-T", "postgres"):
            raise AssertionError(f"Only psql runs in the throwaway database, not {arguments}")
        return subprocess.run(["docker", "exec", "-u", "postgres", self.container, *arguments[3:]],
                              capture_output=True, text=True, check=True).stdout


def start_database(test_case):
    container = subprocess.run(
        ["docker", "run", "--detach", "--rm", "--entrypoint", "tail", "postgres:19-alpine", "-f",
         "/dev/null"], capture_output=True, text=True, check=True).stdout.strip()
    test_case.addClassCleanup(subprocess.run, ["docker", "rm", "--force", container],
                              capture_output=True)
    # pg_ctl -w returns once the server accepts connections.
    subprocess.run(["docker", "exec", "-u", "postgres", container, "sh", "-c",
                    "initdb -D /tmp/data -A trust >/dev/null && pg_ctl -D /tmp/data -w -l /tmp/log"
                    " -o '-c shared_preload_libraries=pg_stat_statements' start >/dev/null"
                    " && createuser -s activity_reader && createdb streamarr"],
                   capture_output=True, text=True, check=True)
    return Database(container)


class SnapshotTests(unittest.TestCase):
    """Counter snapshot"""

    @classmethod
    def setUpClass(cls):
        cls.database = start_database(cls)
        cls.database.sql("create extension pg_stat_statements")

    def test_should_read_the_server_s_statements_and_postgresql_s_time_since_the_reset_when_measuring(
            self):
        def scenario():
            self.database.sql("select 42", role="postgres")

        with contextlib.redirect_stdout(io.StringIO()):
            measured = program["measure"](self.database, "Fixture", scenario)

        self.assertGreater(measured["windowSeconds"], 0)
        self.assertLess(measured["windowSeconds"], 60)
        self.assertEqual([(s["query"], s["calls"]) for s in measured["statements"]],
                         [("select $1", 1)])
        self.assertEqual(measured["details"], {"evictedStatements": 0})


class PlaybackFixtureTests(unittest.TestCase):
    """Playback fixture"""

    @classmethod
    def setUpClass(cls):
        cls.database = start_database(cls)
        cls.database.sql(
            "create table media_file (id uuid primary key, library_id uuid, filename text);"
            " create table media_file_container_info (media_file_id uuid primary key"
            "   references media_file (id));"
            " create table media_file_probe_task_request (media_file_id uuid primary key"
            "   references media_file (id));"
            " create table subtitle_extraction (media_file_id uuid primary key"
            "   references media_file (id));"
            " create table session_progress (id uuid primary key, media_file_id uuid not null,"
            "   constraint progress_file foreign key (media_file_id) references media_file (id));"
            + "".join(f" create table {table} (task_name text);"
                      for table in program["SCHEDULER_TABLES"]))

    def test_should_delete_every_row_that_refers_to_the_file_when_preparing_an_unprobed_playback(
            self):
        library = "11111111-1111-1111-1111-111111111111"
        played, other = "aaaaaaaa-0000-0000-0000-000000000000", "bbbbbbbb-0000-0000-0000-000000000000"
        self.database.sql(
            "insert into media_file (id, library_id, filename) values"
            f" ('{played}', '{library}', 'A (2001).mp4'),"
            f" ('{other}', '{library}', 'B (2001).mp4');"
            + "".join(f" insert into {table} (media_file_id) values ('{played}'), ('{other}');"
                      for table in ("media_file_container_info", "media_file_probe_task_request",
                                    "subtitle_extraction"))
            + " insert into session_progress (id, media_file_id) values"
              f" (gen_random_uuid(), '{played}'), (gen_random_uuid(), '{other}')")

        program["play_unprobed_file"](None, self.database, library)

        rows = self.database.sql(
            "select media_file_id, count(*) from (select media_file_id from"
            " media_file_container_info union all select media_file_id from"
            " media_file_probe_task_request union all select media_file_id from subtitle_extraction"
            " union all select media_file_id from session_progress) r group by 1 order by 1")
        self.assertEqual(rows, [[other, "4"]])
        self.assertEqual(self.database.value("select count(*) from media_file"), "2")

    def test_should_refuse_the_playback_when_a_row_about_the_file_survives_the_deletion(self):
        library = "44444444-4444-4444-4444-444444444444"
        played = "dddddddd-0000-0000-0000-000000000000"
        self.database.sql(
            "create table kept_reference (media_file_id uuid references media_file (id));"
            " create rule keep_rows as on delete to kept_reference do instead nothing;"
            " insert into media_file (id, library_id, filename) values"
            f" ('{played}', '{library}', 'D (2001).mp4');"
            f" insert into kept_reference (media_file_id) values ('{played}')")
        self.addCleanup(self.database.sql, "drop table kept_reference")

        with self.assertRaisesRegex(RuntimeError, "still has 1 rows"):
            program["play_unprobed_file"](None, self.database, library)

    def test_should_refuse_the_playback_when_scheduled_work_is_left(self):
        library = "33333333-3333-3333-3333-333333333333"
        self.database.sql(
            "insert into media_file (id, library_id, filename) values"
            f" (gen_random_uuid(), '{library}', 'C (2001).mp4');"
            " insert into subtitle_extraction_scheduled_tasks (task_name)"
            " values ('subtitle-extraction')")
        self.addCleanup(self.database.sql, "delete from subtitle_extraction_scheduled_tasks")

        with self.assertRaisesRegex(RuntimeError, "scheduled work"):
            program["play_unprobed_file"](None, self.database, library)


class ScanCheckTests(unittest.TestCase):
    """Scan check"""

    LIBRARY = "22222222-2222-2222-2222-222222222222"
    MOVIES = ["cccccccc-0000-0000-0000-000000000001", "cccccccc-0000-0000-0000-000000000002"]

    @classmethod
    def setUpClass(cls):
        cls.database = start_database(cls)
        cls.database.sql(
            "create table library (id uuid primary key, status text);"
            " create table media_file (id uuid primary key, library_id uuid, status text);"
            " create table base_collectable (id uuid primary key, library_id uuid);"
            " create table item_result (item_id uuid, step text, image_type text, outcome text)")

    def setUp(self):
        self.complete_scan()

    def complete_scan(self):
        self.database.sql(
            "truncate library, media_file, base_collectable, item_result;"
            f" insert into library (id, status) values ('{self.LIBRARY}', 'HEALTHY');"
            + "".join(f" insert into media_file (id, library_id, status) values (gen_random_uuid(),"
                      f" '{self.LIBRARY}', 'MATCHED'); insert into base_collectable (id, library_id)"
                      f" values ('{movie}', '{self.LIBRARY}'); insert into item_result (item_id,"
                      f" step, image_type, outcome) values ('{movie}', 'ARTWORK', 'POSTER',"
                      f" 'SUCCEEDED'), ('{movie}', 'ARTWORK', 'BACKDROP', 'SUCCEEDED');"
                      for movie in self.MOVIES))

    def test_should_refuse_the_scan_when_the_library_is_unhealthy_or_misses_a_file_or_an_image(
            self):
        program["require_complete_scan"](self.database, self.LIBRARY, 2)
        for name, change in [
                ("unhealthy library", "update library set status = 'UNHEALTHY'"),
                ("unmatched file", "update media_file set status = 'UNMATCHED' where id ="
                                   " (select id from media_file limit 1)"),
                ("failed image", "update item_result set outcome = 'FAILED' where image_type ="
                                 f" 'BACKDROP' and item_id = '{self.MOVIES[0]}'")]:
            with self.subTest(name):
                self.complete_scan()
                self.database.sql(change)

                with self.assertRaisesRegex(RuntimeError, "scan"):
                    program["require_complete_scan"](self.database, self.LIBRARY, 2)


SCENARIOS = ["Both instances idle for 600 s", "Scan of a library of 200 movies",
             "Playback of a file the server has never probed"]


def statement(query, calls, queryid=None):
    """A statement's counters. Its queryid is its text unless the test names one."""
    return {"queryid": query if queryid is None else queryid, "calls": calls,
            "total_exec_time": 1.0, "rows": 0, "query": query}


def results(*scan):
    """A complete results file whose scan sent the given statements in 10 s. The other scenarios sent
    none."""
    return {"serverImage": "server", "workerImage": "worker", "scenarios": [
        {"name": name, "windowSeconds": 10.0, "details": {"evictedStatements": 0},
         "loadBefore": {"loadAverage": []}, "loadAfter": {"loadAverage": [], "runningContainers": 0},
         "statements": list(scan) if name == SCENARIOS[1] else []}
        for name in SCENARIOS]}


DUE_WORK = ("SELECT * FROM primary_artwork_scheduled_tasks WHERE picked = $1 AND execution_time <= $2"
            " ORDER BY priority DESC, execution_time ASC FOR UPDATE SKIP LOCKED LIMIT $3")
CLAIM = ("update primary_artwork_scheduled_tasks set picked = $1, picked_by = $2, last_heartbeat ="
         " $3, version = version + $6 where task_name = $4 and task_instance = $5")
LONG = "select " + ", ".join(f"movie.column_{index}" for index in range(40)) + " from movie"


class ReportTests(unittest.TestCase):
    """Reports of results files"""

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name).resolve()

    def write(self, name, content):
        file = self.folder / name
        file.write_text(json.dumps(content))
        return str(file)

    def run_script(self, *arguments):
        return subprocess.run([sys.executable, str(SCRIPT), *arguments], capture_output=True,
                              text=True, timeout=30)

    def report(self, *arguments):
        result = self.run_script(*arguments)
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout

    def test_should_count_claims_apart_from_due_work_checks_when_grouping_scheduler_statements(self):
        output = self.report("--render", self.write("run.json", results(
            statement(DUE_WORK, calls=7), statement(CLAIM, calls=3))))

        self.assertIn("| Scheduler checks | 1 | 7 | 0.70 |", output)
        self.assertIn("| Scheduler claims | 1 | 3 | 0.30 |", output)

    def test_should_list_each_statement_of_either_run_in_full_when_comparing_two_results_files(
            self):
        before = self.write("before.json", results(
            statement("BEGIN", calls=10), statement(LONG, calls=5)))
        after = self.write("after.json", results(
            statement("BEGIN", calls=12), statement(CLAIM, calls=3)))

        output = self.report("--compare", before, after)

        self.assertIn("| 10 | 12 | +2 | 1.00 | 1.20 | Transaction control | `BEGIN` |", output)
        self.assertIn(f"| 5 | 0 | -5 | 0.50 | 0.00 | Other | `{LONG}` |", output)
        self.assertIn(f"| 0 | 3 | +3 | 0.00 | 0.30 | Scheduler claims | `{CLAIM}` |", output)
        self.assertIn("| **Total** | 15 | 15 | 1.50 | 1.50 |", output)

    def test_should_divide_each_run_s_calls_by_its_own_window_when_the_windows_differ(self):
        before = self.write("before.json", results(statement("BEGIN", calls=10)))
        shorter = results(statement("BEGIN", calls=12), statement(CLAIM, calls=3))
        shorter["scenarios"][1]["windowSeconds"] = 4.0
        after = self.write("after.json", shorter)

        output = self.report("--compare", before, after)

        self.assertIn("| **Total** | 10 | 15 | 1.00 | 3.75 |", output)
        self.assertIn("| 10 | 12 | +2 | 1.00 | 3.00 | Transaction control | `BEGIN` |", output)
        self.assertIn(f"| 0 | 3 | +3 | 0.00 | 0.75 | Scheduler claims | `{CLAIM}` |", output)

    def test_should_match_a_statement_by_its_queryid_when_postgresql_kept_its_literals_in_one_run(
            self):
        before = self.write("before.json", results(
            statement("select set_config('streamarr.actor_id', $1, true)", calls=5, queryid=7)))
        after = self.write("after.json", results(
            statement("select set_config($2, $1, $3)", calls=6, queryid=7)))

        output = self.report("--compare", before, after)

        self.assertIn("| 5 | 6 | +1 | 0.50 | 0.60 | Transaction control |"
                      " `select set_config('streamarr.actor_id', $1, true)` |", output)
        self.assertNotIn("set_config($2, $1, $3)", output)

    def test_should_keep_each_queryid_s_change_when_distinct_statements_share_their_text(self):
        # PostgreSQL 19 stores both `select 42` and `select true` as `select $1`.
        literal, boolean = -3688696628780506391, -469008681323511686
        before = self.write("before.json", results(
            statement("select $1", calls=1, queryid=literal),
            statement("select $1", calls=3, queryid=boolean)))
        after = self.write("after.json", results(
            statement("select $1", calls=3, queryid=literal),
            statement("select $1", calls=1, queryid=boolean)))

        output = self.report("--compare", before, after)

        self.assertIn(f"| 1 | 3 | +2 | 0.10 | 0.30 | Other | `select $1` (queryid {literal}) |",
                      output)
        self.assertIn(f"| 3 | 1 | -2 | 0.30 | 0.10 | Other | `select $1` (queryid {boolean}) |",
                      output)

    def test_should_pair_statements_by_text_only_when_one_unpaired_statement_in_each_run_has_it(
            self):
        before = self.write("before.json", results(
            statement("select title from movie", calls=4, queryid=1),
            statement("select $1", calls=1, queryid=3), statement("select $1", calls=2, queryid=4)))
        after = self.write("after.json", results(
            statement("select title from movie", calls=6, queryid=2),
            statement("select $1", calls=5, queryid=5), statement("select $1", calls=7, queryid=6)))

        output = self.report("--compare", before, after)

        self.assertIn("| 4 | 6 | +2 | 0.40 | 0.60 | Other | `select title from movie` |", output)
        for row in ("| 1 | 0 | -1 | 0.10 | 0.00 | Other | `select $1` (queryid 3) |",
                    "| 2 | 0 | -2 | 0.20 | 0.00 | Other | `select $1` (queryid 4) |",
                    "| 0 | 5 | +5 | 0.00 | 0.50 | Other | `select $1` (queryid 5) |",
                    "| 0 | 7 | +7 | 0.00 | 0.70 | Other | `select $1` (queryid 6) |"):
            self.assertIn(row, output)

    def test_should_refuse_the_comparison_when_a_file_misses_a_scenario_or_measured_another_workload(
            self):
        complete = results(statement("BEGIN", calls=10))
        ended_after_idle, ended_after_scan, smaller, evicted = (results() for _ in range(4))
        del ended_after_idle["scenarios"][1:]
        del ended_after_scan["scenarios"][2:]
        smaller["scenarios"][1]["name"] = "Scan of a library of 2 movies"
        evicted["scenarios"][1]["details"]["evictedStatements"] = 12

        for name, before, after, reason in [
                ("after file ended after idle", complete, ended_after_idle,
                 "The after file holds 1 of the 3 scenarios."),
                ("before file ended after the scan", ended_after_scan, complete,
                 "The before file holds 2 of the 3 scenarios."),
                ("another library size", complete, smaller,
                 "The before file measured 'Scan of a library of 200 movies', the after file"
                 " 'Scan of a library of 2 movies'."),
                ("evicted statements", complete, evicted,
                 "PostgreSQL evicted 12 statements during 'Scan of a library of 200 movies' in the"
                 " after file")]:
            with self.subTest(name):
                result = self.run_script("--compare", self.write("before.json", before),
                                         self.write("after.json", after))

                self.assertEqual(result.returncode, 2, result.stdout)
                self.assertIn(reason, result.stderr)
                self.assertEqual(result.stdout, "")


if __name__ == "__main__":
    unittest.main()
