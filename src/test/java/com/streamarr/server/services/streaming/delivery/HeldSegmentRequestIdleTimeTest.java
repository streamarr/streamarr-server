package com.streamarr.server.services.streaming.delivery;

import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.publishedByRunningJobAttempt;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.ServerSettingsFixture.defaultServerSettings;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.playbacksession.SessionReaper;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.services.streaming.streamsession.MediaSegmentPublicationListener;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Held Segment Request Idle Time Tests")
class HeldSegmentRequestIdleTimeTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final Duration SHORTEST_SESSION_TIMEOUT = Duration.ofSeconds(1);
  private static final String FIRST_VARIANT = "480p";
  private static final String SWITCHED_VARIANT = "1080p";
  private static final int DEFAULT_TRACK = 1;
  private static final int OTHER_TRACK = 2;
  private static final String MISSING_AUDIO =
      SegmentNames.storedAudioRenditionSegmentName(OTHER_TRACK, SegmentNames.mediaSegmentName(0));

  private final MutableClock frozenClock = new MutableClock();
  private final FakeTranscodeExecutor worker = new FakeTranscodeExecutor();
  private final FakeSegmentStore segmentStore = new FakeSegmentStore();
  private Clock clock = frozenClock;
  private StreamSession session;
  private SegmentDeliveryCoordinator coordinator;
  private MediaSegmentPublicationListener publications;
  private SessionReaper reaper;

  // The waits of a held request end in real time, so the sweeps here use the real clock too. The
  // stall deadline is 2.2 s: the stall threshold and a startup allowance of one segment.
  @Test
  @DisplayName(
      "Should give up on a held request after one replacement job attempt when the session timeout"
          + " passes before a job attempt stalls")
  void shouldGiveUpAfterOneReplacementWhenTheSessionTimeoutPassesBeforeAJobAttemptStalls()
      throws Exception {
    clock = Clock.systemUTC();
    startPlaying(
        encodeSession(),
        shortestSessionTimeout()
            .targetSegmentDuration(Duration.ofSeconds(1))
            .producerStallThreshold(Duration.ofMillis(1_200))
            .build());

    try (var request = requestVideo(StreamSession.defaultVariant(), 0)) {
      sweepUntilAnswered(request);

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(worker.getStartedTargets()).as("replacement job attempts").hasSize(1);
      assertThat(worker.stopCount(sessionId())).as("sweeps that stopped a job attempt").isZero();
    }
  }

  // Half of the 3 s session timeout is 1.5 s, so a wait of the whole timeout misses the bound.
  @Test
  @DisplayName(
      "Should count a held request as access again before the session timeout when nothing wakes it")
  void shouldCountAHeldRequestAsAccessBeforeTheSessionTimeoutWhenNothingWakesIt() {
    startPlaying(
        defaultSessionBuilder().build(),
        StreamingProperties.builder().sessionTimeout(Duration.ofSeconds(3)).build());

    try (var request = requestVideo(StreamSession.defaultVariant(), 0)) {
      awaitHeld(request);
      frozenClock.advance(Duration.ofMillis(1_500));

      await().atMost(Duration.ofMillis(2_500)).until(this::wasAccessedNow);
    }
  }

  @Test
  @DisplayName(
      "Should replace a job attempt at its stall deadline when the held request counted as access"
          + " before")
  void shouldReplaceAJobAttemptAtItsStallDeadlineWhenTheHeldRequestCountedAsAccessBefore() {
    startPlaying(
        encodeSession(),
        shortestSessionTimeout()
            .targetSegmentDuration(Duration.ofSeconds(1))
            .producerStallThreshold(Duration.ofMillis(200))
            .build());
    var stalled = activeJobAttemptId();

    try (var request = requestVideo(StreamSession.defaultVariant(), 0)) {
      awaitHeld(request);
      awaitTwoEarlyAccesses();
      assertThat(activeJobAttemptId()).as("before the stall deadline").isEqualTo(stalled);

      // The stall deadline is 1.2 s: the stall threshold and a startup allowance of one segment.
      frozenClock.advance(Duration.ofMillis(200));
      worker.awaitStartedTargetCount(1);
      awaitHeld(request);
      assertThat(activeJobAttemptId()).as("at the stall deadline").isNotEqualTo(stalled);
      assertThat(request.isDone()).isFalse();
    }
  }

  // The replacement job attempt starts at segment 0, where the audio is still missing, and has not
  // stored segment 0 of the video, so recovery of the video request would move it to segment 4.
  @Test
  @DisplayName(
      "Should deliver an earlier audio segment when a later video request counts as access while"
          + " both wait for the same replacement job attempt")
  void shouldDeliverAnEarlierAudioSegmentWhenALaterVideoRequestCountsAsAccessWhileBothWait()
      throws Exception {
    startPlaying(ladderSessionWithTwoAudioRenditions(), shortestSessionTimeout().build());
    uploadVideo(0, 3);
    storeDefaultAudioThrough(3);

    try (var audio = requestOtherAudio(0);
        var video = requestVideo(FIRST_VARIANT, 4)) {
      awaitHeld(audio);
      awaitHeld(video);
      segmentStore.holdReads(Set.of(MISSING_AUDIO));
      worker.markDead(sessionId(), FIRST_VARIANT);
      segmentStore.awaitHeldReaders(1);
      worker.awaitStartedRequestCount(2);
      awaitHeld(video);
      segmentStore.releaseReads(1);
      awaitHeld(audio);

      awaitTwoEarlyAccesses();

      assertThat(startedSegments()).containsExactly(0, 0);
      segmentStore.addSegment(sessionId(), MISSING_AUDIO, new byte[] {1});
      worker.heldSegmentRequests().wakeAudioRendition(sessionId(), OTHER_TRACK);
      assertThat(audio.await(BOUND)).isInstanceOf(SegmentDelivery.Ready.class);
    }
  }

  // Segments 4 to 6 of the left variant lead the viewer, at segment 3, by 18 s: 400 ms past the
  // low-water mark, so the request counts as access after the hold-back's release time.
  @Test
  @DisplayName(
      "Should send the worker no command when a held request counts as access before its job"
          + " attempt stalls")
  void shouldSendTheWorkerNoCommandWhenAHeldRequestCountsAsAccessBeforeItsJobAttemptStalls() {
    startPlaying(
        defaultLadderSessionBuilder().build(),
        shortestSessionTimeout()
            .holdBackLowWater(Duration.ofMillis(17_600))
            .holdBackHighWater(Duration.ofMillis(17_800))
            .build());
    uploadVideo(0, 3);
    assertThat(coordinator.deliver(sessionId(), FIRST_VARIANT, videoName(FIRST_VARIANT, 0)))
        .isInstanceOf(SegmentDelivery.Ready.class);

    try (var request = requestVideo(SWITCHED_VARIANT, 3)) {
      awaitHeld(request);
      uploadVideo(4, 6);
      var sent = worker.holdBacks();
      assertThat(sent.getLast().releaseAfterByJobAttempt().values())
          .containsExactly(Duration.ofMillis(400));

      awaitTwoEarlyAccesses();

      assertThat(worker.holdBacks()).isEqualTo(sent);
      assertThat(worker.yields()).isEmpty();
    }
  }

  private static StreamingProperties.StreamingPropertiesBuilder shortestSessionTimeout() {
    return StreamingProperties.builder().sessionTimeout(SHORTEST_SESSION_TIMEOUT);
  }

  // Nothing wakes a request here, so each access comes from a wait that ended. The second access
  // shows that all work after the first one is over.
  private void awaitTwoEarlyAccesses() {
    awaitEarlyAccess();
    awaitEarlyAccess();
  }

  private void awaitEarlyAccess() {
    frozenClock.advance(SHORTEST_SESSION_TIMEOUT.dividedBy(2));
    await().pollInterval(Duration.ofMillis(1)).atMost(BOUND).until(this::wasAccessedNow);
  }

  private boolean wasAccessedNow() {
    return session.getLastAccessedAt().equals(frozenClock.instant());
  }

  private void sweepUntilAnswered(BoundedTask<SegmentDelivery> request) {
    await()
        .pollInterval(Duration.ofMillis(50))
        .atMost(Duration.ofSeconds(15))
        .untilAsserted(() -> {
          reaper.reapSessions();
          assertThat(request.isDone())
              .as(
                  "answered, after %d started job attempts and %d sweeps that stopped one",
                  worker.getStartedRequests().size(), worker.stopCount(sessionId()))
              .isTrue();
        });
  }

  private BoundedTask<SegmentDelivery> requestVideo(String variantLabel, int segmentIndex) {
    return BoundedTask.start(() ->
        coordinator.deliver(sessionId(), variantLabel, videoName(variantLabel, segmentIndex)));
  }

  private static String videoName(String variantLabel, int segmentIndex) {
    return SegmentNames.storedSegmentName(
        variantLabel, SegmentNames.mediaSegmentName(segmentIndex));
  }

  private BoundedTask<SegmentDelivery> requestOtherAudio(int segmentIndex) {
    return BoundedTask.start(() ->
        coordinator.deliverAudioRendition(
            sessionId(), OTHER_TRACK, SegmentNames.mediaSegmentName(segmentIndex)));
  }

  private static void awaitHeld(BoundedTask<SegmentDelivery> request) {
    await()
        .pollInterval(Duration.ofMillis(1))
        .atMost(BOUND)
        .until(request::isAwaitingALatchWithDeadline);
  }

  private void uploadVideo(int firstSegmentIndex, int lastSegmentIndex) {
    for (var index = firstSegmentIndex; index <= lastSegmentIndex; index++) {
      var segmentName = videoName(FIRST_VARIANT, index);
      segmentStore.addSegment(sessionId(), segmentName, new byte[] {1});
      publishedByRunningJobAttempt(session, segmentName, worker)
          .ifPresent(publications::onMediaSegmentPublished);
      worker.heldSegmentRequests().wakeVariant(sessionId(), FIRST_VARIANT);
    }
  }

  private void storeDefaultAudioThrough(int lastSegmentIndex) {
    for (var index = 0; index <= lastSegmentIndex; index++) {
      segmentStore.addSegment(
          sessionId(),
          SegmentNames.storedAudioRenditionSegmentName(
              DEFAULT_TRACK, SegmentNames.mediaSegmentName(index)),
          new byte[] {1});
    }
  }

  private List<Integer> startedSegments() {
    return worker.getStartedRequests().stream().map(TranscodeRequest::startSequenceNumber).toList();
  }

  private UUID activeJobAttemptId() {
    return session
        .getHandle()
        .filter(handle -> handle.status() == TranscodeStatus.ACTIVE)
        .map(TranscodeHandle::attemptId)
        .orElseThrow();
  }

  private UUID sessionId() {
    return session.getSessionId();
  }

  // Each segment of an encode has the target duration.
  private static StreamSession encodeSession() {
    return defaultSessionBuilder().transcodeDecision(fullTranscodeDecision("h264")).build();
  }

  private static StreamSession ladderSessionWithTwoAudioRenditions() {
    return defaultLadderSessionBuilder()
        .transcodeDecision(
            fullTranscodeDecision("h264").toBuilder()
                .audioDelivery(
                    SessionAudioDelivery.Renditions.builder()
                        .defaultTrackStreamIndex(DEFAULT_TRACK)
                        .renditions(
                            List.of(
                                new AudioRendition(DEFAULT_TRACK, AudioDecision.stereoAac()),
                                new AudioRendition(OTHER_TRACK, AudioDecision.stereoAac())))
                        .replacementAudioTrackStreamIndexes(List.of())
                        .build())
                .build())
        .build();
  }

  private void startPlaying(StreamSession played, StreamingProperties properties) {
    session = played;
    var registry = new FakeRuntimeStreamSessionRegistry();
    var streamingService = new FakeCreatingStreamingService(registry);
    var meters = new SimpleMeterRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(worker)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(registry)
            .clock(clock)
            .seekPriorityClock(clock)
            .heldRequests(worker.heldSegmentRequests())
            .build();
    var lifecycle = rig.lifecycle();
    coordinator = rig.coordinator();
    publications = rig.mediaSegmentPublications();
    reaper =
        SessionReaper.builder()
            .streamingService(streamingService)
            .properties(properties)
            .producerLifecycle(lifecycle)
            .playbackSessionService(playbackServiceBuilder(streamingService).clock(clock).build())
            .serverSettings(defaultServerSettings())
            .segmentFolderSpace(() -> 1.0)
            .meterRegistry(meters)
            .containedFailures(new ContainedFailureMetrics(meters))
            .clock(clock)
            .build();
    registry.save(session);
    lifecycle.startFirstListedVariant(session);
  }
}
