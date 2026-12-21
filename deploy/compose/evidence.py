"""Keep only known deployment outcomes. Never copy raw logs or browser artifacts into CI evidence."""

import argparse
from collections import Counter
from pathlib import Path
import re
import sys

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("phase", choices=["startup", "web", "upgrade", "rollback", "proxy", "playback"])
parser.add_argument("outcome", choices=["passed", "failed"])
parser.add_argument("work", type=Path)
parser.add_argument("output", type=Path)
args = parser.parse_args()
lines = [f"{args.phase} {args.outcome}"]


def read(name):
    file = args.work / name
    return file.read_text(errors="replace") if file.is_file() else ""


# Tomcat records only the method, path without query, and response status in a disposable container.
for request in read("access.log").splitlines():
    if re.fullmatch(r"(GET|POST) /(graphql|api/auth/(status|setup|login|refresh|device/(code|token))) [1-5]\d\d", request):
        lines.append(request)

counts = Counter()
for event in sys.stdin:
    prefix, _, text = event.partition("|")
    service = re.fullmatch(r"(web|proxy|streamarr-server)-\d+\s*", prefix)
    level = re.search(r'\b(INFO|WARN|ERROR)\b|"level"\s*:\s*"(info|warn|error)"', text)
    if service and level:
        counts[service[1], (level[1] or level[2]).lower()] += 1
for (service, level), count in sorted(counts.items()):
    lines.append(f"{service} {level} {count}")

playwright = read("playwright.log")
for location in re.findall(r"public\.deployment\.ts:\d{1,5}(?=:)", playwright):
    lines.append(location)
for number in re.findall(r"^\s*>\s*(\d{1,5})\s*\|", playwright, re.MULTILINE):
    lines.append(f"line {number}")
context = read("error-context.md")
for text, description in [
    ("Couldn't confirm you're signed in.", "session check"),
    ("Couldn't load your profiles.", "profile picker"),
    ("Setup failed.", "account setup"),
    ("toBeVisible() failed", "expected element not visible"),
    ("TimeoutError", "timeout"),
    ("Failed to fetch", "fetch failed"),
    ("SyntaxError", "response parsing failed"),
    ("Execution context was destroyed", "navigation interrupted the request"),
    ("net::ERR_NETWORK_CHANGED", "network changed"),
    ("net::ERR_HTTP2_PROTOCOL_ERROR", "HTTP/2 error"),
]:
    if text in playwright or text in context:
        lines.append(description)

args.output.mkdir(parents=True, exist_ok=True)
(args.output / f"{args.phase}.txt").write_text("\n".join(lines) + "\n")
