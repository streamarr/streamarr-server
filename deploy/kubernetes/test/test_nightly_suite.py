"""Check the nightly suite's readings of access logs, players' requests, playlists and NATS replies."""

import json
import socket
import threading
import unittest

import nightly_suite
from nightly_suite import Failure, Response

PS = "8d3c7e1a-5d0e-4a4e-9a51-0c2b0e6f3b11"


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

    def test_same_upstream_fails_without_both_request_kinds(self):
        for lines in ([entry(f"/graphql?ps={PS}")], [entry(stream())]):
            with self.subTest(lines=lines), self.assertRaisesRegex(Failure, "lacks"):
                nightly_suite.same_upstream(nightly_suite.access_log_entries(lines), PS)

class PlayerTests(unittest.TestCase):
    def test_only_connection_errors_and_empty_503s_are_allowed(self):
        self.assertEqual(nightly_suite.classify(Response(200, b"segment")), "ok")
        self.assertEqual(nightly_suite.classify(Response(503, b"")), "empty 503")
        self.assertEqual(nightly_suite.classify(Response(503, b"no healthy upstream")), "unexpected")
        self.assertEqual(nightly_suite.classify(Response(404, b"")), "unexpected")

    def test_an_empty_200_is_no_playback(self):
        self.assertEqual(nightly_suite.classify(Response(200, b"")), "unexpected")

    def test_reads_the_variant_default_audio_rendition_and_segments_of_the_playlists(self):
        multivariant = "\n".join([
            "#EXTM3U",
            '#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="French",DEFAULT=NO,URI="audio/2/stream.m3u8"',
            '#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",DEFAULT=YES,URI="audio/1/stream.m3u8"',
            '#EXT-X-STREAM-INF:BANDWIDTH=800000,AUDIO="audio"', "360p/stream.m3u8"])
        playlist = "\n".join(["#EXTM3U", '#EXT-X-MAP:URI="init.mp4"', "#EXTINF:6.0,", "segment0.m4s",
                              "#EXTINF:6.0,", "segment1.m4s", "#EXT-X-ENDLIST"])

        self.assertEqual(nightly_suite.multivariant_entries(multivariant),
                         {"video": "360p/stream.m3u8", "audio": "audio/1/stream.m3u8"})
        self.assertEqual(nightly_suite.media_playlist_uris(playlist), ("init.mp4", ["segment0.m4s", "segment1.m4s"]))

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


if __name__ == "__main__":
    unittest.main()
