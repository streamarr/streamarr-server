"""Check the nightly suite's readings of access logs, players' requests, playlists and NATS replies."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import queue
import re
import socket
import tempfile
import threading
import time
import unittest

import nightly_suite
from nightly_suite import Failure, Response

PS = "8d3c7e1a-5d0e-4a4e-9a51-0c2b0e6f3b11"
SCHEMA = Path(__file__).parents[3] / "src/main/resources/schema"


def entry(path, upstream="10.0.0.2:8080", code=200):
    return json.dumps({"path": path, "upstream_host": upstream, "response_code": code})


def stream(ps=PS, segment="360p/segment1.m4s"):
    return f"/api/stream/session/decisions/{segment}?ps={ps}&t=token"


class AccessLogTests(unittest.TestCase):
    def test_same_upstream_returns_the_one_host_of_the_playback_session(self):
        lines = ["2026-12-18 proxy started", entry(f"/graphql?ps={PS}"), entry(stream()),
                 entry("/graphql?ps=another", upstream="10.0.0.3:8080"), entry("/graphql", upstream="10.0.0.4:8080")]

        upstream = nightly_suite.same_upstream(nightly_suite.access_log_entries(lines), PS)

        self.assertEqual(upstream, "10.0.0.2:8080")

    def test_same_upstream_fails_when_the_playback_session_reached_two_hosts(self):
        lines = [entry(f"/graphql?ps={PS}"), entry(stream(), upstream="10.0.0.3:8080")]

        with self.assertRaisesRegex(Failure, "several upstream hosts"):
            nightly_suite.same_upstream(nightly_suite.access_log_entries(lines), PS)

    def test_redaction_removes_the_playback_token_and_keeps_ps_status_and_upstream(self):
        line = json.dumps({"path": f"/api/stream/s/d/360p/segment1.m4s?ps={PS}&t=eyJhbGciOiJFUzI1NiJ9.secret.sig",
                           "upstream_host": "10.0.0.2:8080", "response_code": 200})

        redacted = json.loads(nightly_suite.redact(line))

        self.assertEqual(redacted["path"], f"/api/stream/s/d/360p/segment1.m4s?ps={PS}&t=REDACTED")
        self.assertEqual((redacted["upstream_host"], redacted["response_code"]), ("10.0.0.2:8080", 200))

    def test_saved_logs_remove_signed_decisions_as_well_as_playback_tokens(self):
        path = f"/api/stream/session/eyJhbGciOiJFUzI1NiJ9.payload.signature/init.mp4?t=private&ps={PS}"

        redacted = nightly_suite.redact(json.dumps({"path": path}))

        self.assertEqual(json.loads(redacted)["path"], f"/api/stream/session/REDACTED/init.mp4?t=REDACTED&ps={PS}")

    def test_same_upstream_fails_without_both_request_kinds(self):
        for lines in ([entry(f"/graphql?ps={PS}")], [entry(stream())]):
            with self.subTest(lines=lines), self.assertRaisesRegex(Failure, "lacks"):
                nightly_suite.same_upstream(nightly_suite.access_log_entries(lines), PS)

    def test_holder_is_the_address_of_the_latest_successful_stream_request(self):
        lines = [entry(stream(), upstream="10.0.0.2:8080"), entry(stream(), upstream="10.0.0.3:8080"),
                 entry(stream(), upstream="10.0.0.4:8080", code=503), entry(f"/graphql?ps={PS}", "10.0.0.5:8080")]

        self.assertEqual(nightly_suite.holder(nightly_suite.access_log_entries(lines), PS), "10.0.0.3")

    def test_holder_fails_without_a_successful_stream_request(self):
        lines = [entry(stream(), code=503), entry(stream(ps="another"))]

        with self.assertRaisesRegex(Failure, "No stream request"):
            nightly_suite.holder(nightly_suite.access_log_entries(lines), PS)


class RouteTests(unittest.TestCase):
    def test_routes_read_the_latest_route_probe_of_each_key(self):
        lines = [entry(f"/api/auth/status?ps={PS}", "10.0.0.2:8080"), entry(stream(), "10.0.0.5:8080"),
                 entry("/api/auth/status?ps=other", "10.0.0.3:8080"), entry(f"/api/auth/status?ps={PS}", "10.0.0.4:8080")]

        found = nightly_suite.routes(nightly_suite.access_log_entries(lines), [PS, "other"])

        self.assertEqual(found, {PS: "10.0.0.4", "other": "10.0.0.3"})

    def test_routes_fail_while_a_key_lacks_its_route_probe(self):
        lines = [entry(f"/api/auth/status?ps={PS}"), entry("/graphql?ps=other")]

        with self.assertRaisesRegex(Failure, "no route probe with ps=other"):
            nightly_suite.routes(nightly_suite.access_log_entries(lines), [PS, "other"])

    def test_keys_per_server_chooses_one_key_for_each_server_instance(self):
        found = {"a": "10.0.0.2", "b": "10.0.0.2", "c": "10.0.0.3", "d": "10.0.0.4", "e": "10.0.0.3"}

        self.assertEqual(nightly_suite.keys_per_server(found, 3), ["a", "c", "d"])

    def test_keys_per_server_fails_when_the_keys_reach_too_few_server_instances(self):
        with self.assertRaisesRegex(Failure, "reached 2 server instances, not 3"):
            nightly_suite.keys_per_server({"a": "10.0.0.2", "b": "10.0.0.3"}, 3)


    def test_key_apart_chooses_a_key_on_another_server_instance(self):
        found = {PS: "10.0.0.2", "same": "10.0.0.2", "apart": "10.0.0.3"}

        self.assertEqual(nightly_suite.key_apart(found, PS), "apart")

    def test_the_subscription_reached_another_server_instance_than_the_playback_session(self):
        lines = [entry(f"/graphql?ps={PS}", "10.0.0.4:8080"), entry("/api/auth/status?ps=apart", "10.0.0.3:8080"),
                 entry(f"/graphql?ps={PS}", "10.0.0.2:8080"), entry("/graphql?ps=apart", "10.0.0.3:8080", 101)]

        subscribed = nightly_suite.subscription_apart(nightly_suite.access_log_entries(lines), "apart", PS)

        self.assertEqual(subscribed, "10.0.0.3")

    def test_the_subscription_fails_on_the_playback_sessions_server_instance_or_before_it_is_logged(self):
        logs = {"one server instance": [entry("/api/auth/status?ps=apart", "10.0.0.2:8080"),
                                        entry(f"/graphql?ps={PS}", "10.0.0.2:8080"),
                                        entry("/graphql?ps=apart", "10.0.0.2:8080", 101)],
                "not logged yet": [entry("/api/auth/status?ps=apart", "10.0.0.3:8080"),
                                   entry(f"/graphql?ps={PS}", "10.0.0.2:8080")]}
        for case, lines in logs.items():
            with self.subTest(case), self.assertRaises(Failure):
                nightly_suite.subscription_apart(nightly_suite.access_log_entries(lines), "apart", PS)
        with self.assertRaisesRegex(Failure, "no WebSocket"):
            nightly_suite.upgraded(nightly_suite.access_log_entries(logs["not logged yet"]), "apart")


class PlayerTests(unittest.TestCase):
    def test_only_connection_errors_and_empty_503s_are_allowed(self):
        self.assertEqual(nightly_suite.classify(Response(200, b"segment")), "ok")
        self.assertEqual(nightly_suite.classify(Response(503, b"")), "empty 503")
        self.assertEqual(nightly_suite.classify(Response(503, b"no healthy upstream")), "unexpected")
        self.assertEqual(nightly_suite.classify(Response(404, b"")), "unexpected")

    def test_an_empty_200_is_no_playback(self):
        self.assertEqual(nightly_suite.classify(Response(200, b"")), "unexpected")

    def test_reads_the_variant_audio_renditions_and_segments_of_the_playlists(self):
        multivariant = "\n".join([
            "#EXTM3U",
            '#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="French",DEFAULT=NO,URI="audio/2/stream.m3u8"',
            '#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",DEFAULT=YES,URI="audio/1/stream.m3u8"',
            '#EXT-X-STREAM-INF:BANDWIDTH=800000,AUDIO="audio"', "360p/stream.m3u8"])
        playlist = "\n".join(["#EXTM3U", '#EXT-X-MAP:URI="init.mp4"', "#EXTINF:6.0,", "segment0.m4s",
                              "#EXTINF:6.0,", "segment1.m4s", "#EXT-X-ENDLIST"])

        self.assertEqual(nightly_suite.multivariant_entries(multivariant),
                         {"video": "360p/stream.m3u8", "audio": "audio/1/stream.m3u8",
                          "audioNames": ["English", "French"]})
        self.assertEqual(nightly_suite.media_playlist_uris(playlist), ("init.mp4", ["segment0.m4s", "segment1.m4s"]))

    def test_start_sends_every_required_field_of_the_playback_session_input(self):
        required = required_input_fields("playback.graphqls", "CreatePlaybackSessionInput")
        with RefusingGateway() as gateway, tempfile.TemporaryDirectory() as folder:
            with self.assertRaisesRegex(Failure, "did not start playback"):
                nightly_suite.Viewer(folder).start(gateway.url, "token", "media-file")

        self.assertIn("mediaFileId", required)
        self.assertEqual([field for field in required if f"{field}: " not in gateway.query], [])

    def test_check_passes_when_initialization_segments_match_and_failures_are_allowed(self):
        with SegmentServer({"/video-init": b"video", "/audio-init": b"audio"}) as server, \
                tempfile.TemporaryDirectory() as folder:
            viewer = played_viewer(folder, server.url, outcomes=["ok", "connection error", "empty 503", "ok"])

            counts = viewer.check()

        self.assertEqual(counts, {"ok": 4, "connection error": 1, "empty 503": 1})

    def test_check_fails_when_an_initialization_segment_differs_by_one_byte(self):
        with SegmentServer({"/video-init": b"videO", "/audio-init": b"audio"}) as server, \
                tempfile.TemporaryDirectory() as folder:
            viewer = played_viewer(folder, server.url, outcomes=["ok"])

            with self.assertRaisesRegex(Failure, "video initialization segment differs"):
                viewer.check()

    def test_check_fails_on_another_failure_or_a_failed_player(self):
        with SegmentServer({"/video-init": b"video", "/audio-init": b"audio"}) as server, \
                tempfile.TemporaryDirectory() as folder:
            viewer = played_viewer(folder, server.url, outcomes=["ok", "unexpected"])
            with self.assertRaisesRegex(Failure, "answered 500"):
                viewer.check()

            (Path(folder) / "failure.txt").write_text("segment 3 failed for longer than 60 s")
            with self.assertRaisesRegex(Failure, "player of .* failed"):
                viewer.check()


class EncodeTests(unittest.TestCase):
    def test_two_workers_for_one_viewer_and_none_for_another_are_not_one_encode_each(self):
        streams = {"rolling-1": {"workers": ["worker-a", "worker-b"]}, "rolling-2": {"workers": []},
                   "rolling-3": None, "rolling-4": {"workers": ["worker-a"]}}

        problems = nightly_suite.viewers_without_one_worker(streams)

        self.assertEqual(problems, {"rolling-1": ["worker-a", "worker-b"], "rolling-2": [], "rolling-3": []})


class ControlTests(unittest.TestCase):
    def test_reads_the_current_stream_session_of_a_ready_format_attempt(self):
        sessions = [{"currentFormatAttempt": {"streamSession": {"id": "stream-1"}}}, {}, {"currentFormatAttempt": {}}]

        current = [nightly_suite.current_stream_session(session) for session in sessions]

        self.assertEqual(current, ["stream-1", None, None])

    def test_the_active_stream_shows_the_timeline_only_at_the_reported_position_and_state(self):
        stream = {"positionSeconds": 60, "state": "PAUSED"}
        readings = [(stream, 60, "PAUSED"), (stream, 66, "PAUSED"), (stream, 60, "PLAYING"), (None, 60, "PAUSED")]

        shown = [nightly_suite.shows_timeline(*reading) for reading in readings]

        self.assertEqual(shown, [True, False, False, False])


class FailurePlacementTests(unittest.TestCase):
    def test_chooses_nothing_until_one_worker_encodes_for_two_server_instances(self):
        placements = [["a", "10.0.0.2", "worker-1", "attempt-a"], ["b", "10.0.0.2", "worker-1", "attempt-b"],
                      ["c", "10.0.0.3", "worker-2", "attempt-c"]]

        self.assertIsNone(nightly_suite.choose_failure(placements))

    def test_fails_one_server_instance_of_a_worker_that_encodes_for_two(self):
        placements = [["a", "10.0.0.2", "worker-1", "attempt-a"], ["b", "10.0.0.3", "worker-2", "attempt-b"],
                      ["c", "10.0.0.2", "worker-2", "attempt-c"]]

        self.assertEqual(nightly_suite.choose_failure(placements),
                         {"holder": "10.0.0.3", "moved": ["b"], "others": [("a", "attempt-a"), ("c", "attempt-c")]})

    def test_rejects_a_viewer_without_exactly_one_new_job_attempt(self):
        for line in ("a 10.0.0.2", "a 10.0.0.2 worker-1 attempt-a worker-2 attempt-b"):
            with self.subTest(line=line), self.assertRaisesRegex(Failure, "one new job attempt"):
                nightly_suite.read_placements([line])


class LibraryTests(unittest.TestCase):
    def test_first_chapter_of_the_first_media_file(self):
        self.assertEqual(nightly_suite.first_chapter([{"chapters": [{"title": "Version 3"}]}]), "Version 3")
        self.assertIsNone(nightly_suite.first_chapter([{"chapters": []}]))
        self.assertIsNone(nightly_suite.first_chapter(None))


class NatsSessionTests(unittest.TestCase):
    def test_reports_a_session_when_nats_answers_the_first_command(self):
        with FakeNats(answer=True) as port:
            self.assertEqual(nightly_suite.nats_session("127.0.0.1", port), {"greeted": True, "session": True})

    def test_reports_no_session_when_the_connection_closes_after_the_greeting(self):
        with FakeNats(answer=False) as port:
            self.assertEqual(nightly_suite.nats_session("127.0.0.1", port), {"greeted": True, "session": False})

    def test_a_refusal_needs_the_greeting_first(self):
        nightly_suite.check_nats_session({"greeted": True, "session": False}, "denied")

        with self.assertRaisesRegex(Failure, "did not reach NATS"):
            nightly_suite.check_nats_session({"greeted": False, "session": False}, "denied")


def played_viewer(folder, url, outcomes):
    viewer = nightly_suite.Viewer(folder)
    nightly_suite.write_json(viewer.folder / "viewer.json", {
        "video": {"initialization": f"{url}/video-init"}, "audio": {"initialization": f"{url}/audio-init"}})
    (viewer.folder / "video-initialization.mp4").write_bytes(b"video")
    (viewer.folder / "audio-initialization.mp4").write_bytes(b"audio")
    for number, outcome in enumerate(outcomes):
        viewer.log(f"video segment {number}", outcome, 500 if outcome == "unexpected" else 200)
    return viewer


class SubscriptionTests(unittest.TestCase):
    def test_a_change_after_a_quiet_interval_arrives(self):
        change = {"audioSelection": {"renditionName": "fra"}}
        with FakeWebSocketServer() as server, nightly_suite.WebSocket(server.url, "token") as subscription:
            quiet = subscription.changes(time.monotonic() + 0.3)
            server.send({"id": "1", "type": "next", "payload": {"data": {"playbackSessionChanged": change}}})

            self.assertEqual((quiet, subscription.changes(time.monotonic() + 1)), ([], [change]))

    def test_the_handshake_carries_the_routing_key(self):
        with FakeWebSocketServer() as server, nightly_suite.WebSocket(f"{server.url}?ps={PS}", "token"):
            self.assertEqual(server.request_line, f"GET /graphql?ps={PS} HTTP/1.1\r\n".encode())


def required_input_fields(schema_file, input_type):
    schema = re.sub(r'"""[\s\S]*?"""|"[^"\n]*"', "", (SCHEMA / schema_file).read_text())
    fields = re.search(rf"^input {input_type} {{(.*?)^}}", schema, re.DOTALL | re.MULTILINE).group(1)
    return re.findall(r"^\s*(\w+): \S+!$", fields, re.MULTILINE)


class RefusingGateway:
    """Answers the createPlaybackSession mutation with a user error and keeps its query."""

    def __init__(self):
        gateway = self

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                gateway.query = json.loads(self.rfile.read(int(self.headers["Content-Length"])))["query"]
                refused = {"playbackSession": None, "userErrors": [{"__typename": "MediaFileNotFoundError"}]}
                body = json.dumps({"data": {"createPlaybackSession": refused}}).encode()
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, format, *args):
                pass

        self.query = ""
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}"

    def __enter__(self):
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        return self

    def __exit__(self, *_):
        self.server.shutdown()
        self.server.server_close()


class SegmentServer:
    def __init__(self, segments):
        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                body = segments[self.path]
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, format, *args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}"

    def __enter__(self):
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        return self

    def __exit__(self, *_):
        self.server.shutdown()
        self.server.server_close()


class FakeNats:
    def __init__(self, answer):
        self.answer = answer
        self.listener = socket.create_server(("127.0.0.1", 0))

    def __enter__(self):
        threading.Thread(target=self.serve, daemon=True).start()
        return self.listener.getsockname()[1]

    def __exit__(self, *_):
        self.listener.close()

    def serve(self):
        connection, _ = self.listener.accept()
        with connection:
            connection.sendall(b'INFO {"server_id":"fake"}\r\n')
            connection.makefile("rb").readline()
            if self.answer:
                connection.sendall(b"PONG\r\n")


class FakeWebSocketServer:
    """Accepts one graphql-transport-ws client, acknowledges it, then sends each given message as a text frame."""

    def __init__(self):
        self.listener = socket.create_server(("127.0.0.1", 0))
        self.url = f"http://127.0.0.1:{self.listener.getsockname()[1]}/graphql"
        self.messages = queue.Queue()
        self.request_line = None
        self.thread = threading.Thread(target=self.serve, daemon=True)
        self.thread.start()

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.messages.put(None)
        self.thread.join(5)
        self.listener.close()

    def send(self, message):
        self.messages.put(message)

    def serve(self):
        connection, _ = self.listener.accept()
        with connection, connection.makefile("rb") as requests:
            self.request_line = requests.readline()
            while requests.readline() not in (b"\r\n", b""):
                pass
            connection.sendall(b"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n")
            length = requests.read(2)[1] & 0x7F
            requests.read(4 + length)
            connection.sendall(text_frame({"type": "connection_ack"}))
            while (message := self.messages.get()) is not None:
                connection.sendall(text_frame(message))


def text_frame(message):
    payload = json.dumps(message).encode()
    return bytes([0x81, len(payload)]) + payload


if __name__ == "__main__":
    unittest.main()
