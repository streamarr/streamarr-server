package com.streamarr.server.fakes;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Fake Transcode Executor Tests")
class FakeTranscodeExecutorTest {

  private static final String VARIANT = "480p";

  private final UUID streamSessionId = UUID.randomUUID();
  private final StreamSessionRegistration ended =
      StreamSessionRegistration.forStartOf(streamSessionId);
  private final StreamSessionRegistration restarted =
      StreamSessionRegistration.forStartOf(streamSessionId);
  private final FakeTranscodeExecutor executor = new FakeTranscodeExecutor();

  // A worker session keeps the failures of each start apart, so tests of a restart need this too.
  @Test
  @DisplayName(
      "Should keep the failures of a restart when the cleanup of the earlier start ends after them")
  void shouldKeepTheFailuresOfARestartWhenTheCleanupOfTheEarlierStartEndsAfterThem() {
    executor.failTerminally(restarted, TranscodeFailure.OUTPUT_MISMATCH);
    executor.failHardwareEncoder(restarted, VARIANT);

    executor.stopAndForgetFailures(ended);

    assertThat(executor.terminalFailure(restarted, VARIANT))
        .contains(TranscodeFailure.OUTPUT_MISMATCH);
    assertThat(executor.hasHardwareEncoderFailed(restarted, VARIANT)).isTrue();
  }

  @Test
  @DisplayName("Should report no failure for a restart when only the earlier start failed")
  void shouldReportNoFailureForARestartWhenOnlyTheEarlierStartFailed() {
    executor.failTerminally(ended, TranscodeFailure.OUTPUT_MISMATCH);
    executor.failHardwareEncoder(ended, VARIANT);

    assertThat(executor.terminalFailure(restarted, VARIANT)).isEmpty();
    assertThat(executor.hasHardwareEncoderFailed(restarted, VARIANT)).isFalse();
  }
}
