#!/usr/bin/env python3
"""Reject a Protobuf field that a pull request moves into, out of or between oneofs.

buf.yaml leaves FIELD_SAME_ONEOF out of buf's breaking-change check, because that rule also
rejects a move that drops no field: a field that was in no oneof joins a new oneof whose other
members are all new. This check admits that move and rejects every other one. Most other moves
let a peer on the base contract and a peer on this contract disagree about which fields exclude
each other, and the peer that excludes more drops a field that the other sent.

The admitted move gives a field without presence explicit presence, as `optional` does: a peer on
the base contract leaves the field's zero off the wire, and this contract reads the oneof as unset.
"""

import json
import subprocess
import sys


class CheckFailed(Exception):
    pass


def run(*command):
    finished = subprocess.run(command, capture_output=True, text=True)
    if finished.returncode != 0:
        raise CheckFailed(f"{' '.join(command)} failed: {finished.stderr.strip()}")
    return finished.stdout


def base_input(requested):
    """Return the buf input for the commit of the base branch that this checkout lists."""
    listed = run("git", "for-each-ref", "--format=%(objectname) %(refname)", "refs/heads")
    branches = (line.split(" ", 1) for line in listed.splitlines())
    # buf reads a comma in its input as the start of an option, and a branch name may hold one.
    # So buf gets the branch's commit, and no part of the name.
    commit = next((sha for sha, ref in branches if ref == f"refs/heads/{requested}"), None)
    if commit is None:
        raise CheckFailed(f"this checkout has no branch named {requested}")
    return f".git#ref={commit}"


def descriptors(buf_input):
    """Build one buf input and return its file descriptor set."""
    return json.loads(run("buf", "build", buf_input, "--as-file-descriptor-set",
                          "--exclude-source-info", "--output", "-#format=json"))


def nested(prefix, declared):
    for message in declared:
        name = f"{prefix}{message['name']}"
        yield name, message
        yield from nested(f"{name}.", message.get("nestedType", []))


def messages(descriptor_set):
    """Map each message's full name to its descriptor."""
    found = {}
    for file in descriptor_set["file"]:
        prefix = f"{file['package']}." if file.get("package") else ""
        found.update(nested(prefix, file.get("messageType", [])))
    return found


def oneof(message, field):
    """Return the name of the field's oneof, or None when the field is in none."""
    # proto3 `optional` puts a field in a oneof that only the compiler sees.
    if "oneofIndex" not in field or field.get("proto3Optional"):
        return None
    return message["oneofDecl"][field["oneofIndex"]]["name"]


def members(message):
    """Map each field number to the field's name and its oneof."""
    return {field["number"]: (field["name"], oneof(message, field))
            for field in message.get("field", [])}


def refusal(number, before, after):
    """Say why the check refuses the move, or return None when the field joins a new oneof alone."""
    old, new = before[number][1], after[number][1]
    if new is None:
        return (f"left the oneof {old}. A message that sets it beside another member of {old} "
                f"loses one of the two at a peer on the base contract. Keep it in {old}.")
    if old is not None:
        return (f"moved from the oneof {old} to the oneof {new}. When the two oneofs hold "
                f"different fields, a peer on the base contract and a peer on this contract "
                f"disagree about the fields that exclude it, and one of them drops a field that "
                f"the other sent. This check also reads a oneof's new name as a move. Keep the "
                f"field in {old}.")
    if any(new == existing for _, existing in before.values()):
        return (f"joined the oneof {new}, which the base contract already has. A peer on the base "
                f"contract can set it beside a member of {new}, and this contract keeps only the "
                f"last of them. Keep it outside {new}.")
    others = sorted(name for other, (name, joined) in after.items()
                    if joined == new and other != number and other in before)
    if others:
        return (f"joined the new oneof {new} together with {', '.join(others)}, which the base "
                f"contract also has. A peer on the base contract can set them together, and this "
                f"contract keeps only the last of them. Move one field of the base into a new "
                f"oneof, and give that oneof no other field of the base.")
    return None


def moves(name, base, head):
    """Yield each field of a message whose oneof changed, with the reason to refuse the move."""
    before, after = members(base), members(head)
    for number in sorted(before.keys() & after.keys()):
        field, new = after[number]
        if before[number][1] != new:
            yield f"{name}.{field} (field {number})", new, refusal(number, before, after)


def escape(value):
    return value.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")


def main(arguments):
    if len(arguments) != 1:
        print(f"Usage: {sys.argv[0]} <base-branch>", file=sys.stderr)
        return 2
    base = messages(descriptors(base_input(arguments[0])))
    head = messages(descriptors("."))

    failed = False
    for name in sorted(base.keys() & head.keys()):
        for field, joined, reason in moves(name, base[name], head[name]):
            if reason is None:
                print(f"Admitted: {field} joined the new oneof {joined} as its only field of "
                      f"the base contract")
                continue
            failed = True
            print(f"::error title=Unsafe Protobuf oneof move::{field} {reason}")
    if failed:
        return 1

    print("Every field of the base contract kept its oneof or joined a new oneof alone")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv[1:]))
    except CheckFailed as failure:
        print(f"::error title=Protobuf oneof move check::{escape(str(failure))}")
        sys.exit(2)
