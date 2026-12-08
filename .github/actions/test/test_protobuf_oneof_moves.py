"""Admit a field's move into a oneof only when no peer drops a field that another peer sent."""

import os
from pathlib import Path
import subprocess
import tempfile
import textwrap
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "protobuf-oneof-moves.py"
HEADER = 'syntax = "proto3";\n\npackage streamarr.transcode.v1;\n'
PACKAGE = "streamarr.transcode.v1"


class ProtobufOneofMoveTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.checkout = Path(self.directory.name)
        self.environment = dict(os.environ,
            GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL="/dev/null",
            GIT_AUTHOR_NAME="Contract fixture", GIT_AUTHOR_EMAIL="fixture@example.test",
            GIT_COMMITTER_NAME="Contract fixture", GIT_COMMITTER_EMAIL="fixture@example.test",
        )
        self.git("init", "--quiet", "--initial-branch=buf-base")

    def git(self, *arguments):
        subprocess.run(["git", "-c", "commit.gpgsign=false", *arguments], cwd=self.checkout,
            env=self.environment, capture_output=True, text=True, check=True)

    def write(self, messages):
        (self.checkout / "contract.proto").write_text(HEADER + textwrap.dedent(messages))

    def commit(self, subject):
        self.git("add", "--all")
        self.git("commit", "--quiet", "--allow-empty", "-m", subject)

    def start_pull_request(self, base, head):
        self.write(base)
        self.commit("base")
        self.git("switch", "--quiet", "--create", "pull-request")
        self.write(head)
        self.commit("head")

    def run_check(self, *arguments):
        return subprocess.run(["python3", str(SCRIPT), *arguments], cwd=self.checkout,
            env=self.environment, capture_output=True, text=True, timeout=30)

    def check(self, base, head):
        self.start_pull_request(base, head)
        return self.run_check("buf-base")

    def assertAdmitted(self, result, field, oneof):
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertNotIn("::error", result.stdout)
        self.assertIn(f"Admitted: {PACKAGE}.{field} joined the new oneof {oneof}", result.stdout)

    def assertRejected(self, result, *moves):
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        for move in moves:
            self.assertIn(f"::error title=Unsafe Protobuf oneof move::{PACKAGE}.{move}",
                result.stdout)
        self.assertEqual(result.stdout.count("::error"), len(moves), result.stdout)

    def test_shouldAdmitTheMultiplexedAudioDecisionWhenItAloneJoinsANewOneofBesideANewField(self):
        result = self.check(
            base="""
                message AudioDecision {}

                message TranscodeDecision {
                  string video_codec_family = 2;
                  AudioDecision audio = 3;
                }
            """,
            head="""
                message AudioDecision {}

                message AudioRenditions {}

                message TranscodeDecision {
                  string video_codec_family = 2;
                  oneof audio_delivery {
                    AudioDecision audio = 3;
                    AudioRenditions audio_renditions = 8;
                  }
                }
            """)

        self.assertAdmitted(result, "TranscodeDecision.audio (field 3)", "audio_delivery")

    def test_shouldAdmitTheSegmentContentTypeWhenItAloneJoinsANewOneofBesideANewField(self):
        result = self.check(
            base="""
                enum SegmentContentType {
                  SEGMENT_CONTENT_TYPE_UNSPECIFIED = 0;
                }

                message SegmentUploadMetadata {
                  string segment_name = 7;
                  SegmentContentType content_type = 8;
                  uint64 content_length_bytes = 9;
                }
            """,
            head="""
                enum SegmentContentType {
                  SEGMENT_CONTENT_TYPE_UNSPECIFIED = 0;
                }

                message AudioRenditionSegment {}

                message SegmentUploadMetadata {
                  string segment_name = 7;
                  oneof content {
                    SegmentContentType content_type = 8;
                    AudioRenditionSegment audio_rendition_segment = 12;
                  }
                  uint64 content_length_bytes = 9;
                }
            """)

        self.assertAdmitted(result, "SegmentUploadMetadata.content_type (field 8)", "content")

    def test_shouldAdmitAFieldWithExplicitPresenceWhenItAloneJoinsANewOneof(self):
        result = self.check(
            base="""
                message Pair {
                  optional uint32 first = 1;
                }
            """,
            head="""
                message Pair {
                  oneof value {
                    uint32 first = 1;
                    uint32 second = 2;
                  }
                }
            """)

        self.assertAdmitted(result, "Pair.first (field 1)", "value")

    def test_shouldReportNoMoveWhenFieldsGainOrLoseExplicitPresence(self):
        result = self.check(
            base="""
                message Pair {
                  uint32 first = 1;
                  optional uint32 second = 2;
                }
            """,
            head="""
                message Pair {
                  optional uint32 first = 1;
                  uint32 second = 2;
                }
            """)

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertNotIn("::error", result.stdout)
        self.assertNotIn("Admitted", result.stdout)

    def test_shouldReportNoMoveWhenAChangeDeletesAFieldOrAMessage(self):
        result = self.check(
            base="""
                message Pair {
                  oneof value {
                    uint32 first = 1;
                    uint32 second = 2;
                  }
                }

                message Single {
                  uint32 only = 1;
                }
            """,
            head="""
                message Pair {
                  oneof value {
                    uint32 first = 1;
                  }
                }
            """)

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertNotIn("::error", result.stdout)
        self.assertNotIn("Admitted", result.stdout)

    def test_shouldRejectBothFieldsWhenTwoFieldsOfTheBaseMergeIntoANewOneof(self):
        result = self.check(
            base="""
                message Pair {
                  uint32 first = 1;
                  uint32 second = 2;
                }
            """,
            head="""
                message Pair {
                  oneof value {
                    uint32 first = 1;
                    uint32 second = 2;
                  }
                }
            """)

        self.assertRejected(result,
            "Pair.first (field 1) joined the new oneof value together with second",
            "Pair.second (field 2) joined the new oneof value together with first")

    def test_shouldRejectBothFieldsWhenTheyMergeInsideANestedMessage(self):
        result = self.check(
            base="""
                message Outer {
                  message Pair {
                    uint32 first = 1;
                    uint32 second = 2;
                  }
                }
            """,
            head="""
                message Outer {
                  message Pair {
                    oneof value {
                      uint32 first = 1;
                      uint32 second = 2;
                    }
                  }
                }
            """)

        self.assertRejected(result,
            "Outer.Pair.first (field 1) joined the new oneof value together with second",
            "Outer.Pair.second (field 2) joined the new oneof value together with first")

    def test_shouldRejectAFieldWhenItLeavesItsOneof(self):
        result = self.check(
            base="""
                message Pair {
                  oneof value {
                    uint32 first = 1;
                    uint32 second = 2;
                  }
                }
            """,
            head="""
                message Pair {
                  uint32 first = 1;
                  oneof value {
                    uint32 second = 2;
                  }
                }
            """)

        self.assertRejected(result, "Pair.first (field 1) left the oneof value")

    def test_shouldRejectAFieldWhenItLeavesItsOneofForExplicitPresence(self):
        result = self.check(
            base="""
                message Pair {
                  oneof value {
                    uint32 first = 1;
                    uint32 second = 2;
                  }
                }
            """,
            head="""
                message Pair {
                  optional uint32 first = 1;
                  oneof value {
                    uint32 second = 2;
                  }
                }
            """)

        self.assertRejected(result, "Pair.first (field 1) left the oneof value")

    def test_shouldRejectAFieldWhenItJoinsAOneofThatTheBaseAlreadyHas(self):
        result = self.check(
            base="""
                message Pair {
                  uint32 first = 1;
                  oneof value {
                    uint32 second = 2;
                  }
                }
            """,
            head="""
                message Pair {
                  oneof value {
                    uint32 first = 1;
                    uint32 second = 2;
                  }
                }
            """)

        self.assertRejected(result,
            "Pair.first (field 1) joined the oneof value, which the base contract already has")

    def test_shouldRejectAFieldWhenItJoinsAnExistingOneofWhoseBaseMemberIsDeleted(self):
        result = self.check(
            base="""
                message Pair {
                  uint32 first = 1;
                  oneof value {
                    uint32 second = 2;
                  }
                }
            """,
            head="""
                message Pair {
                  reserved 2;
                  reserved "second";
                  oneof value {
                    uint32 first = 1;
                    uint32 third = 3;
                  }
                }
            """)

        self.assertRejected(result,
            "Pair.first (field 1) joined the oneof value, which the base contract already has")

    def test_shouldRejectAFieldWhenItMovesFromOneOneofToAnother(self):
        result = self.check(
            base="""
                message Triple {
                  oneof left {
                    uint32 first = 1;
                    uint32 second = 2;
                  }
                  oneof right {
                    uint32 third = 3;
                  }
                }
            """,
            head="""
                message Triple {
                  oneof left {
                    uint32 first = 1;
                  }
                  oneof right {
                    uint32 second = 2;
                    uint32 third = 3;
                  }
                }
            """)

        self.assertRejected(result,
            "Triple.second (field 2) moved from the oneof left to the oneof right")

    def test_shouldRejectEveryMemberWhenAOneofChangesItsName(self):
        result = self.check(
            base="""
                message Pair {
                  oneof value {
                    uint32 first = 1;
                    uint32 second = 2;
                  }
                }
            """,
            head="""
                message Pair {
                  oneof choice {
                    uint32 first = 1;
                    uint32 second = 2;
                  }
                }
            """)

        self.assertRejected(result,
            "Pair.first (field 1) moved from the oneof value to the oneof choice",
            "Pair.second (field 2) moved from the oneof value to the oneof choice")

    def test_shouldCompareWithTheNamedBranchWhenItsNameReadsAsABufInputOption(self):
        other = self.checkout / "safe" / "other.proto"
        other.parent.mkdir()
        other.write_text(HEADER + "\nmessage Other {}\n")
        self.start_pull_request(
            base="""
                message Pair {
                  uint32 first = 1;
                  uint32 second = 2;
                }
            """,
            head="""
                message Pair {
                  oneof value {
                    uint32 first = 1;
                    uint32 second = 2;
                  }
                }
            """)
        self.git("branch", "buf-base,subdir=safe", "buf-base")

        result = self.run_check("buf-base,subdir=safe")

        self.assertRejected(result,
            "Pair.first (field 1) joined the new oneof value together with second",
            "Pair.second (field 2) joined the new oneof value together with first")

    def test_shouldCompareWithTheNamedBranchAloneWhenOtherBranchNamesEndWithItsName(self):
        self.start_pull_request(
            base="""
                message Pair {
                  uint32 first = 1;
                  uint32 second = 2;
                }
            """,
            head="""
                message Pair {
                  oneof value {
                    uint32 first = 1;
                    uint32 second = 2;
                  }
                }
            """)
        self.git("branch", "a/buf-base", "pull-request")
        self.git("branch", "z/buf-base", "pull-request")

        result = self.run_check("buf-base")

        self.assertRejected(result,
            "Pair.first (field 1) joined the new oneof value together with second",
            "Pair.second (field 2) joined the new oneof value together with first")

    def test_shouldFailWithAnAnnotationWhenBufCannotBuildTheHead(self):
        result = self.check(base="message Pair {}", head="message Pair {")

        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn("::error title=Protobuf oneof move check::buf build . ", result.stdout)

    def test_shouldFailWithAnAnnotationWhenTheCheckoutHasNoSuchBaseBranch(self):
        self.start_pull_request(base="message Pair {}", head="message Pair {}")

        result = self.run_check("buf-base,subdir=injected")

        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn("::error title=Protobuf oneof move check::this checkout has no branch named "
            "buf-base,subdir=injected", result.stdout)

    def test_shouldFailWithAnAnnotationWhenTheNameOnlyBeginsTheNameOfABranch(self):
        self.start_pull_request(base="message Pair {}", head="message Pair {}")

        result = self.run_check("buf")

        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertEqual(result.stdout,
            "::error title=Protobuf oneof move check::this checkout has no branch named buf\n")

    def test_shouldKeepTheFailureInOneAnnotationWhenItsMessageHoldsALineBreakAndAPercentSign(self):
        self.start_pull_request(base="message Pair {}", head="message Pair {}")

        result = self.run_check("100%\nbuf-base")

        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertEqual(result.stdout, "::error title=Protobuf oneof move check::"
            "this checkout has no branch named 100%25%0Abuf-base\n")

    def test_shouldFailWhenTheBaseBranchIsNotNamed(self):
        result = self.run_check()

        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn("Usage:", result.stderr)


if __name__ == "__main__":
    unittest.main()
