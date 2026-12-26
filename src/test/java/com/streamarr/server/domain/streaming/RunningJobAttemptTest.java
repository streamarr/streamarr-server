package com.streamarr.server.domain.streaming;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Running Job Attempt Tests")
class RunningJobAttemptTest {

  private final RunningJobAttempt owner = ownerOfANewVariant();

  @Test
  @DisplayName(
      "Should keep the running job attempt when a stopped one would stay as suspended in its place")
  void shouldKeepTheRunningJobAttemptWhenAStoppedOneWouldStayAsSuspendedInItsPlace() {
    var stopped = accept(0);
    owner.markStopped(stopped.attemptId());
    var running = accept(10);

    assertThat(owner.keepSuspended(stopped)).isFalse();

    assertThat(owner.handle()).contains(running);
  }

  @Test
  @DisplayName(
      "Should keep the running job attempt active when the stop or the failure of an earlier one is"
          + " reported")
  void shouldKeepTheRunningJobAttemptActiveWhenTheStopOrTheFailureOfAnEarlierOneIsReported() {
    var earlier = accept(0);
    var running = accept(10);

    assertThat(owner.markFailed(earlier.attemptId())).isFalse();
    assertThat(owner.markStopped(earlier.attemptId())).isFalse();

    assertThat(owner.handle()).contains(running);
  }

  private static RunningJobAttempt ownerOfANewVariant() {
    return defaultSessionBuilder().build().runningJobAttempt(StreamSession.defaultVariant());
  }

  private TranscodeHandle accept(int startSequenceNumber) {
    var accepted = activeFrom(startSequenceNumber);
    owner.accept(accepted);
    return accepted;
  }

  private static TranscodeHandle activeFrom(int startSequenceNumber) {
    return TranscodeHandle.remoteDispatch(
        UUID.randomUUID(), TranscodeStatus.ACTIVE, startSequenceNumber);
  }
}
