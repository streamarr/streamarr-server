"""Check the disposable HTTPS gateway before setup and during a web rollout."""

import http.client
import json
import os
from pathlib import Path
import unittest
from urllib.parse import urlsplit

from nightly_suite import request, wait_for


def get(path):
    origin = urlsplit(os.environ["DEPLOYMENT_ORIGIN"])
    connection = http.client.HTTPSConnection(origin.hostname, origin.port, timeout=10)
    try:
        connection.request("GET", path, headers={"Origin": "https://unrelated.example"})
        response = connection.getresponse()
        return response.status, response.headers, response.read()
    finally:
        connection.close()


def wait_for_page_status(expected):
    wait_for(f"the gateway to serve HTTP {expected} at /",
             lambda: True if get("/")[0] == expected else None, timeout=60)


class StreamTests(unittest.TestCase):
    def test_byte_range_of_a_signed_stream_returns_the_requested_bytes(self):
        viewer = Path(os.environ["STREAMARR_VIEWER_DIR"])
        url = json.loads((viewer / "viewer.json").read_text())["video"]["initialization"]
        original = (viewer / "video-initialization.mp4").read_bytes()

        response = request("GET", url, headers={"Range": "bytes=4-15"})

        self.assertEqual(response.status, 206)
        self.assertEqual(len(response.body), 12)
        self.assertEqual(response.body, original[4:16])


class WebTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        wait_for_page_status(200)

    def test_root_serves_the_release_policy(self):
        status, headers, body = get("/")

        self.assertEqual(status, 200)
        self.assertEqual(headers.get_content_type(), "text/html")
        self.assertIn(b"<html", body)
        policy, = headers.get_all("Content-Security-Policy", [])
        expected = Path(os.environ["STREAMARR_WEB_DIR"], "dist/_headers").read_text()
        self.assertEqual(f"/*\n  Content-Security-Policy: {policy}\n", expected)

    def test_missing_assets_keep_their_error(self):
        status, headers, _ = get("/assets/missing.js")

        self.assertEqual(status, 404)
        self.assertNotEqual(headers.get_content_type(), "text/html")


class ApiTests(unittest.TestCase):
    def public_json(self, path, expected_status):
        status, headers, body = get(path)
        self.assertEqual(status, expected_status, path)
        self.assertRegex(headers.get_content_type(), r"^application/(?:[\w.-]+\+)?json$", path)
        self.assertNotIn("Access-Control-Allow-Origin", headers, path)
        return json.loads(body)

    def test_api_and_keys_remain_available(self):
        self.assertTrue(self.public_json("/api/auth/status", 200)["devicePairingEnabled"])
        self.assertTrue(self.public_json("/.well-known/jwks.json", 200)["keys"])

    def test_unauthenticated_requests_keep_the_api_error(self):
        for path in ("/api", "/api/stream/missing"):
            with self.subTest(path=path):
                self.assertEqual(self.public_json(path, 401)["code"], "AUTHENTICATION_REQUIRED")

    def test_health_reports_no_workers_while_server_instances_stay_ready(self):
        self.assertEqual(self.public_json("/actuator/health", 503)["status"], "DOWN")
        self.assertEqual(self.public_json("/actuator/health/transcoding", 503)["status"], "DOWN")
        self.assertEqual(self.public_json("/actuator/health/readiness", 200)["status"], "UP")

    def test_reserved_paths_never_serve_the_app(self):
        for path in ("/actuator", "/actuator/env", "/actuator/healthcheck", "/graphql/admin",
                     "/.well-known", "/.well-known/missing"):
            with self.subTest(path=path):
                status, headers, _ = get(path)
                self.assertEqual(status, 404)
                self.assertNotEqual(headers.get_content_type(), "text/html")


class OutageTests(ApiTests):
    @classmethod
    def setUpClass(cls):
        wait_for_page_status(503)


if __name__ == "__main__":
    unittest.main()
