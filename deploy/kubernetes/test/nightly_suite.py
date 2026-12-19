#!/usr/bin/env python3
"""Play through the Istio ingress gateway and check what the nightly Kubernetes suite observes.

The module uses only the standard library, so a client pod can run it from standard input.
"""

import argparse
from dataclasses import dataclass
import http.client
import json
import re
from pathlib import Path
import socket
import sys
import time
from urllib.parse import parse_qs, urljoin, urlsplit
import uuid

LIBRARY_FOLDER = "/media/movies"
FILM = "Nightly Film"
# The players retry a stream request for about 60 seconds (#1211).
RETRY_PERIOD = 60
# A held segment request waits for its segment, so a stream request has no short timeout.
STREAM_REQUEST_TIMEOUT = 120
# The film is HEVC, so a client that declares only H.264 gets an encode.
CAPABILITIES = """{video: [{codecFamily: H264, codecProfiles: [{profile: H264_HIGH, maxLevel: 52}],
    maxBitDepth: 8, maxWidth: 3840, maxHeight: 2160, maxFrameRate: 60, compatibleBases: [SDR],
    dolbyVisionProfiles: [], hdr10Plus: false, hls: true}],
    audio: [{codec: AAC, maxChannels: 2, hls: true}], selectsAudioTrackInDirectPlay: false}"""
ALLOWED_FAILURES = {"connection error", "empty 503"}
TOKEN_PARAMETER = re.compile(r"([?&]t=)[^&\s\"']+")


class Failure(Exception):
    """A check of the suite failed."""


@dataclass(frozen=True)
class Response:
    status: int
    body: bytes


def request(method, url, body=None, headers=None, timeout=30):
    """Send one request. A connection error raises OSError or http.client.HTTPException."""
    parts = urlsplit(url)
    connection = http.client.HTTPConnection(parts.hostname, parts.port, timeout=timeout)
    try:
        target = parts.path + (f"?{parts.query}" if parts.query else "")
        connection.request(method, target, body=body, headers=headers or {})
        response = connection.getresponse()
        return Response(response.status, response.read())
    finally:
        connection.close()


def post_json(url, payload, token=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    response = request("POST", url, json.dumps(payload).encode(), headers)
    if response.status >= 300:
        raise Failure(f"POST {urlsplit(url).path} answered {response.status}: {response.body[:500]!r}")
    return json.loads(response.body) if response.body else {}


def graphql(gateway, token, query, ps=None):
    """Post a GraphQL operation, with ?ps= for a playback request, and return its data."""
    endpoint = f"{gateway}/graphql" + (f"?ps={ps}" if ps else "")
    result = post_json(endpoint, {"query": query}, token)
    if result.get("errors"):
        raise Failure(f"GraphQL errors: {result['errors']}")
    return result["data"]


def wait_for(description, check, timeout, interval=2.0):
    """Wait until check returns a value other than None, within the bound."""
    deadline = time.monotonic() + timeout
    while True:
        value = check()
        if value is not None:
            return value
        if time.monotonic() > deadline:
            raise Failure(f"Timed out after {timeout} s waiting for {description}")
        time.sleep(interval)


def read_json(path):
    return json.loads(Path(path).read_text())


def write_json(path, value):
    Path(path).write_text(json.dumps(value, indent=2) + "\n")


def bootstrap(gateway):
    """Set the server up, add the library and find the film's media file once the scan matched it."""
    tokens = post_json(f"{gateway}/api/auth/setup", {
        "email": "admin@nightly.test", "displayName": "Nightly", "password": uuid.uuid4().hex,
        "householdName": "Nightly", "profileName": "Viewer"})
    profiles = graphql(gateway, tokens["accessToken"], "{ me { selectableProfiles { edges { node { id } } } } }")
    state = {"refreshToken": tokens["refreshToken"],
             "profile": profiles["me"]["selectableProfiles"]["edges"][0]["node"]["id"]}
    token = select_profile(gateway, tokens["accessToken"], state["profile"])
    added = graphql(gateway, token, """mutation { addLibrary(input: {name: "Movies", filepath: "%s",
        type: MOVIE, backend: LOCAL, externalAgentStrategy: TMDB}) {
        library { id } userErrors { __typename ... on MutationError { message } } } }""" % LIBRARY_FOLDER)
    if added["addLibrary"]["userErrors"]:
        raise Failure(f"addLibrary refused: {added['addLibrary']['userErrors']}")
    # Adding a library starts its scan.
    state["library"] = added["addLibrary"]["library"]["id"]
    files = wait_for(f"the scan to add {FILM}", lambda: movie_files(gateway, token, state["library"], FILM), 300)
    state["mediaFile"] = files[0]["id"]
    return state


def select_profile(gateway, token, profile):
    return post_json(f"{gateway}/api/auth/select-profile", {"profileId": profile}, token)["accessToken"]


def profile_token(gateway, state_path):
    """Refresh the session and select its Profile, because an access token lasts only minutes."""
    state = read_json(state_path)
    tokens = post_json(f"{gateway}/api/auth/refresh", {"refreshToken": state["refreshToken"]})
    state["refreshToken"] = tokens.get("refreshToken", state["refreshToken"])
    write_json(state_path, state)
    return select_profile(gateway, tokens["accessToken"], state["profile"]), state


def movie_files(gateway, token, library, title):
    """Return the media files of the library's movie with the title, or None while it has none."""
    data = graphql(gateway, token, """{ library(id: "%s") { items(first: 50) { edges { node {
        ... on Movie { title files { id filename size chapters { title } } } } } } } }""" % library)
    for edge in data["library"]["items"]["edges"] or []:
        if edge["node"].get("title") == title and edge["node"]["files"]:
            return edge["node"]["files"]
    return None


def attribute(line, name):
    marker = f'{name}="'
    start = line.index(marker) + len(marker)
    return line[start:line.index('"', start)]


def multivariant_entries(multivariant):
    """Return the first video variant and the default audio rendition of a multivariant playlist."""
    lines = multivariant.splitlines()
    video = next(lines[number + 1] for number, line in enumerate(lines) if line.startswith("#EXT-X-STREAM-INF"))
    audio = next(attribute(line, "URI") for line in lines
                 if line.startswith("#EXT-X-MEDIA:TYPE=AUDIO") and "DEFAULT=YES" in line)
    return {"video": video, "audio": audio}


def media_playlist_uris(playlist):
    """Return the initialization segment and the media segments of a media playlist."""
    lines = playlist.splitlines()
    initialization = next(attribute(line, "URI") for line in lines if line.startswith("#EXT-X-MAP"))
    return initialization, [line for line in lines if line and not line.startswith("#")]


class Viewer:
    """One playback session's player, kept in a folder so that several commands can share it."""

    def __init__(self, folder):
        self.folder = Path(folder)

    @property
    def details(self):
        return read_json(self.folder / "viewer.json")

    def log(self, resource, outcome, status=None, size=0):
        entry = {"time": time.time(), "resource": resource, "outcome": outcome, "status": status, "bytes": size}
        with (self.folder / "requests.jsonl").open("a") as requests:
            requests.write(json.dumps(entry) + "\n")

    def fetch(self, resource, url):
        """Fetch a stream resource, retrying connection errors and empty 503s as the players do."""
        deadline = time.monotonic() + RETRY_PERIOD
        while True:
            try:
                response = request("GET", url, timeout=STREAM_REQUEST_TIMEOUT)
            except (OSError, http.client.HTTPException):
                self.log(resource, "connection error")
            else:
                outcome = classify(response)
                self.log(resource, outcome, response.status, len(response.body))
                if outcome == "ok":
                    return response.body
                if outcome not in ALLOWED_FAILURES:
                    raise Failure(f"{resource} answered {response.status}: {response.body[:300]!r}")
            if time.monotonic() > deadline:
                raise Failure(f"{resource} failed for longer than {RETRY_PERIOD} s")
            time.sleep(1)

    def start(self, gateway, token, media_file):
        self.folder.mkdir(parents=True, exist_ok=True)
        ps = str(uuid.uuid4())
        created = graphql(gateway, token, """mutation { createPlaybackSession(input: {playbackSessionId: "%s",
            mediaFileId: "%s", capabilities: %s}) {
            playbackSession { currentFormatAttempt { __typename ... on ReadyPlaybackFormatAttempt {
              streamSession { id streamUrl } } } }
            userErrors { __typename ... on MutationError { message } } } }"""
                          % (ps, media_file, CAPABILITIES), ps=ps)["createPlaybackSession"]
        attempt = (created["playbackSession"] or {}).get("currentFormatAttempt", {})
        if created["userErrors"] or attempt.get("__typename") != "ReadyPlaybackFormatAttempt":
            raise Failure(f"createPlaybackSession did not start playback: {created}")
        stream_session = attempt["streamSession"]
        multivariant_url = urljoin(gateway, stream_session["streamUrl"])
        entries = multivariant_entries(self.fetch("multivariant", multivariant_url).decode())
        details = {"ps": ps, "streamSession": stream_session["id"], "streamUrl": multivariant_url}
        for name in ("video", "audio"):
            playlist_url = urljoin(multivariant_url, entries[name])
            initialization, segments = media_playlist_uris(self.fetch(f"{name} playlist", playlist_url).decode())
            details[name] = {"initialization": urljoin(playlist_url, initialization),
                             "segments": [urljoin(playlist_url, segment) for segment in segments]}
            self.fetch(f"{name} initialization", details[name]["initialization"])
        write_json(self.folder / "viewer.json", details)
        return details

    def play(self, pace):
        """Request each media segment in turn, one every pace seconds, until the stop file appears."""
        try:
            self.play_segments(pace)
        except Failure as failure:
            (self.folder / "failure.txt").write_text(str(failure))
            raise

    def play_segments(self, pace):
        details = self.details
        started = time.monotonic()
        for number, _ in enumerate(details["video"]["segments"]):
            if (self.folder / "stop").exists():
                return
            for name in ("video", "audio"):
                self.fetch(f"{name} segment {number}", details[name]["segments"][number])
            write_json(self.folder / "progress.json", {"segment": number})
            time.sleep(max(0.0, started + (number + 1) * pace - time.monotonic()))
        raise Failure("The film ended before the scenario stopped the player")

    def played(self):
        """Return the last segment that the player fetched, or -1. A failed player raises its failure."""
        failure = self.folder / "failure.txt"
        if failure.exists():
            raise Failure(f"The player of {self.folder.name} failed: {failure.read_text()}")
        progress = self.folder / "progress.json"
        return read_json(progress)["segment"] if progress.exists() else -1

    def stop(self, gateway, token):
        ps = self.details["ps"]
        stopped = graphql(gateway, token, 'mutation { destroyPlaybackSession(input: {playbackSessionId: "%s"}) '
                                          '{ playbackSessionId userErrors { __typename } } }' % ps, ps=ps)
        if stopped["destroyPlaybackSession"]["playbackSessionId"] != ps:
            raise Failure(f"destroyPlaybackSession did not end {ps}: {stopped}")

def classify(response):
    if response.status == 200 and response.body:
        return "ok"
    if response.status == 503 and not response.body:
        return "empty 503"
    return "unexpected"


def redact(text):
    """Replace the playback token in every URL of the text, and keep the URL's other parts."""
    return TOKEN_PARAMETER.sub(r"\1REDACTED", text)


def access_log_entries(lines):
    """Read the gateway's JSON access log lines and skip the proxy's other output."""
    entries = []
    for line in lines:
        try:
            entry = json.loads(line)
        except ValueError:
            continue
        if isinstance(entry, dict) and "path" in entry:
            entries.append(entry)
    return entries


def ps_of(path):
    values = parse_qs(urlsplit(path).query).get("ps")
    return values[0] if values else None


def kind_of(path):
    route = urlsplit(path).path
    if route == "/graphql":
        return "graphql"
    return "stream" if route.startswith("/api/stream/") else "other"


def upstreams(entries, ps):
    """Map each request kind with the ps to the upstream hosts that served it."""
    hosts = {}
    for entry in entries:
        if ps_of(entry["path"]) == ps:
            hosts.setdefault(kind_of(entry["path"]), set()).add(entry["upstream_host"])
    return hosts


def same_upstream(entries, ps):
    """Return the one host that served both the stream and the playback GraphQL requests of ps."""
    hosts = upstreams(entries, ps)
    if not hosts.get("graphql") or not hosts.get("stream"):
        raise Failure(f"The access log lacks a GraphQL or a stream request with ps={ps}: {hosts}")
    served = hosts["graphql"] | hosts["stream"]
    if len(served) != 1:
        raise Failure(f"Requests with ps={ps} reached several upstream hosts: {hosts}")
    return served.pop()


def nats_session(host, port, timeout=10):
    """Report whether NATS greets the client and answers its first command."""
    result = {"greeted": False, "session": False}
    try:
        with socket.create_connection((host, port), timeout=timeout) as connection:
            replies = connection.makefile("rb")
            result["greeted"] = replies.readline().startswith(b"INFO ")
            connection.sendall(b'CONNECT {"verbose":false,"pedantic":false}\r\nPING\r\n')
            result["session"] = replies.readline().startswith(b"PONG")
    except OSError:
        pass
    return result


def check_nats_session(result, expect):
    """Fail unless NATS greeted the client and then answered its first command, or refused it, as expected."""
    if not result["greeted"]:
        raise Failure(f"The client did not reach NATS, so the check cannot tell a refusal: {result}")
    if result["session"] != (expect == "session"):
        raise Failure(f"Expected NATS to {'answer' if expect == 'session' else 'refuse'} the first command: {result}")


def parse(arguments):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("bootstrap", "start-viewer", "stop-viewer"):
        command = commands.add_parser(name)
        command.add_argument("--gateway", required=True)
        command.add_argument("--state", required=True)
        if name != "bootstrap":
            command.add_argument("--viewer", required=True)
    command = commands.add_parser("play")
    command.add_argument("--viewer", required=True)
    command.add_argument("--pace", type=float, default=6)
    command = commands.add_parser("wait-played")
    command.add_argument("--viewer", required=True)
    command.add_argument("--segments", type=int, required=True)
    command.add_argument("--timeout", type=int, default=180)
    command = commands.add_parser("same-upstream")
    command.add_argument("--log", required=True)
    command.add_argument("--ps", required=True)
    commands.add_parser("redact", help="copy standard input to standard output without playback tokens")
    command = commands.add_parser("nats-session")
    command.add_argument("host")
    command.add_argument("port", type=int)
    command.add_argument("--expect", choices=("session", "denied"), required=True)
    return parser.parse_args(arguments)


def run(options):
    command = options.command
    if command == "bootstrap":
        write_json(options.state, bootstrap(options.gateway))
    elif command in ("start-viewer", "stop-viewer"):
        token, state = profile_token(options.gateway, options.state)
        viewer = Viewer(options.viewer)
        if command == "start-viewer":
            print(viewer.start(options.gateway, token, state["mediaFile"])["ps"])
        else:
            viewer.stop(options.gateway, token)
    elif command == "play":
        Viewer(options.viewer).play(options.pace)
    elif command == "wait-played":
        viewer = Viewer(options.viewer)
        target = viewer.played() + options.segments
        wait_for(f"{viewer.folder.name} to play segment {target}",
                 lambda: True if viewer.played() >= target else None, options.timeout)
    elif command == "redact":
        for line in sys.stdin:
            sys.stdout.write(redact(line))
    elif command == "same-upstream":
        print(same_upstream(access_log_entries(Path(options.log).read_text().splitlines()), options.ps))
    else:
        result = nats_session(options.host, options.port)
        print(json.dumps(result))
        check_nats_session(result, options.expect)


if __name__ == "__main__":
    try:
        run(parse(sys.argv[1:]))
    except Failure as failure:
        sys.exit(f"FAILED: {failure}")
