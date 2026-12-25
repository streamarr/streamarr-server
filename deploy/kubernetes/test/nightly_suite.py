#!/usr/bin/env python3
"""Play through the Istio ingress gateway and check what the nightly Kubernetes suite observes.

The module uses only the standard library, so a client pod can run it from standard input.
"""

import argparse
import base64
from dataclasses import dataclass
import http.client
import itertools
import json
import os
import re
from pathlib import Path
import select
import socket
import ssl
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
SIGNED_JWT = re.compile(r"eyJ[\w-]+\.[\w-]+\.[\w-]+")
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
    transport = http.client.HTTPSConnection if parts.scheme == "https" else http.client.HTTPConnection
    connection = transport(parts.hostname, parts.port, timeout=timeout)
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


def first_chapter(files):
    """Return the title of the first chapter of the first media file, or None."""
    chapters = files[0]["chapters"] if files else []
    return chapters[0]["title"] if chapters else None


def attribute(line, name):
    marker = f'{name}="'
    start = line.index(marker) + len(marker)
    return line[start:line.index('"', start)]


def multivariant_entries(multivariant):
    """Return the first video variant, the default audio rendition and the audio renditions' names, default first."""
    lines = multivariant.splitlines()
    video = next(lines[number + 1] for number, line in enumerate(lines) if line.startswith("#EXT-X-STREAM-INF"))
    audio = sorted((line for line in lines if line.startswith("#EXT-X-MEDIA:TYPE=AUDIO")),
                   key=lambda line: "DEFAULT=YES" not in line)
    return {"video": video, "audio": attribute(audio[0], "URI"),
            "audioNames": [attribute(line, "NAME") for line in audio]}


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

    def start(self, gateway, token, media_file, ps=None):
        self.folder.mkdir(parents=True, exist_ok=True)
        ps = ps or str(uuid.uuid4())
        created = graphql(gateway, token, """mutation { createPlaybackSession(input: {playbackSessionId: "%s",
            mediaFileId: "%s", networkRoute: INTERNET, capabilities: %s}) {
            playbackSession { currentFormatAttempt { __typename ... on ReadyPlaybackFormatAttempt {
              streamSession { id streamUrl subtitleTracks { position } } } } }
            userErrors { __typename ... on MutationError { message } } } }"""
                          % (ps, media_file, CAPABILITIES), ps=ps)["createPlaybackSession"]
        attempt = (created["playbackSession"] or {}).get("currentFormatAttempt", {})
        if created["userErrors"] or attempt.get("__typename") != "ReadyPlaybackFormatAttempt":
            raise Failure(f"createPlaybackSession did not start playback: {created}")
        stream_session = attempt["streamSession"]
        multivariant_url = urljoin(gateway, stream_session["streamUrl"])
        entries = multivariant_entries(self.fetch("multivariant", multivariant_url).decode())
        details = {"ps": ps, "streamSession": stream_session["id"], "streamUrl": multivariant_url,
                   "audioNames": entries["audioNames"],
                   "subtitles": [track["position"] for track in stream_session["subtitleTracks"]]}
        for name in ("video", "audio"):
            playlist_url = urljoin(multivariant_url, entries[name])
            initialization, segments = media_playlist_uris(self.fetch(f"{name} playlist", playlist_url).decode())
            details[name] = {"initialization": urljoin(playlist_url, initialization),
                             "segments": [urljoin(playlist_url, segment) for segment in segments]}
            original = self.fetch(f"{name} initialization", details[name]["initialization"])
            (self.folder / f"{name}-initialization.mp4").write_bytes(original)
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

    def check(self):
        """Fail unless only allowed failures occurred and each initialization segment is the original."""
        self.played()
        problems = unexpected_outcomes((self.folder / "requests.jsonl").read_text().splitlines())
        for name in ("video", "audio"):
            current = self.fetch(f"{name} initialization again", self.details[name]["initialization"])
            if current != (self.folder / f"{name}-initialization.mp4").read_bytes():
                problems.append(f"the {name} initialization segment differs from the original")
        if problems:
            raise Failure("; ".join(problems))
        return outcome_counts((self.folder / "requests.jsonl").read_text().splitlines())

    def stop(self, gateway, token):
        ps = self.details["ps"]
        stopped = graphql(gateway, token, 'mutation { destroyPlaybackSession(input: {playbackSessionId: "%s"}) '
                                          '{ playbackSessionId userErrors { __typename } } }' % ps, ps=ps)
        if stopped["destroyPlaybackSession"]["playbackSessionId"] != ps:
            raise Failure(f"destroyPlaybackSession did not end {ps}: {stopped}")

    def control(self, gateway, token, subscription_ps):
        """Switch tracks, report the timeline and follow the changes on a subscription routed by subscription_ps."""
        details = self.details
        ps, stream_session = details["ps"], details["streamSession"]
        position = (self.played() + 1) * 6
        with WebSocket(f"{gateway}/graphql?ps={subscription_ps}", token) as subscription:
            subscription.subscribe("""subscription { playbackSessionChanged(playbackSessionId: "%s") {
                audioSelection { renditionName } } }""" % ps)
            self.follow_audio_switches(gateway, token, subscription, position)
        switched = graphql(gateway, token, """mutation { switchPlaybackSubtitleTrack(input: {
            playbackSessionId: "%s", streamSessionId: "%s", subtitleTrackPosition: %d, positionSeconds: %d}) {
            playbackSession { currentFormatAttempt { ... on ReadyPlaybackFormatAttempt { streamSession { id } } } }
            userErrors { __typename ... on MutationError { message } } } }"""
                           % (ps, stream_session, details["subtitles"][0], position), ps=ps)
        # The stream session already serves the text track, so the switch keeps it.
        expect_switched("switchPlaybackSubtitleTrack", switched["switchPlaybackSubtitleTrack"],
                        lambda session: current_stream_session(session) == stream_session)
        for state in ("PLAYING", "PAUSED"):
            reported = graphql(gateway, token, 'mutation { reportStreamSessionTimeline(sessionId: "%s", '
                                               'positionSeconds: %d, state: %s) }' % (stream_session, position, state),
                               ps=ps)
            if reported["reportStreamSessionTimeline"] is not True:
                raise Failure(f"reportStreamSessionTimeline answered {reported}")
        wait_for(f"activeStreams to show the playback session paused at {position} s",
                 lambda: True if shows_timeline(active_stream(gateway, token, ps), position, "PAUSED") else None, 30)
        self.stop(gateway, token)
        remaining = graphql(gateway, token, '{ playbackSession(id: "%s") { id } }' % ps, ps=ps)["playbackSession"]
        if remaining is not None:
            raise Failure(f"playbackSession still returns the session after destroyPlaybackSession: {remaining}")

    def follow_audio_switches(self, gateway, token, subscription, position):
        """Switch between the audio renditions until the subscription delivers the latest switch.

        The protocol doesn't acknowledge a subscribe, so a switch before the operation registers goes unseen.
        """
        details = self.details
        deadline = time.monotonic() + 60
        for rendition in itertools.cycle(details["audioNames"][1:] + details["audioNames"][:1]):
            switched = graphql(gateway, token, """mutation { switchPlaybackAudioTrack(input: {
                playbackSessionId: "%s", streamSessionId: "%s", selection: {renditionName: "%s"},
                positionSeconds: %d}) { playbackSession { audioSelection { renditionName } }
                userErrors { __typename ... on MutationError { message } } } }"""
                               % (details["ps"], details["streamSession"], rendition, position),
                               ps=details["ps"])["switchPlaybackAudioTrack"]
            expect_switched("switchPlaybackAudioTrack", switched,
                            lambda session: session["audioSelection"]["renditionName"] == rendition)
            changes = subscription.changes(min(deadline, time.monotonic() + 3))
            if any(change["audioSelection"]["renditionName"] == rendition for change in changes):
                return
            if time.monotonic() > deadline:
                raise Failure("The playback subscription on another server instance delivered no audio switch "
                              "within 60 s. That delivery needs the playback subject of #1258.")


def current_stream_session(playback_session):
    """Return the ID of the stream session that the playback session's ready format attempt plays, or None."""
    attempt = playback_session.get("currentFormatAttempt") or {}
    return (attempt.get("streamSession") or {}).get("id")


def shows_timeline(stream, position, state):
    """Tell whether the active stream shows the reported position and state."""
    return stream is not None and stream["positionSeconds"] == position and stream["state"] == state


def expect_switched(mutation, payload, check):
    if payload["userErrors"] or not payload["playbackSession"] or not check(payload["playbackSession"]):
        raise Failure(f"{mutation} did not switch: {payload}")


class WebSocket:
    """A graphql-transport-ws client socket that sends the access token on the opening handshake."""

    def __init__(self, url, token, timeout=30):
        parts = urlsplit(url)
        self.buffer = bytearray()
        self.connection = socket.create_connection((parts.hostname, parts.port), timeout=timeout)
        if parts.scheme == "https":
            self.connection = ssl.create_default_context().wrap_socket(self.connection, server_hostname=parts.hostname)
        key = base64.b64encode(os.urandom(16)).decode()
        target = parts.path + (f"?{parts.query}" if parts.query else "")
        self.connection.sendall((f"GET {target} HTTP/1.1\r\nHost: {parts.netloc}\r\nUpgrade: websocket\r\n"
                                 f"Connection: Upgrade\r\nSec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n"
                                 f"Sec-WebSocket-Protocol: graphql-transport-ws\r\n"
                                 f"Authorization: Bearer {token}\r\n\r\n").encode())
        deadline = time.monotonic() + timeout
        while b"\r\n\r\n" not in self.buffer:
            if not self.fill(deadline):
                raise Failure(f"The WebSocket handshake got no answer within {timeout} s")
        head, _, rest = bytes(self.buffer).partition(b"\r\n\r\n")
        self.buffer = bytearray(rest)
        if b" 101 " not in head.split(b"\r\n", 1)[0]:
            raise Failure(f"The WebSocket handshake answered {head[:200]!r}")
        self.send({"type": "connection_init"})
        if (self.receive(deadline) or {}).get("type") != "connection_ack":
            raise Failure("The server did not acknowledge connection_init")

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.connection.close()

    def send(self, message, opcode=0x1):
        payload = message if isinstance(message, bytes) else json.dumps(message).encode()
        mask = os.urandom(4)
        header = bytes([0x80 | opcode])
        if len(payload) < 126:
            header += bytes([0x80 | len(payload)])
        else:
            header += bytes([0x80 | 127]) + len(payload).to_bytes(8, "big")
        self.connection.sendall(header + mask + bytes(byte ^ mask[index % 4] for index, byte in enumerate(payload)))

    def fill(self, deadline):
        """Add the bytes that arrive before the deadline to the buffer. Return False when none arrived."""
        remaining = deadline - time.monotonic()
        buffered = isinstance(self.connection, ssl.SSLSocket) and self.connection.pending()
        if remaining <= 0 or (not buffered and not select.select([self.connection], [], [], remaining)[0]):
            return False
        received = self.connection.recv(65536)
        if not received:
            raise Failure("The server closed the WebSocket connection")
        self.buffer += received
        return True

    def frame(self):
        """Take the first whole frame from the buffer and return its first byte and payload, or None."""
        if len(self.buffer) < 2:
            return None
        length, start = self.buffer[1] & 0x7F, 2
        if length >= 126:
            start += 2 if length == 126 else 8
            if len(self.buffer) < start:
                return None
            length = int.from_bytes(self.buffer[2:start], "big")
        if len(self.buffer) < start + length:
            return None
        first, payload = self.buffer[0], bytes(self.buffer[start:start + length])
        del self.buffer[:start + length]
        return first, payload

    def receive(self, deadline):
        """Return the next protocol message, or None at the deadline. Answer pings on the way."""
        message = b""
        while True:
            while (frame := self.frame()) is None:
                if not self.fill(deadline):
                    return None
            first, payload = frame
            opcode = first & 0x0F
            if opcode == 0x8:
                raise Failure(f"The server closed the WebSocket: {payload!r}")
            if opcode == 0x9:
                self.send(payload, opcode=0xA)
                continue
            message += payload
            if first & 0x80 and opcode in (0x0, 0x1):
                decoded = json.loads(message)
                if decoded["type"] != "ping":
                    return decoded
                self.send({"type": "pong"})
                message = b""

    def subscribe(self, query):
        self.send({"id": "1", "type": "subscribe", "payload": {"query": query}})

    def changes(self, deadline):
        """Return the subscription's changes that arrive until the deadline."""
        changes = []
        while (message := self.receive(deadline)) is not None:
            if message["type"] != "next" or message["payload"].get("errors"):
                raise Failure(f"The subscription answered {message}")
            changes.append(next(iter(message["payload"]["data"].values())))
        return changes


def active_stream(gateway, token, ps):
    """Return the playback session's active stream as the server instance that ps reaches lists it, or None."""
    streams = graphql(gateway, token, "{ activeStreams { playbackSessionId positionSeconds state workers } }", ps=ps)
    return next((stream for stream in streams["activeStreams"] if stream["playbackSessionId"] == ps), None)


def viewers_without_one_worker(streams):
    """Return each viewer whose active stream doesn't show exactly one running worker, with its workers."""
    workers = {viewer: (stream or {}).get("workers", []) for viewer, stream in streams.items()}
    return {viewer: running for viewer, running in workers.items() if len(running) != 1}


def classify(response):
    if response.status == 200 and response.body:
        return "ok"
    if response.status == 503 and not response.body:
        return "empty 503"
    return "unexpected"


def redact(text):
    """Keep ps and routing evidence without saving playback tokens or signed decisions."""
    return SIGNED_JWT.sub("REDACTED", TOKEN_PARAMETER.sub(r"\1REDACTED", text))


def unexpected_outcomes(lines):
    entries = [json.loads(line) for line in lines if line]
    return [f"{entry['resource']} answered {entry['status']}" for entry in entries
            if entry["outcome"] not in ALLOWED_FAILURES | {"ok"}]


def outcome_counts(lines):
    counts = {}
    for line in filter(None, lines):
        outcome = json.loads(line)["outcome"]
        counts[outcome] = counts.get(outcome, 0) + 1
    return counts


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


def probe_routes(gateway, keys):
    """Send one cheap request with each ps key, so that the access log shows the server instance each one reaches."""
    for key in keys:
        response = request("GET", f"{gateway}/api/auth/status?ps={key}")
        if response.status != 200:
            raise Failure(f"The route probe with ps={key} answered {response.status}")


def routes(entries, keys):
    """Return the address of the server instance that served each key's latest route probe."""
    found = {}
    for entry in entries:
        key = ps_of(entry["path"])
        if key in keys and urlsplit(entry["path"]).path == "/api/auth/status":
            found[key] = entry["upstream_host"].rsplit(":", 1)[0]
    missing = [key for key in keys if key not in found]
    if missing:
        raise Failure(f"The access log shows no route probe with ps={missing[0]} and {len(missing) - 1} other keys")
    return found


def read_routes(path):
    """Read the keys and addresses that the routes command printed."""
    return dict(line.split() for line in Path(path).read_text().splitlines() if line)


def keys_per_server(found, servers):
    """Choose one key for each of the given number of server instances."""
    by_address = {}
    for key, address in found.items():
        by_address.setdefault(address, key)
    if len(by_address) < servers:
        raise Failure(f"{len(found)} keys reached {len(by_address)} server instances, not {servers}")
    return list(by_address.values())[:servers]


def key_apart(found, key):
    """Choose a key that reached another server instance than key did."""
    other = next((candidate for candidate, address in found.items() if address != found[key]), None)
    if other is None:
        raise Failure(f"Every probed key reached {found[key]}, the server instance that ps={key} reached")
    return other


def upgraded(entries, ps):
    """Fail unless the access log shows a WebSocket with ps. The gateway logs it once it closes."""
    if not any(ps_of(entry["path"]) == ps and entry["response_code"] == 101 for entry in entries):
        raise Failure(f"The access log shows no WebSocket with ps={ps}")


def subscription_apart(entries, subscription_ps, ps):
    """Return the subscription's server instance once it differs from each that served ps's GraphQL requests.

    Only requests from subscription_ps's route probe on count.
    """
    start = next((number for number, entry in enumerate(entries) if ps_of(entry["path"]) == subscription_ps), None)
    if start is None:
        raise Failure(f"The access log shows no request with ps={subscription_ps}")
    reached = {}
    for entry in entries[start:]:
        if kind_of(entry["path"]) == "graphql" and ps_of(entry["path"]) in (subscription_ps, ps):
            reached.setdefault(ps_of(entry["path"]), set()).add(entry["upstream_host"].rsplit(":", 1)[0])
    subscription, served = reached.get(subscription_ps, set()), reached.get(ps, set())
    if len(subscription) != 1 or not served or subscription & served:
        raise Failure(f"Expected the subscription on one server instance that served no GraphQL request of the "
                      f"playback session. Subscription: {sorted(subscription)}, playback session: {sorted(served)}")
    return subscription.pop()


def holder(entries, ps):
    """Return the address of the pod that served the latest successful stream request of ps."""
    served = [entry for entry in entries
              if ps_of(entry["path"]) == ps and kind_of(entry["path"]) == "stream" and entry["response_code"] == 200]
    if not served:
        raise Failure(f"No stream request with ps={ps} succeeded")
    return served[-1]["upstream_host"].rsplit(":", 1)[0]


def choose_failure(placements):
    """Choose a server instance to fail once one worker encodes for it and for another server instance.

    Each placement names a viewer, its server instance, and the worker and job attempt that encode for it.
    """
    for viewer, holder_address, worker, _ in placements:
        if any(other[2] == worker and other[1] != holder_address for other in placements):
            return {"holder": holder_address,
                    "moved": [placement[0] for placement in placements if placement[1] == holder_address],
                    "others": [(placement[0], placement[3]) for placement in placements
                               if placement[1] != holder_address]}
    return None


def read_placements(lines):
    placements = [line.split() for line in lines if line.strip()]
    for placement in placements:
        if len(placement) != 4:
            raise Failure(f"Expected one new job attempt for {placement[0]}: {placement[2:]}")
    return placements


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
    for name in ("bootstrap", "start-viewer", "stop-viewer", "control-viewer"):
        command = commands.add_parser(name)
        command.add_argument("--gateway", required=True)
        command.add_argument("--state", required=True)
        if name != "bootstrap":
            command.add_argument("--viewer", required=True)
        if name == "start-viewer":
            command.add_argument("--ps", help="the playback session's routing key; a new one by default")
        if name == "control-viewer":
            command.add_argument("--subscription-ps", required=True, help="the ps key that routes the subscription")
    command = commands.add_parser("play")
    command.add_argument("--viewer", required=True)
    command.add_argument("--pace", type=float, default=6)
    commands.add_parser("check-viewer").add_argument("--viewer", required=True)
    command = commands.add_parser("one-worker-each", help="fail unless each viewer's stream shows one worker")
    command.add_argument("--gateway", required=True)
    command.add_argument("--state", required=True)
    command.add_argument("--folder", required=True, help="the folder that holds the viewers' folders")
    command.add_argument("viewers", nargs="+")
    command = commands.add_parser("wait-played")
    command.add_argument("--viewer", required=True)
    command.add_argument("--segments", type=int, required=True)
    command.add_argument("--timeout", type=int, default=180)
    command = commands.add_parser("wait-chapter")
    command.add_argument("--gateway", required=True)
    command.add_argument("--state", required=True)
    command.add_argument("--title", required=True)
    command.add_argument("--chapter", required=True)
    command.add_argument("--timeout", type=int, default=180)
    command = commands.add_parser("choose-failure")
    command.add_argument("--placements", required=True)
    command.add_argument("--folder", required=True)
    for name in ("same-upstream", "holder"):
        command = commands.add_parser(name)
        command.add_argument("--log", required=True)
        command.add_argument("--ps", required=True)
    command = commands.add_parser("probe-routes", help="print new ps keys after one route probe with each")
    command.add_argument("--gateway", required=True)
    command.add_argument("--count", type=int, required=True)
    command.add_argument("--key", action="append", default=[], help="a ps key to probe besides the new ones")
    command = commands.add_parser("routes", help="print each probed key with its server instance's address")
    command.add_argument("--log", required=True)
    command.add_argument("--keys", required=True)
    command = commands.add_parser("keys-per-server")
    command.add_argument("--routes", required=True)
    command.add_argument("--servers", type=int, required=True)
    command = commands.add_parser("key-apart", help="print a key that reached another server instance")
    command.add_argument("--routes", required=True)
    command.add_argument("--from", dest="key", required=True)
    command = commands.add_parser("upgraded", help="fail unless the access log shows a WebSocket with ps")
    command.add_argument("--log", required=True)
    command.add_argument("--ps", required=True)
    command = commands.add_parser("subscription-apart")
    command.add_argument("--log", required=True)
    command.add_argument("--subscription-ps", required=True)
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
    elif command in ("start-viewer", "stop-viewer", "control-viewer"):
        token, state = profile_token(options.gateway, options.state)
        viewer = Viewer(options.viewer)
        if command == "start-viewer":
            print(viewer.start(options.gateway, token, state["mediaFile"], options.ps)["ps"])
        elif command == "stop-viewer":
            viewer.stop(options.gateway, token)
        else:
            viewer.control(options.gateway, token, options.subscription_ps)
    elif command == "play":
        Viewer(options.viewer).play(options.pace)
    elif command == "check-viewer":
        print(json.dumps(Viewer(options.viewer).check()))
    elif command == "one-worker-each":
        token, _ = profile_token(options.gateway, options.state)
        streams = {viewer: active_stream(options.gateway, token, Viewer(Path(options.folder) / viewer).details["ps"])
                   for viewer in options.viewers}
        print(json.dumps({viewer: (stream or {}).get("workers") for viewer, stream in streams.items()}))
        problems = viewers_without_one_worker(streams)
        if problems:
            raise Failure(f"These viewers' active streams lack exactly one running worker: {problems}")
    elif command == "wait-played":
        viewer = Viewer(options.viewer)
        target = viewer.played() + options.segments
        wait_for(f"{viewer.folder.name} to play segment {target}",
                 lambda: True if viewer.played() >= target else None, options.timeout)
    elif command == "probe-routes":
        keys = options.key + [str(uuid.uuid4()) for _ in range(options.count)]
        probe_routes(options.gateway, keys)
        print("\n".join(keys))
    elif command == "routes":
        keys = Path(options.keys).read_text().split()
        found = routes(access_log_entries(Path(options.log).read_text().splitlines()), keys)
        print("".join(f"{key} {address}\n" for key, address in found.items()), end="")
    elif command == "keys-per-server":
        print("\n".join(keys_per_server(read_routes(options.routes), options.servers)))
    elif command == "key-apart":
        print(key_apart(read_routes(options.routes), options.key))
    elif command in ("upgraded", "subscription-apart"):
        entries = access_log_entries(Path(options.log).read_text().splitlines())
        if command == "upgraded":
            upgraded(entries, options.ps)
        else:
            print(subscription_apart(entries, options.subscription_ps, options.ps))
    elif command == "redact":
        for line in sys.stdin:
            sys.stdout.write(redact(line))
    elif command == "wait-chapter":
        token, state = profile_token(options.gateway, options.state)
        wait_for(f"{options.title} to show the chapter {options.chapter}",
                 lambda: True if first_chapter(movie_files(options.gateway, token, state["library"], options.title))
                 == options.chapter else None, options.timeout)
    elif command == "choose-failure":
        choice = choose_failure(read_placements(Path(options.placements).read_text().splitlines()))
        if choice:
            folder = Path(options.folder)
            (folder / "moved").write_text("".join(f"{viewer}\n" for viewer in choice["moved"]))
            (folder / "others").write_text("".join(f"{viewer} {attempt}\n" for viewer, attempt in choice["others"]))
            (folder / "holder").write_text(choice["holder"])
    elif command in ("same-upstream", "holder"):
        entries = access_log_entries(Path(options.log).read_text().splitlines())
        print((same_upstream if command == "same-upstream" else holder)(entries, options.ps))
    else:
        result = nats_session(options.host, options.port)
        print(json.dumps(result))
        check_nats_session(result, options.expect)


if __name__ == "__main__":
    try:
        run(parse(sys.argv[1:]))
    except Failure as failure:
        sys.exit(redact(f"FAILED: {failure}"))
