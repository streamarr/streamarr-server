"""Select Helm values or the Kubernetes nightly environment from web-image.json."""

import argparse
import json
from pathlib import Path
import re
import sys

REVISION = r"[0-9a-f]{40}"
DIGEST = r"sha256:[0-9a-f]{64}"
RELEASE = {
    "webImage": r"ghcr\.io/streamarr/streamarr-web@" + DIGEST,
    "webRevision": REVISION,
    "serverRevision": REVISION,
    "serverManifest": DIGEST,
}


def unique_fields(pairs):
    fields = dict(pairs)
    if len(fields) != len(pairs):
        raise ValueError("duplicate field")
    return fields


def matches(record, fields):
    return isinstance(record, dict) and record.keys() == fields.keys() and all(
        isinstance(record[key], str) and re.fullmatch(pattern, record[key]) for key, pattern in fields.items()
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--nightly", action="store_true", help="write the nightly environment and allow test fixtures")
    args = parser.parse_args()
    try:
        record = json.loads(Path("web-image.json").read_text(), object_pairs_hook=unique_fields)
    except (OSError, ValueError):
        sys.exit("Cannot read web-image.json as a unique set of release fields")

    if args.nightly and matches(record, {"testWebRevision": REVISION}):
        revision = record["testWebRevision"]
        print(f"STREAMARR_WEB_REVISION={revision}")
        print(f"STREAMARR_TEST_WEB_IMAGE=streamarr-web:nightly-{revision}")
        return

    if not matches(record, RELEASE):
        sys.exit("Set web-image.json to the complete images.json from a stable Streamarr-web release")

    if args.nightly:
        print(f"STREAMARR_WEB_REVISION={record['webRevision']}")
        print(f"STREAMARR_WEB_IMAGE={record['webImage']}")
    else:
        print(json.dumps({"web": {"image": record["webImage"], "revision": record["webRevision"]}}))


if __name__ == "__main__":
    main()
