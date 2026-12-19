#!/usr/bin/env python3
"""Measure the SQL that two server instances send to PostgreSQL in three scenarios (#1219).

Runs docker-compose.yml with postgres-activity.compose.yml in a new Compose project, resets
pg_stat_statements before each scenario and reads it after. Writes results.md and results.json to
a new output folder. --compare prints every statement of two runs side by side. Uses only the
standard library. See postgres-activity-before-1219.md.
"""

import argparse
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import itertools
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
OVERRIDE = HERE / "postgres-activity.compose.yml"
FIXTURE = ROOT / "src/test/resources/BigBuckBunny_320x180_10s.mp4"
EMAIL = "measure@example.com"
DATABASE = "streamarr"
# The script reads PostgreSQL as this role, so the tables leave out its own statements.
READER = "activity_reader"
SCHEDULER_TABLES = (
    "scheduled_tasks",
    "primary_artwork_scheduled_tasks",
    "background_artwork_scheduled_tasks",
    "library_operation_scheduled_tasks",
    "keyframe_scan_scheduled_tasks",
    "subtitle_extraction_scheduled_tasks",
)
# Plain words keep the filename parser from reading part of a title as a year or release tag.
PREFIXES = ["", "Old", "New", "Far", "Near", "High", "Low", "Deep"]
ADJECTIVES = ["Amber", "Brisk", "Calm", "Dusky", "Eager", "Faint", "Gentle", "Hollow", "Ivory",
              "Jolly", "Keen", "Lunar", "Mellow", "Nimble", "Olive", "Placid", "Quiet", "Rustic",
              "Silver", "Tidal"]
NOUNS = ["Harbor", "Meadow", "Canyon", "Lantern", "Orchard", "Glacier", "Willow", "Summit",
         "Prairie", "Thicket"]
# A client that plays H.264 and AAC, as NightlyComposeTest declares.
CAPABILITIES = {
    "video": [{"codecFamily": "H264", "codecProfiles": [{"profile": "H264_HIGH", "maxLevel": 51}],
               "maxBitDepth": 8, "maxWidth": 1920, "maxHeight": 1080, "maxFrameRate": 60,
               "compatibleBases": ["SDR"], "dolbyVisionProfiles": [], "hdr10Plus": False,
               "hls": True}],
    "audio": [{"codec": "AAC", "maxChannels": 2, "hls": True}],
    "selectsAudioTrackInDirectPlay": False,
}

SCHEDULER_CHECKS = "Scheduler checks"
SCHEDULER_CLAIMS = "Scheduler claims"
HEARTBEATS = "Heartbeats"
MISSED_HEARTBEATS = "Checks for missed heartbeats"
RESULT_CHECKS = "Result checks in waits"
SHARED_READS = "Probe state and stop reads"
PROGRESS_REPORTS = "Progress reports"
TRANSACTION_CONTROL = "Transaction control"
SCHEDULER_OTHER = "Other statements on scheduler tables"
OTHER = "Other"
SOURCES = [SCHEDULER_CHECKS, SCHEDULER_CLAIMS, HEARTBEATS, MISSED_HEARTBEATS, RESULT_CHECKS, SHARED_READS,
           PROGRESS_REPORTS, TRANSACTION_CONTROL, SCHEDULER_OTHER, OTHER]
SCHEDULER_TABLE = re.compile(r"\b(?:%s)\b" % "|".join(SCHEDULER_TABLES))


def readable(query):
    """The statement on one line, without jOOQ's quotes and schema."""
    return re.sub(r"\s+", " ", query.replace('"', "").replace("public.", "")).strip()


def source(query):
    """The source of a statement, judged from its text. Each pattern names the code that runs it."""
    q = readable(query).lower()
    if re.match(r"(begin|commit|rollback|start transaction|set |show |savepoint|release )", q) \
            or q.startswith("select set_config("):
        return TRANSACTION_CONTROL
    if SCHEDULER_TABLE.search(q):
        # BitrateScansWaiting counts the bitrate scans that wait, for a gauge.
        if q.startswith("select count(*) from keyframe_scan_scheduled_tasks"):
            return PROGRESS_REPORTS
        # db-scheduler's lock-and-fetch: the select of due executions, then the claim of each.
        if "for update skip locked" in q or "where picked = $1 and execution_time <= $2" in q:
            return SCHEDULER_CHECKS
        if "set picked = $1, picked_by = $2" in q:
            return SCHEDULER_CLAIMS
        if re.search(r"set last_heartbeat = \$1 where", q):
            return HEARTBEATS
        if "where picked = $1 and last_heartbeat <= $2" in q:
            return MISSED_HEARTBEATS
        return SCHEDULER_OTHER
    # ArtworkProgressReporter's backlog.
    if "min(artwork_request.requested_at)" in q and "group by artwork_request.target_type" in q:
        return PROGRESS_REPORTS
    # findProbeStates: ProbeRuns' wait, the playback probe wait, and each probe request.
    if "left outer join media_file_probe_task_request" in q and "media_file.id = any" in q:
        return SHARED_READS
    # ArtworkRunWaiter: countPrimaryImagesAwaitingResultForLibraryOperation.
    if q.startswith("select coalesce(sum(greatest((artwork_request.image_count") \
            and "artwork_request.library_operation_id =" in q:
        return RESULT_CHECKS
    # ArtworkRunWaiter: the two reads of findCompletionEvidence.
    if q.startswith("select artwork_request.target_id, artwork_request.target_type, "
                    "artwork_request.generation"):
        return RESULT_CHECKS
    if " from item_result where (item_result.item_id in (" in q and "item_result.step =" in q:
        return RESULT_CHECKS
    # hasStoredStop: ProbeRuns' wait, and each file of the walk and each movie's credits.
    if q.startswith("select exists (select") and " from library_operation where" in q \
            and "library_operation.stop_requested" in q:
        return SHARED_READS
    return OTHER


class Compose:
    def __init__(self, project, environment):
        self.project = project
        self.environment = environment

    def run(self, *arguments, check=True):
        command = ["docker", "compose", "--project-name", self.project, "--file", "docker-compose.yml",
                   "--file", str(OVERRIDE), "--env-file", "worker-image.env", *arguments]
        result = subprocess.run(command, cwd=ROOT, env=self.environment, capture_output=True,
                                text=True)
        if check and result.returncode != 0:
            raise RuntimeError(f"{' '.join(arguments[:2])} failed in Compose project"
                               f" {self.project}: {result.stderr[-2000:]}")
        return result.stdout

    def psql(self, statement, role=READER):
        return self.run("exec", "-T", "postgres", "psql", "-U", role, "-d", DATABASE,
                        "-v", "ON_ERROR_STOP=1", "-AtqF", "\t", "-c", statement)

    def sql(self, statement, role=READER):
        """The rows of a statement, each a list of strings."""
        return [line.split("\t") for line in self.psql(statement, role).splitlines() if line]

    def value(self, statement):
        rows = self.sql(statement)
        return rows[0][0] if rows else ""


class FakeTmdb(BaseHTTPRequestHandler):
    """Matches every searched title, with a poster and a backdrop that it also serves."""

    titles = []
    image = b""
    lock = threading.Lock()

    def do_GET(self):
        path, _, query = self.path.partition("?")
        if path.startswith("/images/"):
            return self.answer(200, FakeTmdb.image, "image/jpeg")
        if path.endswith("/search/movie"):
            parameters = urllib.parse.parse_qs(query)
            title = parameters.get("query", [""])[0]
            year = parameters.get("year", parameters.get("primary_release_year", ["2001"]))[0]
            movie = dict(self.movie(title), release_date=f"{year}-01-01")
            return self.json({"page": 1, "results": [movie], "total_results": 1, "total_pages": 1})
        found = re.fullmatch(r".*/movie/(\d+)", path)
        if found and 0 < int(found.group(1)) <= len(FakeTmdb.titles):
            title = FakeTmdb.titles[int(found.group(1)) - 1]
            return self.json(dict(self.movie(title), overview="A feature in a large library.",
                                  runtime=100, poster_path="/poster.jpg",
                                  backdrop_path="/backdrop.jpg", genres=[],
                                  production_companies=[], release_dates={"results": []},
                                  credits={"id": int(found.group(1)), "cast": [], "crew": []}))
        return self.json({"status_code": 34}, 404)

    @staticmethod
    def movie(title):
        with FakeTmdb.lock:
            if title not in FakeTmdb.titles:
                FakeTmdb.titles.append(title)
            movie_id = FakeTmdb.titles.index(title) + 1
        return {"id": movie_id, "title": title, "original_title": title,
                "release_date": "2001-01-01", "popularity": 10.0, "vote_count": 100,
                "vote_average": 6.0}

    def json(self, body, status=200):
        self.answer(status, json.dumps(body).encode(), "application/json")

    def answer(self, status, body, content_type):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, format, *args):
        pass


class Client:
    """Calls one server instance the way the web client does."""

    def __init__(self, port):
        self.base = f"http://localhost:{port}"
        self.bearer = None

    def request(self, path, body=None, timeout=30):
        """The status and body of a request to a path or to an absolute URL."""
        headers = {"Content-Type": "application/json"}
        if self.bearer:
            headers["Authorization"] = f"Bearer {self.bearer}"
        data = json.dumps(body).encode() if body is not None else None
        url = path if path.startswith("http") else self.base + path
        request = urllib.request.Request(url, data=data, headers=headers)
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.status, response.read()

    def can_play(self):
        try:
            return self.request("/actuator/health/transcoding", timeout=5)[0] == 200
        except (OSError, urllib.error.HTTPError):
            return False

    def post(self, path, body):
        return json.loads(self.request(path, body)[1])

    def graphql(self, document, variables=None, ps=None):
        path = "/graphql" + (f"?ps={ps}" if ps else "")
        result = self.post(path, {"query": document, "variables": variables or {}})
        if result.get("errors"):
            raise RuntimeError(f"GraphQL errors: {result['errors']}")
        return result["data"]


def wait_for(description, check, timeout, interval=1.0):
    deadline = time.monotonic() + timeout
    while True:
        value = check()
        if value:
            return value
        if time.monotonic() > deadline:
            raise TimeoutError(f"Timed out after {timeout} s waiting for {description}")
        time.sleep(interval)


def titles(count):
    words = itertools.product(PREFIXES, ADJECTIVES, NOUNS)
    return [" ".join(filter(None, title)) for title in itertools.islice(words, count)]


def set_up_server_admin(client):
    """Completes the server's first-run setup and returns the ServerAdmin's password."""
    password = uuid.uuid4().hex
    client.post("/api/auth/setup", {
        "email": EMAIL, "displayName": "Measure", "password": password,
        "householdName": "Measure", "profileName": "Measure", "cookieMode": False})
    return password


def sign_in(client, password):
    """Signs the ServerAdmin in and selects the Profile. An access token lasts 10 minutes."""
    client.bearer = None
    client.bearer = client.post("/api/auth/login", {"email": EMAIL, "password": password})[
        "accessToken"]
    profiles = client.graphql("query { me { selectableProfiles(first: 1) { edges { node { id } } } } }")
    profile = profiles["me"]["selectableProfiles"]["edges"][0]["node"]["id"]
    client.bearer = client.post("/api/auth/select-profile", {"profileId": profile})["accessToken"]


def image_of(compose, service):
    """The image that a service runs: its name and its ID."""
    container = compose.run("ps", "-q", service).strip()
    inspected = subprocess.run(["docker", "inspect", "--format", "{{.Config.Image}} {{.Image}}",
                                container], capture_output=True, text=True)
    if not container or inspected.returncode != 0 or not inspected.stdout.strip():
        raise RuntimeError(f"Cannot read the image of {service}'s container '{container}':"
                           f" {inspected.stderr.strip()}")
    return inspected.stdout.strip()


def host_load():
    containers = subprocess.run(["docker", "ps", "-q"], capture_output=True, text=True).stdout
    return {"loadAverage": [round(load, 2) for load in os.getloadavg()],
            "runningContainers": len(containers.split())}


def snapshot(compose):
    """Every statement's counters but the script's own, and PostgreSQL's seconds since the reset."""
    return json.loads(compose.psql(
        "select json_build_object('seconds', extract(epoch from clock_timestamp() - stats_reset),"
        " 'evicted', dealloc, 'statements', (select coalesce(json_agg(s), '[]') from (select"
        " queryid, calls, total_exec_time, rows, query from pg_stat_statements where dbid = (select"
        " oid from pg_database where datname = current_database())"
        f" and userid <> '{READER}'::regrole) s)) from pg_stat_statements_info"))


def measure(compose, name, scenario):
    """Runs the scenario between a reset and a read of pg_stat_statements. The window is the time
    between them, so it holds every counted statement, even one sent while a command starts."""
    print(f"Measuring: {name}", flush=True)
    load_before = host_load()
    compose.sql("select pg_stat_statements_reset()")
    details = scenario() or {}
    counters = snapshot(compose)
    details["evictedStatements"] = counters["evicted"]
    statements = counters["statements"]
    for statement in statements:
        statement["source"] = source(statement["query"])
    return {"name": name, "windowSeconds": float(counters["seconds"]), "details": details,
            "loadBefore": load_before, "loadAfter": host_load(),
            "statements": sorted(statements, key=lambda s: -s["calls"])}


def scan(client, compose, folder):
    added = client.graphql(
        """mutation ($input: AddLibraryInput!) {
             addLibrary(input: $input) { library { id } userErrors { __typename } } }""",
        {"input": {"name": "Movies", "filepath": folder, "type": "MOVIE", "backend": "LOCAL",
                   "externalAgentStrategy": "TMDB"}})["addLibrary"]
    if added["userErrors"]:
        raise RuntimeError(f"addLibrary refused: {added['userErrors']}")
    library = added["library"]["id"]
    # The operation's end sets the scan's completion together with the library status.
    wait_for("the scan to end", lambda: compose.value(
        f"select 1 from library where id = '{library}' and scan_completed_on is not null"), 3600)
    seconds = compose.value(
        "select extract(epoch from scan_completed_on - scan_started_on) from library"
        f" where id = '{library}'")
    return {"library": library, "scanSeconds": round(float(seconds), 1)}


def require_complete_scan(compose, library, movies):
    """Stops the run unless the scan left the library healthy, matched every file and saved each
    movie's poster and backdrop, as LargeMovieLibraryScanIT requires. A failed scan sends less SQL."""
    found = compose.sql(
        "select status, (select count(*) from media_file where library_id = library.id and status ="
        " 'MATCHED'), (select count(*) from item_result join base_collectable on base_collectable.id"
        " = item_result.item_id where base_collectable.library_id = library.id and step = 'ARTWORK'"
        " and outcome = 'SUCCEEDED' and image_type in ('POSTER', 'BACKDROP')) from library"
        f" where id = '{library}'")
    expected = [["HEALTHY", str(movies), str(2 * movies)]]
    if found != expected:
        raise RuntimeError(f"The scan left status, matched files and saved images {found},"
                           f" not {expected}")


def scheduled_executions(compose):
    counts = " + ".join(f"(select count(*) from {table})" for table in SCHEDULER_TABLES)
    return int(compose.value(f"select {counts}"))


def play_unprobed_file(client, compose, library):
    """Deletes every row that refers to one file, such as its probe result, its probe request and
    its subtitle extraction, so playback finds no work that an earlier probe did. Then plays the
    file."""
    media_file = compose.value(
        f"select id from media_file where library_id = '{library}' order by filename limit 1")
    references = compose.sql(
        "select conrelid::regclass, attname from pg_constraint join pg_attribute on attrelid ="
        " conrelid and attnum = conkey[1] where confrelid = 'media_file'::regclass and contype = 'f'")
    compose.sql("; ".join(f"delete from {table} where {column} = '{media_file}'"
                          for table, column in references))
    left = compose.value("select " + " + ".join(
        f"(select count(*) from {table} where {column} = '{media_file}')"
        for table, column in references))
    if left != "0" or scheduled_executions(compose):
        raise RuntimeError(f"Media file {media_file} still has {left} rows or scheduled work")
    playback = str(uuid.uuid4())
    timings = {"mediaFile": media_file, "playbackSession": playback}

    def scenario():
        began = time.monotonic()
        session = client.graphql(
            """mutation ($input: CreatePlaybackSessionInput!) {
                 createPlaybackSession(input: $input) {
                   playbackSession { currentFormatAttempt {
                     ... on ReadyPlaybackFormatAttempt { streamSession { streamUrl } } } }
                   userErrors { __typename } } }""",
            {"input": {"playbackSessionId": playback, "mediaFileId": media_file,
                       "capabilities": CAPABILITIES}}, ps=playback)["createPlaybackSession"]
        if session["userErrors"]:
            raise RuntimeError(f"createPlaybackSession refused: {session['userErrors']}")
        timings["sessionSeconds"] = round(time.monotonic() - began, 2)
        stream = session["playbackSession"]["currentFormatAttempt"]["streamSession"]["streamUrl"]
        timings["firstSegmentBytes"] = len(first_segment(client, stream))
        timings["firstSegmentSeconds"] = round(time.monotonic() - began, 2)
        return timings

    return scenario


def first_segment(client, stream_url):
    """The first media segment of the first variant, as an HLS player requests it."""
    def text(url):
        return client.request(url)[1].decode()

    multivariant = urllib.parse.urljoin(client.base, stream_url)
    lines = text(multivariant).splitlines()
    variant = urllib.parse.urljoin(multivariant, lines[next(
        index for index, line in enumerate(lines) if line.startswith("#EXT-X-STREAM-INF")) + 1])
    segment = next(line for line in text(variant).splitlines() if line and not line.startswith("#"))
    url = urllib.parse.urljoin(variant, segment)
    return wait_for("the first media segment", lambda: segment_or_none(client, url), 120, 0.5)


def segment_or_none(client, url):
    try:
        status, body = client.request(url, timeout=60)
        return body if status == 200 and body[4:8] == b"moof" else None
    except (OSError, urllib.error.HTTPError):
        return None


def markdown(results):
    """Each group's calls, every statement outside Other and Transaction control, and the ten most
    frequent statements inside them."""
    lines = [f"Server image: `{results['serverImage']}`. Worker image:"
             f" `{results['workerImage']}`.", ""]
    for scenario in results["scenarios"]:
        window = scenario["windowSeconds"]
        statements = scenario["statements"]
        for statement in statements:
            statement["source"] = source(statement["query"])
        details = ", ".join(f"{key} {value}" for key, value in scenario["details"].items())
        lines += [f"### {scenario['name']}", "", f"Window: {window:.2f} s. {details}.",
                  f"Host load average (1, 5, 15 min) before: {scenario['loadBefore']['loadAverage']},"
                  f" after: {scenario['loadAfter']['loadAverage']}. Running containers:"
                  f" {scenario['loadAfter']['runningContainers']}.", "",
                  "| Source | Distinct statements | Calls | Calls per second |", "| --- | ---: | ---: | ---: |"]
        for name in SOURCES:
            group = [s for s in statements if s["source"] == name]
            calls = sum(s["calls"] for s in group)
            lines.append(f"| {name} | {len(group)} | {calls} | {calls / window:.2f} |")
        total = sum(s["calls"] for s in statements)
        lines += [f"| **Total** | {len(statements)} | {total} | {total / window:.2f} |", "",
                  "| Calls per second | Calls | Source | Statement |", "| ---: | ---: | --- | --- |"]
        unnamed = (TRANSACTION_CONTROL, OTHER)
        named = sorted((s for s in statements if s["source"] not in unnamed),
                       key=lambda s: (SOURCES.index(s["source"]), -s["calls"]))
        rest = sorted((s for s in statements if s["source"] in unnamed), key=lambda s: -s["calls"])
        for statement in named + rest[:10]:
            text = readable(statement["query"])
            text = (text[:157] + "...") if len(text) > 160 else text
            lines.append(f"| {statement['calls'] / window:.2f} | {statement['calls']} |"
                         f" {statement['source']} | `{text.replace('|', '¦')}` |")
        lines.append("")
    return "\n".join(lines)


def calls_by_queryid(scenario):
    """Each queryid's text and calls."""
    statements = {}
    for statement in scenario["statements"]:
        text, calls = statements.get(statement["queryid"], (readable(statement["query"]), 0))
        statements[statement["queryid"]] = text, calls + statement["calls"]
    return statements


def statement_rows(old, new):
    """The text, queryids and calls before and after of each statement of two runs of a scenario.
    Pairs statements by queryid, since PostgreSQL keeps the literals of a statement prepared before
    the reset and gives distinct statements one text, such as `select $1`. Then pairs the rest by a
    text that only one of them in each run has."""
    before, after = calls_by_queryid(old), calls_by_queryid(new)
    rows = []
    for queryid in before.keys() & after.keys():
        (text, calls), (_, calls_after) = before.pop(queryid), after.pop(queryid)
        rows.append((text, [queryid], calls, calls_after))
    counts = [Counter(text for text, _ in run.values()) for run in (before, after)]
    queryid_after = {text: queryid for queryid, (text, _) in after.items()}
    for queryid, (text, calls) in list(before.items()):
        if counts[0][text] == counts[1][text] == 1:
            del before[queryid]
            rows.append((text, [queryid, queryid_after[text]], calls,
                         after.pop(queryid_after[text])[1]))
    return (rows + [(text, [queryid], calls, 0) for queryid, (text, calls) in before.items()]
            + [(text, [queryid], 0, calls) for queryid, (text, calls) in after.items()])


def comparison_problems(before, after):
    """Why two results files do not measure the same work: a run that stopped early, another idle
    time or library size, or statements that PostgreSQL evicted with their calls."""
    problems = []
    for label, results in (("before", before), ("after", after)):
        if len(results["scenarios"]) != 3:
            problems.append(f"The {label} file holds {len(results['scenarios'])} of the 3 scenarios.")
        for scenario in results["scenarios"]:
            evicted = scenario["details"].get("evictedStatements", "an unknown number of")
            if evicted != 0:
                problems.append(f"PostgreSQL evicted {evicted} statements during"
                                f" '{scenario['name']}' in the {label} file.")
    problems += [f"The before file measured '{old['name']}', the after file '{new['name']}'."
                 for old, new in zip(before["scenarios"], after["scenarios"])
                 if old["name"] != new["name"]]
    return problems


def comparison(before, after):
    """Each scenario's groups, and every statement of either run in full with its calls and rates in
    both."""
    lines = [f"Before: server `{before['serverImage']}`, worker `{before['workerImage']}`.",
             f"After: server `{after['serverImage']}`, worker `{after['workerImage']}`.", ""]
    for old, new in zip(before["scenarios"], after["scenarios"]):
        rows = statement_rows(old, new)
        windows = [old["windowSeconds"], new["windowSeconds"]]
        lines += [f"### {' / '.join(dict.fromkeys([old['name'], new['name']]))}", "",
                  f"Window: {windows[0]:.2f} s before, {windows[1]:.2f} s after.", "",
                  "| Source | Calls before | Calls after | Per second before | Per second after |",
                  "| --- | ---: | ---: | ---: | ---: |"]
        for name in SOURCES + ["**Total**"]:
            group = [row for row in rows if name == "**Total**" or source(row[0]) == name]
            counts = [sum(row[2] for row in group), sum(row[3] for row in group)]
            lines.append(f"| {name} | {counts[0]} | {counts[1]} | {counts[0] / windows[0]:.2f} |"
                         f" {counts[1] / windows[1]:.2f} |")
        lines += ["", "| Calls before | Calls after | Change | Per second before | Per second after"
                  " | Source | Statement |", "| ---: | ---: | ---: | ---: | ---: | --- | --- |"]
        shared = Counter(row[0] for row in rows)
        for text, queryids, *counts in sorted(rows, key=lambda row: (
                SOURCES.index(source(row[0])), -max(row[2:]), row[0], str(row[1]))):
            label = f" (queryid {', '.join(map(str, queryids))})" if shared[text] > 1 else ""
            lines.append(f"| {counts[0]} | {counts[1]} | {counts[1] - counts[0]:+d} |"
                         f" {counts[0] / windows[0]:.2f} | {counts[1] / windows[1]:.2f} |"
                         f" {source(text)} | `{text.replace('|', '¦')}`{label} |")
        lines.append("")
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--movies", type=int, default=200, help="movies in the scanned library")
    parser.add_argument("--idle-seconds", type=int, default=600)
    parser.add_argument("--output", type=Path, default=ROOT / "target/postgres-activity")
    parser.add_argument("--render", type=Path, metavar="RESULTS_JSON",
                        help="group and print the statements of an earlier run instead")
    parser.add_argument("--compare", type=Path, nargs=2, metavar=("BEFORE_JSON", "AFTER_JSON"),
                        help="print every statement's calls in two earlier runs instead")
    arguments = parser.parse_args()
    arguments.output = arguments.output.resolve()
    if arguments.render:
        print(markdown(json.loads(arguments.render.read_text())))
        return
    if arguments.compare:
        before, after = (json.loads(path.read_text()) for path in arguments.compare)
        problems = comparison_problems(before, after)
        if problems:
            parser.error("cannot compare the two runs. " + " ".join(problems))
        print(comparison(before, after))
        return
    movies = titles(arguments.movies)
    if len(movies) < arguments.movies:
        parser.error(f"--movies allows at most {len(movies)}")

    try:
        arguments.output.mkdir(parents=True)
    except FileExistsError:
        parser.error(f"{arguments.output} exists. Name a new folder with --output.")
    media = arguments.output / "media"
    (media / "movies").mkdir(parents=True)
    for title in movies:
        shutil.copyfile(FIXTURE, media / "movies" / f"{title} (2001).mp4")

    tmdb = ThreadingHTTPServer(("0.0.0.0", 0), FakeTmdb)
    threading.Thread(target=tmdb.serve_forever, daemon=True).start()
    ports = [os.environ.get("STREAMARR_MEASURE_PORT", "18080"),
             os.environ.get("STREAMARR_MEASURE_PORT_2", "18081")]
    # The shell's own settings could point Compose at an installation's data, another worker or
    # an installation's token keys.
    environment = {key: value for key, value in os.environ.items() if not key.startswith(
        ("STREAMARR_", "POSTGRES_", "TMDB_", "COMPOSE_", "AUTH_TOKEN_"))}
    if "STREAMARR_SERVER_IMAGE" in os.environ:
        environment["STREAMARR_SERVER_IMAGE"] = os.environ["STREAMARR_SERVER_IMAGE"]
    compose = Compose(f"streamarr-pg-activity-{uuid.uuid4().hex[:8]}", dict(
        environment, POSTGRES_USER=DATABASE, POSTGRES_PASSWORD="measure", POSTGRES_DB=DATABASE,
        STREAMARR_MEDIA_PATH=str(media), STREAMARR_FAKE_TMDB_PORT=str(tmdb.server_port),
        STREAMARR_MEASURE_PORT=ports[0], STREAMARR_MEASURE_PORT_2=ports[1]))
    clients = [Client(port) for port in ports]
    print(f"Compose project: {compose.project}", flush=True)
    try:
        compose.run("up", "--detach")
        for client in clients:
            wait_for(f"{client.base} to hold a worker session", client.can_play, 600, 2)
        compose.run("exec", "-T", "transcode-worker", "/cnb/lifecycle/launcher", "ffmpeg", "-v",
                    "error", "-i", f"/media/movies/{movies[0]} (2001).mp4", "-frames:v", "1",
                    "-vf", "scale=600:900", "-y", "/tmp/poster.jpg")
        compose.run("cp", "transcode-worker:/tmp/poster.jpg", str(arguments.output / "poster.jpg"))
        FakeTmdb.image = (arguments.output / "poster.jpg").read_bytes()
        compose.sql("create extension pg_stat_statements;"
                    f" create role {READER} login superuser", role=DATABASE)
        password = set_up_server_admin(clients[0])
        results = {"serverImage": image_of(compose, "streamarr-server"),
                   "workerImage": image_of(compose, "transcode-worker"), "scenarios": []}

        def record(scenario):
            results["scenarios"].append(scenario)
            (arguments.output / "results.md").write_text(markdown(results))
            (arguments.output / "results.json").write_text(json.dumps(results, indent=2) + "\n")

        record(measure(compose, f"Both instances idle for {arguments.idle_seconds} s",
                       lambda: time.sleep(arguments.idle_seconds)))
        sign_in(clients[0], password)
        scanned = measure(compose, f"Scan of a library of {arguments.movies} movies",
                          lambda: scan(clients[0], compose, "/media/movies"))
        began = time.monotonic()
        wait_for("the scheduled work after the scan", lambda: scheduled_executions(compose) == 0,
                 1800, 2)
        scanned["details"]["backgroundWorkAfterScanSeconds"] = round(time.monotonic() - began)
        require_complete_scan(compose, scanned["details"]["library"], arguments.movies)
        record(scanned)
        sign_in(clients[0], password)
        record(measure(compose, "Playback of a file the server has never probed",
                       play_unprobed_file(clients[0], compose, scanned["details"]["library"])))
        print(f"Wrote {arguments.output / 'results.md'} and results.json")
    finally:
        try:
            (arguments.output / "compose.log").write_text(
                compose.run("logs", "--no-color", "--timestamps", check=False))
        finally:
            tmdb.shutdown()
            compose.run("down", "--volumes", "--remove-orphans")


if __name__ == "__main__":
    main()
