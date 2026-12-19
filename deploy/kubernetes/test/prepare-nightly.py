#!/usr/bin/env python3
"""Fit the rendered chart to one kind node and write the fixtures that the chart expects."""

import json
from pathlib import Path
from string import Template
import sys

# A GitHub-hosted runner has four CPUs. The chart's requests fit a real cluster, not one node.
CPU_REQUEST = "100m"
# The worker keeps two JVM processors, as its chart CPU request would give it.
WORKER_PROCESSORS = "2"


def read_resources(path):
    serialized = path.read_text().strip()
    resources = []
    decoder = json.JSONDecoder()
    # kubectl emits one JSON object for each YAML document.
    while serialized:
        resource, consumed = decoder.raw_decode(serialized)
        resources.append(resource)
        serialized = serialized[consumed:].lstrip()

    return resources


def container(resources, deployment):
    return next(resource for resource in resources
                if resource["kind"] == "Deployment" and resource["metadata"]["name"] == deployment
                )["spec"]["template"]["spec"]["containers"][0]


def set_env(target, name, value):
    target["env"] = [entry for entry in target.get("env", []) if entry["name"] != name]
    target["env"].append({"name": name, "value": value})


def fit_chart(resources):
    for name in ("streamarr-server", "streamarr-transcode-worker", "streamarr-library-watcher"):
        container(resources, name)["resources"]["requests"]["cpu"] = CPU_REQUEST

    server = container(resources, "streamarr-server")
    set_env(server, "TMDB_API_BASE_URL", "http://tmdb-stub:8080/3")
    set_env(server, "TMDB_API_TOKEN", "nightly")

    worker = container(resources, "streamarr-transcode-worker")
    set_env(worker, "CPU_REQUEST", WORKER_PROCESSORS)
    # Several viewers and the old copy of a moved stream session encode at once.
    set_env(worker, "TRANSCODE_WORKER_SLOTS", "3")
    # The order matters: JAVA_TOOL_OPTIONS reads CPU_REQUEST.
    worker["env"].sort(key=lambda entry: entry["name"] == "JAVA_TOOL_OPTIONS")

    set_env(container(resources, "streamarr-library-watcher"), "LIBRARY_WATCHER_STABILIZATION_PERIOD", "5")
    return resources


def main():
    command, runtime = sys.argv[1], Path(sys.argv[2])
    if command == "chart":
        resources = fit_chart(read_resources(runtime / "chart-rendered.json"))
        manifest = {"apiVersion": "v1", "kind": "List", "items": resources}
        (runtime / "chart.json").write_text(json.dumps(manifest, indent=2) + "\n")
        return

    images = dict(argument.split("=", 1) for argument in sys.argv[3:])
    fixtures = Template(Path(__file__).with_name("nightly-fixtures.yaml").read_text())
    (runtime / "fixtures.yaml").write_text(fixtures.substitute(images))


if __name__ == "__main__":
    main()
