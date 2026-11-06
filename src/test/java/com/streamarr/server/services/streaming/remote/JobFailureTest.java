package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.streamCopyDecision;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_DOLBY_VISION_CONVERSION_FAILED;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.TranscodeMode;
import com.streamarr.transcode.v1.VariantJob;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Job Failure Tests")
class JobFailureTest {

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_REMUX", "TRANSCODE_MODE_AUDIO_TRANSCODE"})
  @DisplayName("Should choose copy recovery events when video is copied")
  void shouldChooseCopyRecoveryEventsWhenVideoIsCopied(TranscodeMode mode) {
    var job = job(TranscodeDecision.newBuilder().setMode(mode).build());

    assertThat(JobFailure.classify(job, report(JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH)))
        .isEqualTo(JobFailure.Copy.OUTPUT_MISMATCH);
    assertThat(JobFailure.classify(job, report(JOB_ATTEMPT_FAILURE_DOLBY_VISION_CONVERSION_FAILED)))
        .isEqualTo(JobFailure.Copy.DOLBY_VISION_CONVERSION_FAILED);
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"TRANSCODE_MODE_VIDEO_TRANSCODE", "TRANSCODE_MODE_FULL_TRANSCODE"})
  @DisplayName("Should choose ordinary terminal events when video is encoded")
  void shouldChooseOrdinaryTerminalEventsWhenVideoIsEncoded(TranscodeMode mode) {
    var job = job(TranscodeDecision.newBuilder().setMode(mode).build());

    assertThat(JobFailure.classify(job, report(JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH)))
        .isEqualTo(new JobFailure.General(TranscodeFailure.OUTPUT_MISMATCH));
    assertThat(JobFailure.classify(job, report(JOB_ATTEMPT_FAILURE_DOLBY_VISION_CONVERSION_FAILED)))
        .isEqualTo(new JobFailure.General(TranscodeFailure.DOLBY_VISION_CONVERSION_FAILED));
  }

  @ParameterizedTest
  @EnumSource(
      value = JobAttemptFailure.class,
      names = {
        "JOB_ATTEMPT_FAILURE_SOURCE_UNAVAILABLE", "JOB_ATTEMPT_FAILURE_UNSPECIFIED",
        "JOB_ATTEMPT_FAILURE_STARTUP_FAILED", "JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED",
        "JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED", "UNRECOGNIZED"
      })
  @DisplayName("Should allow ordinary recovery when a copy reports a retryable or unknown failure")
  void shouldAllowOrdinaryRecoveryWhenACopyReportsARetryableOrUnknownFailure(
      JobAttemptFailure kind) {
    assertThat(JobFailure.classify(job(streamCopyDecision()), report(kind)))
        .isEqualTo(JobFailure.Recovery.RETRY);
  }

  private static VariantJob job(TranscodeDecision decision) {
    return VariantJob.newBuilder().setDecision(decision).build();
  }

  private static JobAttemptFailed report(JobAttemptFailure kind) {
    return JobAttemptFailed.newBuilder()
        .setFailureValue(kind == JobAttemptFailure.UNRECOGNIZED ? 999 : kind.getNumber())
        .build();
  }
}
