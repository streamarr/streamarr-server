package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.transcode.v1.PreemptionPolicy.PREEMPTION_POLICY_LEFT_VARIANT;
import static com.streamarr.transcode.v1.PreemptionPolicy.PREEMPTION_POLICY_NEVER;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Where a start begins after a worker refused it. A refusal lets every waiting request look again,
 * and each test holds one of them so that the request for the later media segment looks first.
 */
@Tag("UnitTest")
@DisplayName("Earliest Waiting Segment Tests")
class EarliestWaitingSegmentTest {

  private final FakeWorkerPlayback playback = new FakeWorkerPlayback();

  @Test
  @DisplayName(
      "Should deliver both media segments from one start when the only worker makes room for a new"
          + " viewer")
  void shouldDeliverBothSegmentsFromOneStartWhenTheOnlyWorkerMakesRoomForANewViewer()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));

    assertThatOneStartDeliversBothSegments(starts, playback.watching480p());
  }

  @Test
  @DisplayName(
      "Should deliver both media segments from one start when an initialization request started the"
          + " job attempt that the only worker refused")
  void shouldDeliverBothSegmentsFromOneStartWhenAnInitRequestStartedTheRefusedJobAttempt()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var session = playback.startedAgain();
    try (var init = playback.requesting(session, "480p/init.mp4")) {
      playback.holdAtTheNextLook(init);

      assertThatOneStartDeliversBothSegments(starts, session);
    }
  }

  private void assertThatOneStartDeliversBothSegments(
      StartedJobAttempts starts, StreamSession session) throws Exception {
    try (var earlier = playback.requesting(session, "480p/segment0.m4s");
        var later = playback.requesting(session, "480p/segment1.m4s")) {
      playback.holdAtTheNextLook(earlier);
      starts.next().refuse();
      var asked = starts.next();
      playback.forgetWait(earlier);
      playback.letLook(earlier);
      playback.awaitWaiting(earlier);

      assertThat(asked.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_LEFT_VARIANT);
      assertThat(starts.stopped()).isEmpty();
      asked.store("segment0.m4s");
      asked.store("segment1.m4s");
      assertThat(earlier.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(later.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
      assertThat(starts.notHandedOutIds()).isEmpty();
    }
  }

  @Test
  @DisplayName("Should try the next worker from the earlier media segment when one worker refused")
  void shouldTryTheNextWorkerFromTheEarlierSegmentWhenOneWorkerRefused() throws Exception {
    var starts =
        new StartedJobAttempts(
            playback.connectWorkerChoosingPauses(1), playback.connectWorkerChoosingPauses(1));
    var session = playback.watching480p();
    try (var earlier = playback.requesting(session, "480p/segment0.m4s");
        var _ = playback.requesting(session, "480p/segment1.m4s")) {
      playback.holdAtTheNextLook(earlier);

      starts.next().refuse();
      var next = starts.next();

      assertThat(next.preemptionPolicy()).isEqualTo(PREEMPTION_POLICY_NEVER);
      assertThat(next.firstSegment()).isZero();
    }
  }

  @Test
  @DisplayName(
      "Should start at the earlier media segment when only an audio rendition's request waits for"
          + " it")
  void shouldStartAtTheEarlierSegmentWhenOnlyAnAudioRenditionsRequestWaitsForIt() throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var session = playback.watching480p();
    try (var audio = playback.requestingAudio(session, 1, "segment0.m4s");
        var _ = playback.requesting(session, "480p/segment1.m4s")) {
      playback.holdAtTheNextLook(audio);

      starts.next().refuse();

      assertThat(starts.next().firstSegment()).isZero();
    }
  }

  // The audio rendition's request named 480p, the variant that the player requested then.
  @Test
  @DisplayName(
      "Should start the new variant at the earlier media segment when an audio rendition's request"
          + " from before the switch waits for it")
  void shouldStartTheNewVariantAtTheEarlierSegmentWhenAnAudioRequestFromBeforeTheSwitchWaits()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(2));
    var session = playback.watching480p();
    starts.next();
    try (var audio = playback.requestingAudio(session, 1, "segment0.m4s")) {
      playback.holdAtTheNextLook(audio);
      try (var _ = playback.requesting(session, "1080p/segment1.m4s")) {
        starts.next().refuse();
        var asked = starts.next();

        assertThat(asked.variantLabel()).isEqualTo("1080p");
        assertThat(asked.firstSegment()).isZero();
      }
    }
  }

  @Test
  @DisplayName("Should start at the later media segment when the request for the earlier one ended")
  void shouldStartAtTheLaterSegmentWhenTheRequestForTheEarlierOneEnded() throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var session = playback.watching480p();
    var earlier = playback.requesting(session, "480p/segment0.m4s");
    try (var _ = playback.requesting(session, "480p/segment1.m4s")) {
      earlier.close();

      starts.next().refuse();

      assertThat(starts.next().firstSegment()).isOne();
    }
  }

  @Test
  @DisplayName("Should start at the later media segment when the earlier one is stored")
  void shouldStartAtTheLaterSegmentWhenTheEarlierOneIsStored() throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var session = playback.watching480p();
    try (var earlier = playback.requesting(session, "480p/segment0.m4s");
        var _ = playback.requesting(session, "480p/segment1.m4s")) {
      playback.holdAtTheNextLook(earlier);
      playback.storeWithoutAWake(session, "480p/segment0.m4s");

      starts.next().refuse();

      assertThat(starts.next().firstSegment()).isOne();
    }
  }

  @Test
  @DisplayName(
      "Should start where the player seeks to when a request for a media segment far before it"
          + " still waits")
  void shouldStartWhereThePlayerSeeksToWhenARequestFarBeforeItStillWaits() throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var session = playback.watching480p();
    try (var beforeTheSeek = playback.requesting(session, "480p/segment0.m4s")) {
      starts.next();
      playback.holdAtTheNextLook(beforeTheSeek);
      try (var _ = playback.requesting(session, "480p/segment100.m4s")) {
        starts.next().refuse();

        assertThat(starts.next().firstSegment()).isEqualTo(100);
      }
    }
  }

  // ADR 0019: a replacement attempt never starts past the newest positioning request's segment.
  @Test
  @DisplayName(
      "Should start where the player seeks to when that request ended and one for the next media"
          + " segment waits")
  void shouldStartWhereThePlayerSeeksToWhenThatRequestEndedAndTheNextSegmentsRequestWaits()
      throws Exception {
    var starts = new StartedJobAttempts(playback.connectWorkerChoosingPauses(1));
    var session = playback.watching480p();
    starts.next();
    var seek = playback.requesting(session, "480p/segment100.m4s");
    try (var _ = playback.requesting(session, "480p/segment101.m4s")) {
      seek.close();

      starts.next().refuse();

      assertThat(starts.next().firstSegment()).isEqualTo(100);
    }
  }
}
