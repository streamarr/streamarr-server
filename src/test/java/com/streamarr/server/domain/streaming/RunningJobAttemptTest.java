package com.streamarr.server.domain.streaming;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Running Job Attempt Tests")
class RunningJobAttemptTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final int RACING_STARTS = 20_000;

  private final RunningJobAttempt owner = ownerOfANewVariant();

  @Test
  @DisplayName(
      "Should count a media segment only from the first one of the job attempt when an earlier job"
          + " attempt stored the media segment before it")
  void shouldCountAMediaSegmentOnlyFromTheFirstOneWhenAnEarlierJobAttemptStoredTheOneBefore() {
    var earlier = accept(9);
    owner.mediaSegmentStored(earlier.attemptId(), 9);
    var running = accept(10);
    owner.mediaSegmentStored(running.attemptId(), 10);

    assertThat(owner.hasStored(9)).isFalse();
    assertThat(owner.hasStored(10)).isTrue();
    assertThat(owner.hasStored(11)).isFalse();
  }

  @Test
  @DisplayName(
      "Should count no media segment when only an upload of an earlier job attempt stored it after"
          + " the next one started")
  void shouldCountNoMediaSegmentWhenOnlyALateUploadOfAnEarlierJobAttemptStoredIt() {
    var earlier = accept(0);
    accept(10);

    owner.mediaSegmentStored(earlier.attemptId(), 12);

    assertThat(owner.hasStored(10)).isFalse();
    assertThat(owner.hasStored(12)).isFalse();
  }

  // A start can come between the check and the write of an upload. The write could then count a
  // media segment that the next job attempt never stored, or lose one that it stored.
  @Test
  @DisplayName(
      "Should count exactly the media segments of each next job attempt when uploads of the one"
          + " before end while it starts and after it")
  void shouldCountExactlyTheMediaSegmentsOfEachNextJobAttemptWhenUploadsOfTheOneBeforeEnd()
      throws Exception {
    var before = new AtomicReference<>(accept(10));
    var uploading = new CountDownLatch(1);

    try (var uploads =
        BoundedTask.start(() -> {
          storeSegment12UntilInterrupted(before, uploading);
          owner.mediaSegmentStored(before.get().attemptId(), 12);
        })) {
      assertThat(uploading.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
      for (var start = 0; start < RACING_STARTS; start++) {
        before.set(startWhichStoresOnlySegment10());
      }

      startWhichStoresOnlySegment10();
      // The interrupt follows the last start, so the last upload comes after it for sure.
      uploads.interrupt();
      uploads.await(BOUND);
      assertThatOnlySegment10Counts();
    }
  }

  @Test
  @DisplayName(
      "Should count the media segments of a stopped job attempt again when its variant is kept as"
          + " suspended")
  void shouldCountTheMediaSegmentsOfAStoppedJobAttemptAgainWhenItsVariantIsKeptAsSuspended() {
    var stopped = accept(10);
    owner.mediaSegmentStored(stopped.attemptId(), 11);
    assertThat(owner.removeIfCurrent(stopped.attemptId())).isTrue();
    owner.mediaSegmentStored(stopped.attemptId(), 12);
    assertThat(owner.hasStored(11)).isFalse();

    assertThat(owner.keepSuspended(stopped)).isTrue();

    assertThat(owner.handle()).contains(stopped.withStatus(TranscodeStatus.SUSPENDED));
    assertThat(owner.hasStored(12)).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep the running job attempt when a stopped one would stay as suspended in its place")
  void shouldKeepTheRunningJobAttemptWhenAStoppedOneWouldStayAsSuspendedInItsPlace() {
    var stopped = accept(0);
    owner.removeIfCurrent(stopped.attemptId());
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
    assertThat(owner.removeIfCurrent(earlier.attemptId())).isFalse();

    assertThat(owner.handle()).contains(running);
  }

  @Test
  @DisplayName(
      "Should name what is missing when a variant or a job attempt is asked for without it")
  void shouldNameWhatIsMissingWhenAVariantOrAJobAttemptIsAskedForWithoutIt() {
    var session = defaultSessionBuilder().build();

    assertThatNullPointerException()
        .isThrownBy(() -> session.runningJobAttempt(null))
        .withMessageContaining("variantLabel");
    assertThatNullPointerException()
        .isThrownBy(() -> owner.mediaSegmentStored(null, 0))
        .withMessageContaining("attemptId");
  }

  private void storeSegment12UntilInterrupted(
      AtomicReference<TranscodeHandle> uploader, CountDownLatch uploading) {
    while (!Thread.currentThread().isInterrupted()) {
      owner.mediaSegmentStored(uploader.get().attemptId(), 12);
      uploading.countDown();
    }
  }

  private TranscodeHandle startWhichStoresOnlySegment10() {
    var started = accept(10);
    owner.mediaSegmentStored(started.attemptId(), 10);
    assertThatOnlySegment10Counts();
    return started;
  }

  private void assertThatOnlySegment10Counts() {
    assertThat(owner.hasStored(10)).as("stored by the job attempt itself").isTrue();
    assertThat(owner.hasStored(12)).as("stored only by the one before").isFalse();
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
