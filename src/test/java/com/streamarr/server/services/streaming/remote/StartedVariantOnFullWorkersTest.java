package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.accountScopedBuilder;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED;
import static com.streamarr.transcode.v1.PreemptionPolicy.PREEMPTION_POLICY_LEFT_VARIANT;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.remote.StartedJobAttempts.Started;
import com.streamarr.server.services.streaming.streamsession.ServerUploadBudget;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Which variant asks full workers for room before a new viewer's first media-segment request, once
 * the upload budget started 360p instead of the first-listed 480p (ADR 0089, ADR 0104).
 */
@Tag("UnitTest")
@DisplayName("Started Variant On Full Workers Tests")
class StartedVariantOnFullWorkersTest {

  private final FakeWorkerPlayback playback = new FakeWorkerPlayback();
  private final ServerSettingsService serverSettings =
      new ServerSettingsService(
          new FakeAuthorizationService(accountScopedBuilder().build()),
          new FakeServerSettingsRepository(),
          _ -> {});
  private final ServerUploadBudget uploadBudget = playback.uploadBudget(serverSettings);

  @Test
  @DisplayName(
      "Should ask no full worker for room for 480p when another encode takes the job slot that the"
          + " started 360p gave up for it")
  void shouldAskNoFullWorkerFor480pWhenAnotherEncodeTakesTheSlotThat360pGaveUp() throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var started = startAt360p(starts);
    var session = playback.sessionOf(started);
    playback.transcodeExecutor().afterTheNextVariantStop(() -> otherViewersTakeSlots(1));

    try (var request = playback.startRequest(session, "480p/init.mp4")) {
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(starts.stopped()).containsExactly(started.jobAttemptId());
      assertThat(starts.next().streamSessionId()).isNotEqualTo(session.getStreamSessionId());
      assertThat(starts.notHandedOutIds()).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should ask no full worker for room for a refused 480p when other encodes take the job slot"
          + " that the started 360p gave up for it")
  void shouldAskNoFullWorkerForARefused480pWhenOtherEncodesTakeTheSlotThat360pGaveUp()
      throws Exception {
    // The server counts a second free slot, but the worker runs its maximum number of encodes.
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(2));
    var started = startAt360p(starts);
    var session = playback.sessionOf(started);
    playback.transcodeExecutor().afterTheNextVariantStop(() -> otherViewersTakeSlots(2));

    try (var request = playback.startRequest(session, "480p/init.mp4")) {
      starts.next().refuse();

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(starts.stopped()).containsExactly(started.jobAttemptId());
      assertThat(List.of(starts.next(), starts.next()))
          .extracting(Started::streamSessionId)
          .doesNotContain(session.getStreamSessionId());
      assertThat(starts.notHandedOutIds()).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should ask the full worker for room for the started 360p when it gave up its job slot for a"
          + " 480p that did not start")
  void shouldAskTheFullWorkerForTheStarted360pWhenItGaveUpItsSlotForA480pThatDidNotStart()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var session = playback.sessionOf(startAt360p(starts));
    playback.transcodeExecutor().afterTheNextVariantStop(() -> otherViewersTakeSlots(1));
    try (var request = playback.startRequest(session, "480p/init.mp4")) {
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      starts.next();
    }

    try (var _ = playback.startRequest(session, "360p/init.mp4")) {
      assertThatItAsksForRoom(starts.next(), "360p");
    }
  }

  @Test
  @DisplayName(
      "Should ask the full worker for room for the started 360p when it gave up its job slot for a"
          + " 480p whose late upload then answered the request")
  void shouldAskTheFullWorkerForTheStarted360pWhenALateUploadOf480pAnsweredTheRequest()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(2));
    var session = playback.sessionOf(startAt360p(starts));
    Started ended;
    try (var _ = playback.requesting(session, "480p/init.mp4")) {
      ended = starts.next();
      ended.store("segment0.m4s");
    }

    ended.fail(JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
    otherViewersTakeSlots(1);
    starts.next();
    playback
        .transcodeExecutor()
        .afterTheNextVariantStop(() -> {
          otherViewersTakeSlots(1);
          playback.storeLate(session, "480p/init.mp4");
        });
    try (var request = playback.startRequest(session, "480p/init.mp4")) {
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
      starts.next();
    }

    try (var _ = playback.startRequest(session, "360p/init.mp4")) {
      assertThatItAsksForRoom(starts.next(), "360p");
    }
  }

  // 80% of 1 Mb/s holds no variant, and the lowest one always stays.
  private Started startAt360p(StartedJobAttempts starts) throws Exception {
    changeUploadBudget(Optional.of(1));
    NewViewers.inAuto(playback, uploadBudget).startOnAFreePlace();
    var started = starts.next();
    assertThat(started.variantLabel()).isEqualTo("360p");
    return started;
  }

  private void changeUploadBudget(Optional<Integer> megabitsPerSecond) {
    accepted(serverSettings.changeUploadBudget(accountScopedBuilder().build(), megabitsPerSecond));
  }

  // On another thread, as other viewers' requests are.
  private void otherViewersTakeSlots(int slots) {
    CompletableFuture.runAsync(
            () -> IntStream.range(0, slots).forEach(_ -> playback.watching480p()))
        .orTimeout(BOUND.toSeconds(), TimeUnit.SECONDS)
        .join();
  }

  private static void assertThatItAsksForRoom(Started asked, String variantLabel) {
    assertThat(asked.variantLabel()).isEqualTo(variantLabel);
    assertThat(asked.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);
  }
}
