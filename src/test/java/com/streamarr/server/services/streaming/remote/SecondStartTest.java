package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.reportFailed;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.startedJobs;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.stoppedJobAttempts;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED;
import static com.streamarr.transcode.v1.PreemptionPolicy.PREEMPTION_POLICY_LEFT_VARIANT;
import static com.streamarr.transcode.v1.PreemptionPolicy.PREEMPTION_POLICY_NEVER;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.events.VariantRecoveryExhaustedEvent;
import com.streamarr.server.services.streaming.remote.StartedJobAttempts.Started;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.VariantJob;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The start that lets a full worker stop a left variant (ADR 0089). */
@Tag("UnitTest")
@DisplayName("Second Start Tests")
class SecondStartTest {

  private static final Duration LONGEST_WAIT = Duration.ofSeconds(16);

  private final FakeWorkerPlayback playback = new FakeWorkerPlayback();
  private final List<Object> announced = new CopyOnWriteArrayList<>();

  @ParameterizedTest
  @ValueSource(strings = {"480p/segment0.m4s", "480p/init.mp4"})
  @DisplayName(
      "Should let a worker stop a left variant only after every worker has refused when a new"
          + " viewer finds no room")
  void shouldLetAWorkerStopALeftVariantOnlyAfterEveryWorkerRefusedWhenANewViewerFindsNoRoom(
      String firstRequest) throws Exception {
    var starts =
        new StartedJobAttempts(
            playback.connectWorkerChoosingPauses(1), playback.connectWorkerChoosingPauses(1));
    var session = playback.watching480p();
    try (var request = playback.requesting(session, firstRequest)) {
      var first = starts.next();
      first.refuse();
      var second = starts.next();
      second.refuse();
      var third = starts.next();

      assertThat(List.of(first, second, third))
          .extracting(Started::preemptionPolicy)
          .containsExactly(
              PREEMPTION_POLICY_NEVER, PREEMPTION_POLICY_NEVER, PREEMPTION_POLICY_LEFT_VARIANT);
      third.store(nameOf(firstRequest));
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"segment0.m4s", "init.mp4"})
  @DisplayName("Should ask a worker to make room for a copy when every worker has refused the copy")
  void shouldAskAWorkerToMakeRoomForACopyWhenEveryWorkerHasRefusedTheCopy(String firstRequest)
      throws Exception {
    var starts =
        new StartedJobAttempts(
            playback.connectWorkerChoosingPauses(1), playback.connectWorkerChoosingPauses(1));
    var session = playback.watchingACopy();
    try (var request = playback.requestingTheCopy(session, firstRequest)) {
      var first = starts.next();
      first.refuseCopy();
      var second = starts.next();
      second.refuseCopy();
      var third = starts.next();
      third.refuseCopy();
      var fourth = starts.next();

      assertThat(List.of(first, second, third, fourth))
          .extracting(Started::preemptionPolicy)
          .containsExactly(
              PREEMPTION_POLICY_NEVER,
              PREEMPTION_POLICY_NEVER,
              PREEMPTION_POLICY_LEFT_VARIANT,
              PREEMPTION_POLICY_LEFT_VARIANT);
      assertThat(second.worker()).isNotSameAs(first.worker());
      assertThat(fourth.worker()).isNotSameAs(third.worker());
      fourth.store(firstRequest);
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  @Test
  @DisplayName(
      "Should ask a worker once to make room for a copy when several requests wait for the copy")
  void shouldAskAWorkerOnceToMakeRoomForACopyWhenSeveralRequestsWaitForTheCopy() throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var session = playback.watchingACopy();
    try (var first = playback.requestingTheCopy(session, "segment0.m4s");
        var second = playback.requestingTheCopy(session, "segment0.m4s")) {
      playback.forgetWait(first);
      playback.forgetWait(second);
      starts.next().refuseCopy();
      var asked = starts.next();
      playback.awaitWaiting(first);
      playback.awaitWaiting(second);
      try (var third = playback.requestingTheCopy(session, "segment1.m4s")) {
        asked.store("segment0.m4s");
        asked.store("segment1.m4s");

        assertThat(asked.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);
        assertThat(first.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
        assertThat(second.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
        assertThat(third.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
        assertThat(starts.notHandedOutIds()).isEmpty();
      }
    }
  }

  @Test
  @DisplayName(
      "Should start a copy for the next request when the only worker refused to make room for it")
  void shouldStartACopyForTheNextRequestWhenTheOnlyWorkerRefusedToMakeRoomForIt() throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var session = playback.watchingACopy();
    try (var refused = playback.requestingTheCopy(session, "segment0.m4s")) {
      starts.next().refuseCopy();
      starts.next().refuseCopy();
      assertThat(refused.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    }

    try (var next = playback.requestingTheCopy(session, "segment0.m4s")) {
      starts.next().store("segment0.m4s");

      assertThat(next.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  @Test
  @DisplayName("Should ask a worker to make room when it reports no free place")
  void shouldAskAWorkerToMakeRoomWhenItReportsNoFreePlace() throws Exception {
    var worker = playback.connectWorkerChoosingPauses(1);
    var session = playback.playing480p(worker);
    loseThePlaceOf(startedJobs(worker).getLast(), worker);
    var starts = new StartedJobAttempts(worker);

    try (var request = playback.requesting(session, "480p/segment1.m4s")) {
      var asked = starts.next();
      assertThat(asked.streamSessionId()).isEqualTo(session.getStreamSessionId());
      assertThat(asked.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);

      asked.store("segment1.m4s");
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  @Test
  @DisplayName("Should end the request at once when every full worker refuses to make room")
  void shouldEndTheRequestAtOnceWhenEveryFullWorkerRefusesToMakeRoom() throws Exception {
    var starts =
        new StartedJobAttempts(
            playback.connectWorkerChoosingPauses(1), playback.connectWorkerChoosingPauses(1));
    var session = playback.watching480p();
    try (var request = playback.requesting(session, "480p/segment0.m4s")) {
      starts.next().refuse();
      starts.next().refuse();
      var firstAsked = starts.next();
      firstAsked.refuse();
      var secondAsked = starts.next();
      secondAsked.refuse();

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(secondAsked.worker()).isNotSameAs(firstAsked.worker());
      assertThat(starts.notHandedOutIds()).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should end the request 16 s after the first refusal when the worker that may make room does"
          + " not answer")
  void shouldEndTheRequestAfterTheLongestWaitWhenTheWorkerThatMayMakeRoomDoesNotAnswer()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var session = playback.watching480p();
    try (var request = playback.requesting(session, "480p/segment0.m4s")) {
      starts.next().refuse();
      var asked = starts.next();

      playback.clock().advance(LONGEST_WAIT);
      playback.wake(session);

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(starts.stopped()).containsExactly(asked.jobAttemptId());
    }
  }

  // A worker that is still busy when the wait ends has failed no job attempt (ADR 0089).
  @ParameterizedTest(name = "when the worker {0}")
  @MethodSource("startsWithoutAnAnswerInTime")
  @DisplayName(
      "Should try the full worker again for the next request and keep a copy's lower variants when"
          + " it did not answer an earlier request in time")
  void shouldTryTheFullWorkerAgainWhenItDidNotAnswerAnEarlierRequestInTime(
      BiConsumer<FakeWorkerPlayback, Started> afterTheWait) throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var session = watchingACopyAboveLowerVariants(starts);
    try (var request = playback.requesting(session, "480p/segment0.m4s")) {
      starts.next().refuse();
      var asked = starts.next();
      playback.clock().advance(LONGEST_WAIT);
      afterTheWait.accept(playback, asked);
      playback.wake(session);
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    }

    try (var _ = playback.requesting(session, "480p/segment0.m4s")) {
      var again = starts.next();
      assertThat(again.variantLabel()).isEqualTo("480p");
      assertThat(again.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_NEVER);
      assertThat(announced).noneMatch(VariantRecoveryExhaustedEvent.class::isInstance);
    }
  }

  private static Stream<Named<BiConsumer<FakeWorkerPlayback, Started>>>
      startsWithoutAnAnswerInTime() {
    return Stream.of(
        Named.of("does not answer", (_, _) -> {}),
        Named.of("refuses it too late", (_, asked) -> asked.refuse()),
        Named.of(
            "refuses it just after the server looked for a refusal",
            (playback, asked) ->
                playback.transcodeExecutor().afterTheNextLookFindsNoRefusal(asked::refuse)));
  }

  @Test
  @DisplayName(
      "Should keep a copy's lower variants when a video and an audio request wait for a worker that"
          + " does not answer")
  void shouldKeepTheLowerVariantsWhenTwoRequestsWaitForAWorkerThatDoesNotAnswer() throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var session = watchingACopyAboveLowerVariants(starts);
    try (var video = playback.requesting(session, "480p/segment0.m4s")) {
      starts.next().refuse();
      starts.next();
      try (var audio =
          playback.awaitWaiting(playback.startAudioRequest(session, 1, "segment0.m4s"))) {
        playback.clock().advance(LONGEST_WAIT);
        playback.wake(session);

        assertThat(video.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
        assertThat(audio.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
        assertThat(announced).noneMatch(VariantRecoveryExhaustedEvent.class::isInstance);
      }
    }
  }

  @Test
  @DisplayName(
      "Should try a worker without support again when it did not answer in time and the full worker"
          + " disconnected")
  void shouldTryAWorkerWithoutSupportAgainWhenItDidNotAnswerAndTheFullOneDisconnected()
      throws Exception {
    var starts =
        new StartedJobAttempts(
            playback.connectWorkerWithoutSupport(1), playback.connectWorkerWithoutSupport(1));
    var session = watchingACopyAboveLowerVariants(starts);
    Started silent;
    try (var request = playback.requesting(session, "480p/segment0.m4s")) {
      var full = starts.next();
      full.refuse();
      silent = starts.next();
      playback.clock().advance(LONGEST_WAIT);
      playback.wake(session);
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      full.worker().disconnect();
    }

    try (var _ = playback.requesting(session, "480p/segment0.m4s")) {
      assertThat(starts.next().worker()).isSameAs(silent.worker());
      assertThat(announced).noneMatch(VariantRecoveryExhaustedEvent.class::isInstance);
    }
  }

  @Test
  @DisplayName(
      "Should end the request 16 s after the first refusal and keep every other viewer's variants"
          + " when every worker is full")
  void shouldEndTheRequestAndKeepEveryOtherViewersVariantsWhenEveryWorkerIsFull() throws Exception {
    var withoutSupport = playback.connectWorkerWithoutSupport(2);
    try (var _ = switching(playback.playing480p(withoutSupport))) {
      var starts = new StartedJobAttempts(withoutSupport, playback.connectWorkerChoosingPauses(1));
      var session = playback.watching480p();
      try (var request = playback.requesting(session, "480p/segment0.m4s")) {
        starts.next().refuse();
        var asked = starts.next();
        playback.clock().advance(LONGEST_WAIT.minusMillis(1));
        playback.lookAgain(session, request);
        playback.clock().advance(Duration.ofMillis(1));
        playback.wake(session);

        assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
        assertThat(starts.stopped()).containsExactly(asked.jobAttemptId());
        assertThat(starts.notHandedOutIds()).isEmpty();
      }
    }
  }

  @Test
  @DisplayName("Should ask only the worker with support when a full worker has none")
  void shouldAskOnlyTheWorkerWithSupportWhenAFullWorkerHasNone() throws Exception {
    var withSupport = playback.connectWorkerChoosingPauses(1);
    var starts = new StartedJobAttempts(withSupport, playback.connectWorkerWithoutSupport(1));
    var session = playback.watching480p();
    try (var request = playback.requesting(session, "480p/segment0.m4s")) {
      starts.next().refuse();
      starts.next().refuse();
      var asked = starts.next();
      asked.refuse();

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(asked.worker()).isSameAs(withSupport);
      assertThat(starts.notHandedOutIds()).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should let no worker stop a left variant for an initialization segment when the player has already requested media")
  void
      shouldLetNoWorkerStopALeftVariantForAnInitializationSegmentWhenThePlayerHasAlreadyRequestedMedia()
          throws Exception {
    var worker = playback.connectWorkerChoosingPauses(1);
    var session = playback.playing480p(worker);
    loseThePlaceOf(startedJobs(worker).getLast(), worker);
    var startedBefore = startedJobs(worker);

    try (var request = playback.startRequest(session, "480p/init.mp4")) {
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(startedJobs(worker)).isEqualTo(startedBefore);
    }
  }

  @Test
  @DisplayName("Should leave another viewer's left variant to the worker when the worker is full")
  void shouldLeaveAnotherViewersLeftVariantToTheWorkerWhenTheWorkerIsFull() throws Exception {
    var worker = playback.connectWorkerChoosingPauses(3);
    var session = playback.playing480p(worker);
    var own = startedJobs(worker).getLast();
    try (var _ = switching(playback.playing480p(worker))) {
      loseThePlaceOf(own, worker);
      var starts = new StartedJobAttempts(worker);

      try (var _ = playback.requesting(session, "480p/segment1.m4s")) {
        var asked = starts.next();
        assertThat(asked.streamSessionId()).isEqualTo(session.getStreamSessionId());
        assertThat(asked.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);
        assertThat(stoppedJobAttempts(worker)).isEmpty();
      }
    }
  }

  @Test
  @DisplayName(
      "Should end the request and keep another viewer's left variant when the full worker does not"
          + " make room itself")
  void shouldEndTheRequestAndKeepAnotherViewersLeftVariantWhenTheFullWorkerMakesNoRoomItself()
      throws Exception {
    var worker = playback.connectWorkerWithoutSupport(3);
    var session = playback.playing480p(worker);
    var own = startedJobs(worker).getLast();
    try (var _ = switching(playback.playing480p(worker))) {
      loseThePlaceOf(own, worker);
      var startedBefore = startedJobs(worker);

      try (var request = playback.startRequest(session, "480p/segment1.m4s")) {
        assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
        assertThat(startedJobs(worker)).isEqualTo(startedBefore);
        assertThat(stoppedJobAttempts(worker)).isEmpty();
      }
    }
  }

  @Test
  @DisplayName(
      "Should ask a full worker to make room when a stream session that started again has no job"
          + " attempt")
  void shouldAskAFullWorkerToMakeRoomWhenAStreamSessionThatStartedAgainHasNoJobAttempt()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();
    var session = playback.startedAgain();

    try (var request = playback.requesting(session, "480p/segment0.m4s")) {
      var asked = starts.next();
      assertThat(asked.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);
      asked.store("segment0.m4s");

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(starts.notHandedOutIds()).isEmpty();
    }
  }

  @Test
  @DisplayName("Should ask a full worker to make room when a suspended stream session resumes")
  void shouldAskAFullWorkerToMakeRoomWhenASuspendedStreamSessionResumes() throws Exception {
    var worker = playback.connectWorkerChoosingPauses(1);
    var session = playback.playing480p(worker);
    session.setLastAccessedAt(Instant.EPOCH);
    assertThat(playback.suspendIfIdle(session.getRegistration())).isTrue();
    worker.reportStopped(startedJobs(worker).getLast().getJobAttemptId());
    playback.watching480p();
    var starts = new StartedJobAttempts(worker);

    try (var request = playback.requesting(session, "480p/segment1.m4s")) {
      var asked = starts.next();
      assertThat(asked.streamSessionId()).isEqualTo(session.getStreamSessionId());
      assertThat(asked.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);
      asked.store("segment1.m4s");

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  @Test
  @DisplayName(
      "Should ask the full worker to make room when the only worker with a free place has already"
          + " failed the variant")
  void shouldAskTheFullWorkerToMakeRoomWhenTheOnlyWorkerWithAFreePlaceHasAlreadyFailed()
      throws Exception {
    var failing = playback.connectWorkerChoosingPauses(1);
    var session = playback.watching480p();
    var full = playback.connectWorkerChoosingPauses(1);
    playback.watching480p();
    var starts = new StartedJobAttempts(failing, full);

    try (var request = playback.requesting(session, "480p/segment0.m4s")) {
      reportFailed(failing, startedJobs(failing).getLast(), JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      starts.next().fail(JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
      var asked = starts.next();
      assertThat(asked.worker()).isSameAs(full);
      assertThat(asked.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);
      asked.store("segment0.m4s");

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  private StreamSession watchingACopyAboveLowerVariants(StartedJobAttempts starts)
      throws Exception {
    playback.announceTo(announced::add);
    NewViewers.ofACopyAboveLowerVariants(playback, UploadBudgetFixture.OFF).startOnAFreePlace();
    return playback.sessionOf(starts.next());
  }

  private BoundedTask<SegmentDelivery> switching(StreamSession session) {
    return playback.requesting(session, "1080p/segment1.m4s");
  }

  /** The job attempt fails, and another viewer takes its place before its player asks again. */
  private void loseThePlaceOf(VariantJob job, ReportingWorker worker) {
    reportFailed(worker, job, JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
    playback.watching480p();
  }

  private static String nameOf(String request) {
    return request.substring(request.indexOf('/') + 1);
  }
}
