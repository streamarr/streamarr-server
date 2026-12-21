"""Keep only known deployment outcomes. Never copy raw logs or browser artifacts into CI evidence."""

import argparse
from collections import Counter
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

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


def playback_summary():
    report = read("TEST-com.streamarr.server.compose.NightlyComposeTest.xml")
    if not report:
        summary = ["No Surefire report. Check Maven and test startup."]
        errors = [line for line in read("maven.log").splitlines() if "[FATAL]" in line or "[ERROR]" in line]
        if any("Non-resolvable parent POM" in line for line in errors):
            summary.append("Maven parent resolution failed")
        if any("PKIX path building failed" in line for line in errors):
            summary.append("Certificate validation failed")
        return summary
    try:
        cases = ET.fromstring(report).findall("testcase")
    except ET.ParseError:
        return ["Incomplete Surefire report"]

    names = {
        "initializationError": "deployment startup",
        "shouldReturnTheRequestedSourceBytesWhenADirectPlayClientSeeks": "direct play",
        "shouldResumePlaybackWithEarlierTokensAndTheSameInitializationSegmentWhenTheServerRestarts": "HLS restart",
        "shouldKeepTheJobAttemptRunningAndResumePlaybackWhenPostgresqlPausesForAMinute": "PostgreSQL outage",
        "shouldKeepPlaybackScanAndPlayANewFileEndSubscriptionsAndDeliverEventsWhenNatsStopsAMinute": "NATS outage",
        "shouldAddTheMovieWithoutAScanWhenAFileAppearsInTheWatchedLibraryFolder": "library watcher",
    }
    totals = Counter()
    summary = []
    for case in cases:
        outcome = next((tag for tag in ("failure", "error", "skipped") if case.find(tag) is not None), "passed")
        totals[outcome] += 1
        summary.append(f"{names.get(case.get('name'), 'other')} {outcome}")
    summary.append(f"Surefire tests {len(cases)}, failures {totals['failure']}, "
                   f"errors {totals['error']}, skipped {totals['skipped']}")
    return summary


if args.phase == "playback":
    lines.extend(playback_summary())
    events = read("compose.log").splitlines()
else:
    # Tomcat records only the method, path without query, and response status in a disposable container.
    for request in read("access.log").splitlines():
        if re.fullmatch(r"(GET|POST) /(graphql|api/auth/(status|setup|login|refresh|device/(code|token))) [1-5]\d\d", request):
            lines.append(request)
    events = sys.stdin

counts = Counter()
for event in events:
    prefix, _, text = event.partition("|")
    service = re.fullmatch(r"(web|proxy|streamarr-server|transcode-worker|library-watcher)-\d+\s*", prefix)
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
