"""Exercise the public Compose address with the web release's test CA and build."""

from http.client import HTTPSConnection
import json
import os
from pathlib import Path
import ssl
import unittest
from urllib.parse import urlsplit


class ComposeWebTests(unittest.TestCase):
    def request(self, path, method="GET"):
        origin = urlsplit(os.environ["STREAMARR_BASE_URL"])
        context = ssl.create_default_context(cafile=os.environ["NODE_EXTRA_CA_CERTS"])
        client = HTTPSConnection(origin.hostname, origin.port, context=context, timeout=10)
        try:
            client.request(method, path)
            response = client.getresponse()
            return response.status, response.headers, response.read()
        finally:
            client.close()

    def test_pages_and_workers_match_the_selected_release_and_policy(self):
        dist = Path(os.environ["WEB_SOURCE"]) / "dist"
        for path, file in [("/", "index.html"), ("/link", "index.html"),
                           ("/sw.js", "sw.js"), ("/renewal-worker.js", "renewal-worker.js")]:
            with self.subTest(path=path):
                status, headers, content = self.request(path)
                self.assertEqual(status, 200)
                self.assertEqual(content, (dist / file).read_bytes())
                policy = headers["Content-Security-Policy"]
                self.assertEqual(f"/*\n  Content-Security-Policy: {policy}\n", (dist / "_headers").read_text())

    def test_discovery_and_health_return_json_including_the_unavailable_worker(self):
        for path, status, key, expected in [
            ("/.well-known/jwks.json", 200, "keys", None),
            ("/actuator/health", 503, "status", "DOWN"),
            ("/actuator/health/transcoding", 503, "status", "DOWN"),
            ("/actuator/health/readiness", 200, "status", "UP"),
        ]:
            with self.subTest(path=path):
                code, headers, body = self.request(path)
                self.assertEqual(code, status)
                self.assertRegex(headers.get_content_type(), r"^application/(?:[\w.-]+\+)?json$")
                value = json.loads(body)[key]
                if expected is None:
                    self.assertTrue(value)
                else:
                    self.assertEqual(value, expected)

    def test_management_and_missing_scripts_never_fall_back_to_the_app(self):
        for path in ["/actuator", "/actuator/env", "/actuator/metrics", "/actuator/healthcheck",
                     "/.well-known/unknown", "/graphql/unknown", "/assets/missing.js"]:
            with self.subTest(path=path):
                status, headers, _ = self.request(path)
                self.assertEqual(status, 404)
                self.assertNotEqual(headers.get_content_type(), "text/html")

    def test_refresh_without_credentials_keeps_the_server_error(self):
        status, headers, body = self.request("/api/auth/refresh", method="POST")
        self.assertEqual(status, 401)
        self.assertEqual(headers.get_content_type(), "application/json")
        self.assertEqual(json.loads(body)["code"], "INVALID_REFRESH_TOKEN")


if __name__ == "__main__":
    unittest.main()
