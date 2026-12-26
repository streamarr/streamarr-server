package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.UploadBudgetFixture.replacingEveryCopy;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED;
import static com.streamarr.transcode.v1.PreemptionPolicy.PREEMPTION_POLICY_LEFT_VARIANT;
import static com.streamarr.transcode.v1.PreemptionPolicy.PREEMPTION_POLICY_NEVER;
import static com.streamarr.transcode.v1.VideoMode.VIDEO_MODE_COPY;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.remote.StartedJobAttempts.Started;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * An encode that plays in place of a copy to meet the upload budget (ADR 0104), on workers that
 * stop a left variant when the server asks them to make room (ADR 0089).
 */
@Tag("UnitTest")
@DisplayName("Encode in Place of a Copy on Full Workers Tests")
class EncodeInPlaceOfACopyOnFullWorkersTest {

  private static final Duration LONGEST_WAIT = Duration.ofSeconds(16);

  private final FakeWorkerPlayback playback = new FakeWorkerPlayback();
  private final NewViewers viewers = NewViewers.ofAnHdrCopy(playback, replacingEveryCopy());

  // The copy plays when no encode can start, so no left variant stops for the encode.
  @Test
  @DisplayName(
      "Should start the copy without asking the worker to make room when another viewer takes the"
          + " last place before the encode starts")
  void shouldStartTheCopyWithoutAskingForRoomWhenAnotherViewerTakesTheLastPlace() throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var overtaken = replacingEveryCopy(playback::watching480p);

    NewViewers.ofAnHdrCopy(playback, overtaken).startOnAFreePlace();

    assertThat(starts.next().variantLabel()).isEqualTo("480p");
    var copy = starts.next();
    assertThat(copiesVideo(copy)).isTrue();
    assertThat(copy.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_NEVER);
    assertThat(starts.notHandedOutIds()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should ask the worker to make room for the copy when no encode can start and the worker"
          + " refuses the copy")
  void shouldAskTheWorkerToMakeRoomForTheCopyWhenNoEncodeCanStart() throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    playback.watching480p();
    starts.next();
    viewers.startOnAFreePlace();
    var copy = starts.next();
    assertThat(copiesVideo(copy)).isTrue();

    try (var request = playback.requestingTheCopy(viewers.playing(), "segment0.m4s")) {
      copy.refuseCopy();
      var asked = starts.next();

      assertThat(copiesVideo(asked)).isTrue();
      assertThat(asked.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);
      asked.store("segment0.m4s");
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  @Test
  @DisplayName(
      "Should keep the encode when the full worker makes room for the player's next video request")
  void shouldKeepTheEncodeWhenTheFullWorkerMakesRoomForTheNextVideoRequest() throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var encode = playTheEncode(starts);
    var session = viewers.playing();
    loseThePlaceOf(encode, starts);

    try (var request = playback.requesting(session, nameIn(encode, "segment1.m4s"))) {
      var asked = starts.next();
      assertThat(asked.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);
      asked.store("segment1.m4s");

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(viewers.playing()).isSameAs(session);
      assertThat(starts.notHandedOutIds()).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should play the copy over the upload budget at once when every full worker refuses to make"
          + " room for the encode")
  void shouldPlayTheCopyAtOnceWhenEveryFullWorkerRefusesToMakeRoomForTheEncode() throws Exception {
    var starts =
        new StartedJobAttempts(
            playback.connectWorkerChoosingPauses(1), playback.connectWorkerChoosingPauses(1));
    var encode = playTheEncode(starts);
    playback.watching480p();
    starts.next();
    loseThePlaceOf(encode, starts);

    try (var request = playback.requesting(viewers.playing(), nameIn(encode, "segment1.m4s"))) {
      var first = starts.next();
      first.refuse();
      var second = starts.next();
      second.refuse();

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(second.worker()).isNotSameAs(first.worker());
      assertThatTheCopyPlays(starts);
    }
  }

  @Test
  @DisplayName(
      "Should play the copy over the upload budget and stop the encode's unanswered start when the"
          + " worker does not make room within 16 s")
  void shouldPlayTheCopyAndStopTheUnansweredStartWhenTheWorkerDoesNotMakeRoomInTime()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var encode = playTheEncode(starts);
    var session = viewers.playing();
    loseThePlaceOf(encode, starts);

    try (var request = playback.requesting(session, nameIn(encode, "segment1.m4s"))) {
      var asked = starts.next();
      playback.clock().advance(LONGEST_WAIT);
      playback.wake(session);

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThatTheCopyPlays(starts);
      assertThatTheWorkerStopped(asked, starts);
    }
  }

  @Test
  @DisplayName(
      "Should stop the encode's unanswered start when the player rejects the encode while the"
          + " worker may make room for it")
  void shouldStopTheUnansweredStartWhenThePlayerRejectsTheEncodeDuringTheWait() throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var encode = playTheEncode(starts);
    loseThePlaceOf(encode, starts);

    try (var _ = playback.requesting(viewers.playing(), nameIn(encode, "segment1.m4s"))) {
      var asked = starts.next();

      viewers.rejectWhatPlays();

      assertThatTheCopyPlays(starts);
      assertThatTheWorkerStopped(asked, starts);
    }
  }

  // Without a media segment of its own, the player has nothing to lose with the encode.
  @ParameterizedTest(name = "for the {0}")
  @MethodSource("requestsBeforeTheFirstMediaSegment")
  @DisplayName(
      "Should play the copy at once without asking the worker to make room when it refused the"
          + " encode before the player's first media-segment request")
  void shouldPlayTheCopyWithoutAskingForRoomWhenTheWorkerRefusedTheEncodeBeforeAnyMediaRequest(
      FirstRequest firstRequest) throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    viewers.startOnAFreePlace();
    var encode = starts.next();
    encode.refuse();

    try (var request = firstRequest.of(playback, viewers.playing(), encode)) {
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThatTheCopyPlays(starts);
    }
  }

  @FunctionalInterface
  private interface FirstRequest {
    BoundedTask<SegmentDelivery> of(
        FakeWorkerPlayback playback, StreamSession session, Started encode);
  }

  private static Stream<Named<FirstRequest>> requestsBeforeTheFirstMediaSegment() {
    return Stream.of(
        Named.of(
            "encode's initialization segment",
            (playback, session, encode) ->
                playback.startRequest(session, nameIn(encode, "init.mp4"))),
        Named.of(
            "audio's initialization segment",
            (playback, session, _) -> playback.startAudioRequest(session, 1, "init.mp4")));
  }

  @Test
  @DisplayName(
      "Should ask the worker to make room for the player's first media segment when it refused the"
          + " encode")
  void shouldAskTheWorkerToMakeRoomForTheFirstMediaSegmentWhenItRefusedTheEncode()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    viewers.startOnAFreePlace();
    var encode = starts.next();
    var session = viewers.playing();
    encode.refuse();

    try (var request = playback.requesting(session, nameIn(encode, "segment0.m4s"))) {
      var asked = starts.next();
      assertThat(asked.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);
      asked.store("segment0.m4s");

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(viewers.playing()).isSameAs(session);
    }
  }

  @Test
  @DisplayName(
      "Should play the copy over the upload budget without asking the worker to make room when an"
          + " audio request finds it full")
  void shouldPlayTheCopyWithoutAskingForRoomWhenAnAudioRequestFindsTheWorkerFull()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var encode = playTheEncode(starts);
    loseThePlaceOf(encode, starts);

    try (var request = playback.startAudioRequest(viewers.playing(), 1, "segment1.m4s")) {
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThatTheCopyPlays(starts);
    }
  }

  @Test
  @DisplayName(
      "Should keep the encode when the worker stopped its left variant to make room while a request"
          + " waited for that variant")
  void shouldKeepTheEncodeWhenItsLeftVariantMadeRoomWhileARequestWaitedForIt() throws Exception {
    var worker = playback.connectWorkerChoosingPauses(2);
    var starts = new StartedJobAttempts(worker);
    var left = playTheEncode(starts);
    var session = viewers.playing();

    try (var held = playback.requesting(session, nameIn(left, "segment1.m4s"));
        var _ = switchToAnotherVariant(session, left)) {
      starts.next().reportStarted();

      worker.reportStoppedToMakeRoom(left.jobAttemptId());

      assertThat(held.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(viewers.playing()).isSameAs(session);
      assertThat(starts.notHandedOutIds()).isEmpty();
    }
  }

  // The worker chose the left variant before it learned that the player had returned to it.
  @Test
  @DisplayName(
      "Should ask the full worker for room and keep the encode when it stopped the variant to make"
          + " room after the player returned to it")
  void shouldKeepTheEncodeWhenItsVariantMadeRoomAfterThePlayerReturnedToIt() throws Exception {
    var worker = playback.connectWorkerChoosingPauses(2);
    var starts = new StartedJobAttempts(worker);
    var left = playTheEncode(starts);
    var session = viewers.playing();
    try (var _ = switchToAnotherVariant(session, left)) {
      starts.next().reportStarted();
    }

    try (var returning = playback.requesting(session, nameIn(left, "segment1.m4s"))) {
      worker.reportStoppedToMakeRoom(left.jobAttemptId());
      starts.next().refuse();
      var asked = starts.next();
      assertThat(asked.variantLabel()).isEqualTo(left.variantLabel());
      assertThat(asked.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);
      asked.store("segment1.m4s");

      assertThat(returning.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(viewers.playing()).isSameAs(session);
    }
  }

  /** The player of a new viewer has received the encode's first media segment. */
  private Started playTheEncode(StartedJobAttempts starts) throws Exception {
    viewers.startOnAFreePlace();
    var encode = starts.next();
    assertThat(copiesVideo(encode)).isFalse();
    assertThat(encode.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_NEVER);
    try (var request = playback.requesting(viewers.playing(), nameIn(encode, "segment0.m4s"))) {
      encode.store("segment0.m4s");
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }

    return encode;
  }

  /** The job attempt fails, and another viewer takes its place before its player asks again. */
  private void loseThePlaceOf(Started encode, StartedJobAttempts starts) {
    encode.fail(JOB_ATTEMPT_FAILURE_TRANSCODE_FAILED);
    playback.watching480p();
    starts.next();
  }

  private BoundedTask<SegmentDelivery> switchToAnotherVariant(StreamSession session, Started left) {
    var other =
        session.getVariants().stream()
            .map(variant -> variant.label())
            .filter(label -> !label.equals(left.variantLabel()))
            .findFirst()
            .orElseThrow();
    return playback.requesting(session, other + "/segment1.m4s");
  }

  private void assertThatTheCopyPlays(StartedJobAttempts starts) {
    var copy = starts.next();
    assertThat(copiesVideo(copy)).isTrue();
    assertThat(copy.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_NEVER);
    assertThat(viewers.playing().getStreamSessionId()).isEqualTo(copy.streamSessionId());
    assertThat(starts.notHandedOutIds()).isEmpty();
  }

  private static void assertThatTheWorkerStopped(Started unanswered, StartedJobAttempts starts) {
    assertThat(starts.stopped()).containsExactly(unanswered.jobAttemptId());
    unanswered.reportStarted();
    assertThat(unanswered.canStore("segment1.m4s")).isFalse();
  }

  private static boolean copiesVideo(Started started) {
    return started.command().getJob().getDecision().getVideo().getMode() == VIDEO_MODE_COPY;
  }

  private static String nameIn(Started started, String segmentName) {
    return started.variantLabel() + "/" + segmentName;
  }
}
