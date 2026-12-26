package com.streamarr.server.services.streaming.delivery;

import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.publishedByRunningJobAttempt;
import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.reportProgressBefore;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.keyframesAt;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.ServerSettingsFixture.defaultServerSettings;
import static com.streamarr.server.fixtures.StoredSegments.bytes;
import static com.streamarr.server.fixtures.StreamSessionFixture.copySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fakes.MutableNanoClock;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.playbacksession.SessionReaper;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.services.streaming.streamsession.MediaSegmentPublicationListener;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Held Segment Request Idle Time Tests")
class HeldSegmentRequestIdleTimeTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final String ONLY_VARIANT = StreamSession.defaultVariant();
  private static final String FIRST_VARIANT = "480p";
  private static final String SWITCHED_VARIANT = "1080p";
  private static final int DEFAULT_TRACK = 1;
  private static final int OTHER_TRACK = 2;
  private static final String FIRST_SEGMENT = videoName(ONLY_VARIANT, 0);
  private static final String MISSING_AUDIO =
      SegmentNames.storedAudioRenditionSegmentName(OTHER_TRACK, SegmentNames.mediaSegmentName(0));

  // A wait ends in real time, but only a test moves this clock, so no sweep races a late thread.
  private final MutableClock clock = new MutableClock();
  // Only a request's own thread moves this one, while it records an access. A late test thread
  // therefore never changes how long the request still waits.
  private final MutableNanoClock waited = new MutableNanoClock();
  private final FakeTranscodeExecutor worker = new FakeTranscodeExecutor();
  private final FakeSegmentStore segmentStore = new FakeSegmentStore();
  // Each runs once around the next access of its time, on the thread that records the access.
  private final Map<Instant, Runnable> beforeAccessAt = new ConcurrentHashMap<>();
  private final Map<Instant, Runnable> afterAccessAt = new ConcurrentHashMap<>();
  private final FakeRuntimeStreamSessionRegistry registry =
      new FakeRuntimeStreamSessionRegistry() {
        @Override
        public void touch(StreamSessionRegistration registration, Instant accessedAt) {
          Optional.ofNullable(beforeAccessAt.remove(accessedAt)).ifPresent(Runnable::run);
          super.touch(registration, accessedAt);
          Optional.ofNullable(afterAccessAt.remove(accessedAt)).ifPresent(Runnable::run);
        }
      };
  private StreamSession session;
  private ProducerLifecycleService lifecycle;
  private SegmentDeliveryCoordinator coordinator;
  private MediaSegmentPublicationListener publications;
  private SessionReaper reaper;

  @Test
  @DisplayName(
      "Should give up on a held request after one replacement attempt when the session timeout"
          + " passes before a job attempt stalls")
  void shouldGiveUpAfterOneReplacementAttemptWhenTheSessionTimeoutPassesBeforeAJobAttemptStalls()
      throws Exception {
    var stallDeadline = Duration.ofMillis(2_200);
    startPlaying(encodeSession(), propertiesWith(Duration.ofSeconds(1), stallDeadline));

    try (var request = requestVideo(ONLY_VARIANT, 0)) {
      sweepThenReachTheStallDeadline(request);
      worker.awaitStartedTargetCount(1);
      sweepThenReachTheStallDeadline(request);

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(worker.getStartedTargets()).as("replacement attempts").hasSize(1);
      assertThat(worker.stopCount(sessionId())).as("sweeps that stopped a job attempt").isZero();
    }
  }

  // The job attempt stalls after 2.2 s. The sweep comes at 2 s, when the stream session is idle
  // unless the request counted as access during its wait: the store holds the next look.
  private void sweepThenReachTheStallDeadline(BoundedTask<SegmentDelivery> request) {
    awaitHeld(request);
    segmentStore.holdReads(Set.of(FIRST_SEGMENT));
    awaitAccessAfter(Duration.ofSeconds(2));
    reaper.reapSessions();
    clock.advance(Duration.ofMillis(200));
    segmentStore.awaitHeldReaders(1);
    segmentStore.releaseReads(1);
  }

  // The stall deadline comes before the whole session timeout, and the store holds the next look,
  // so only a wait that ends before the stall deadline can count as access.
  @Test
  @DisplayName(
      "Should count a held request as access again before the session timeout when nothing wakes it")
  void shouldCountAHeldRequestAsAccessBeforeTheSessionTimeoutWhenNothingWakesIt() {
    startPlaying(encodeSession(), propertiesWith(Duration.ofSeconds(2), Duration.ofMillis(1_800)));

    try (var request = requestVideo(ONLY_VARIANT, 0)) {
      awaitHeld(request);
      segmentStore.holdReads(Set.of(FIRST_SEGMENT));

      awaitAccessAfter(Duration.ofSeconds(1));
    }
  }

  @Test
  @DisplayName(
      "Should count a held request as access every 30 s before a stall deadline of 100 s when the"
          + " first segment lasts 90 s at the default settings")
  void shouldCountAsAccessBeforeTheStallDeadlineWhenTheFirstSegmentLasts90SecondsByDefault() {
    startPlaying(sessionWithAFirstSegmentOf90Seconds(), StreamingProperties.builder().build());

    lifecycle.recoverResolved(
        lifecycle.prepareRequestedVariant(reg(sessionId()), ONLY_VARIANT, FIRST_SEGMENT));

    assertThat(lifecycle.timeBetweenAccesses()).isEqualTo(Duration.ofSeconds(30));
    // The 10 s stall threshold after the 90 s that the first segment may take.
    assertThat(lifecycle.timeUntilStall(session.getRegistration(), ONLY_VARIANT))
        .isEqualTo(Duration.ofSeconds(100));
  }

  // One access comes at 1 s. A wait that goes past the stall deadline would count as access again
  // at 1.8 s, before the next look.
  @Test
  @DisplayName(
      "Should replace a job attempt at its stall deadline when the held request counted as access"
          + " before")
  void shouldReplaceAJobAttemptAtItsStallDeadlineWhenTheHeldRequestCountedAsAccessBefore() {
    startPlaying(encodeSession(), propertiesWith(Duration.ofSeconds(2), Duration.ofMillis(1_800)));
    var stalled = activeJobAttemptId();

    try (var request = requestVideo(ONLY_VARIANT, 0)) {
      awaitHeld(request);
      segmentStore.holdReads(Set.of(FIRST_SEGMENT));
      awaitAccessAfter(Duration.ofSeconds(1));
      var accessedAt = session.getLastAccessedAt();
      clock.advance(Duration.ofMillis(800));

      segmentStore.awaitHeldReaders(1);
      assertThat(session.getLastAccessedAt()).as("last access").isEqualTo(accessedAt);
      assertThat(activeJobAttemptId()).as("before recovery").isEqualTo(stalled);

      segmentStore.releaseReads(1);
      worker.awaitStartedTargetCount(1);
      awaitHeld(request);
      assertThat(activeJobAttemptId()).as("after recovery").isNotEqualTo(stalled);
      assertThat(request.isDone()).isFalse();
    }
  }

  // Recording the access uses up the time until the stall deadline. The next park of the request
  // tells the held look, which has no deadline, from another wait, which has one.
  @Test
  @DisplayName(
      "Should look for the segment without another wait when recording an access lasts past the"
          + " stall deadline")
  void shouldLookWithoutAnotherWaitWhenRecordingAnAccessLastsPastTheStallDeadline() {
    var stallDeadline = Duration.ofMillis(2_200);
    startPlaying(encodeSession(), propertiesWith(Duration.ofSeconds(2), stallDeadline));
    var startedAt = clock.instant();

    try (var request = requestVideo(ONLY_VARIANT, 0)) {
      awaitHeld(request);
      segmentStore.holdReads(Set.of(FIRST_SEGMENT));
      var slowAccess = new CompletableFuture<Void>();
      beforeAccessAt.put(
          startedAt,
          () -> {
            clock.advance(stallDeadline);
            waited.advance(stallDeadline);
            slowAccess.complete(null);
          });
      assertThat(slowAccess).as("slow access").succeedsWithin(BOUND);

      awaitParkedAtALatch(request);
      assertThat(request.isAwaitingALatchWithDeadline()).as("waits again").isFalse();
      segmentStore.awaitHeldReaders(1);
      assertThat(session.getLastAccessedAt()).as("last access").isEqualTo(startedAt);
    }
  }

  // The earlier request reads the time at 1.990 s and writes it after the restart at 2.070 s. At
  // 4.001 s that is more than the session timeout ago, and the restart is not.
  @Test
  @DisplayName(
      "Should keep the new job attempt running when an earlier request records its access after"
          + " the stream session restarts under the same ID")
  void shouldKeepTheNewJobAttemptWhenAnEarlierRequestRecordsItsAccessAfterARestart()
      throws Exception {
    clock.advance(Duration.ofMillis(990));
    startPlaying(encodeSession(), propertiesWith(Duration.ofSeconds(2), Duration.ofMillis(1_800)));

    try (var request = requestVideo(ONLY_VARIANT, 0)) {
      awaitHeld(request);
      beforeAccessAt.put(
          clock.instant().plusSeconds(1),
          () -> {
            clock.advance(Duration.ofMillis(80));
            restartTheStreamSession();
            segmentStore.addSegment(session.getRegistration(), FIRST_SEGMENT, new byte[] {1});
          });
      clock.advance(Duration.ofSeconds(1));
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.SessionEnded.class);

      clock.advance(Duration.ofMillis(1_931));
      reaper.reapSessions();

      assertThat(worker.isRunning(session.getRegistration(), ONLY_VARIANT)).isTrue();
      assertThat(bytes(coordinator.deliver(session.getRegistration(), ONLY_VARIANT, FIRST_SEGMENT)))
          .containsExactly(1);
    }
  }

  private void restartTheStreamSession() {
    var restarted =
        encodeSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(sessionId()))
            .build();
    registry.remove(session.getRegistration());
    coordinator.wakeHeldRequests(session.getRegistration());
    worker.stopAndForgetFailures(session.getRegistration());
    coordinator.forgetSession(session.getRegistration());
    register(restarted);
  }

  // The replacement attempt starts at segment 0, where the audio is still missing, and has not
  // stored segment 0 of the video, so recovery of the video request would move it to segment 4.
  @Test
  @DisplayName(
      "Should deliver an earlier audio segment when a later video request counts as access while"
          + " both wait for the same replacement attempt")
  void shouldDeliverAnEarlierAudioSegmentWhenALaterVideoRequestCountsAsAccessWhileBothWait()
      throws Exception {
    startPlaying(ladderSessionWithTwoAudioRenditions(), shortSessionTimeout().build());
    uploadVideo(0, 3);
    storeDefaultAudioThrough(3);

    try (var audio = requestOtherAudio(0)) {
      awaitHeld(audio);
      try (var video = requestVideo(FIRST_VARIANT, 4)) {
        awaitHeld(video);
        endTheJobAttemptAndHoldTheAudioRequestsLook(video);

        awaitAccessAndNextWait(video);
        assertThat(startedSegments()).containsExactly(0, 0);

        segmentStore.releaseReads(1);
        awaitHeld(audio);
        segmentStore.addSegment(reg(sessionId()), MISSING_AUDIO, new byte[] {1});
        worker.heldSegmentRequests().wakeAudioRendition(reg(sessionId()), OTHER_TRACK);
        assertThat(bytes(audio.await(BOUND))).containsExactly(1);
      }
    }
  }

  // While the audio request cannot look, only the video request recovers and counts as access.
  private void endTheJobAttemptAndHoldTheAudioRequestsLook(BoundedTask<SegmentDelivery> video) {
    segmentStore.holdReads(Set.of(MISSING_AUDIO));
    worker.markDead(sessionId(), FIRST_VARIANT);
    segmentStore.awaitHeldReaders(1);
    worker.awaitStartedRequestCount(2);
    awaitHeld(video);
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
        shortSessionTimeout()
            .holdBackLowWater(Duration.ofMillis(17_600))
            .holdBackHighWater(Duration.ofMillis(17_800))
            .build());
    uploadVideo(0, 3);
    assertThat(
            bytes(
                coordinator.deliver(reg(sessionId()), FIRST_VARIANT, videoName(FIRST_VARIANT, 0))))
        .containsExactly(1);

    try (var request = requestVideo(SWITCHED_VARIANT, 3)) {
      awaitHeld(request);
      uploadVideo(4, 6);
      var sent = worker.holdBacks();
      assertThat(sent.getLast().releaseAfterByJobAttempt().values())
          .containsExactly(Duration.ofMillis(400));

      awaitAccessAndNextWait(request);

      assertThat(worker.holdBacks()).isEqualTo(sent);
      assertThat(worker.yields()).isEmpty();
    }
  }

  private static StreamingProperties.StreamingPropertiesBuilder shortSessionTimeout() {
    return StreamingProperties.builder().sessionTimeout(Duration.ofSeconds(1));
  }

  // The first segment of an encode adds its 1 s to the stall threshold.
  private static StreamingProperties propertiesWith(
      Duration sessionTimeout, Duration stallDeadline) {
    var segmentDuration = Duration.ofSeconds(1);
    return StreamingProperties.builder()
        .sessionTimeout(sessionTimeout)
        .targetSegmentDuration(segmentDuration)
        .producerStallThreshold(stallDeadline.minus(segmentDuration))
        .build();
  }

  // The request waits again only when all the work that follows its access is over.
  private void awaitAccessAndNextWait(BoundedTask<SegmentDelivery> request) {
    awaitAccessAfter(Duration.ofMillis(500));
    awaitHeld(request);
  }

  private void awaitAccessAfter(Duration duration) {
    var recorded = new CompletableFuture<Void>();
    afterAccessAt.put(
        clock.instant().plus(duration),
        () -> {
          waited.advance(duration);
          recorded.complete(null);
        });
    clock.advance(duration);
    assertThat(recorded).as("access after %s", duration).succeedsWithin(BOUND);
    assertThat(session.getLastAccessedAt()).isEqualTo(clock.instant());
  }

  private BoundedTask<SegmentDelivery> requestVideo(String variantLabel, int segmentIndex) {
    return BoundedTask.start(() ->
        coordinator.deliver(reg(sessionId()), variantLabel, videoName(variantLabel, segmentIndex)));
  }

  private static String videoName(String variantLabel, int segmentIndex) {
    return SegmentNames.storedSegmentName(
        variantLabel, SegmentNames.mediaSegmentName(segmentIndex));
  }

  private BoundedTask<SegmentDelivery> requestOtherAudio(int segmentIndex) {
    return BoundedTask.start(() ->
        coordinator.deliverAudioRendition(
            reg(sessionId()), OTHER_TRACK, SegmentNames.mediaSegmentName(segmentIndex)));
  }

  private static void awaitHeld(BoundedTask<SegmentDelivery> request) {
    await()
        .pollInterval(Duration.ofMillis(1))
        .atMost(BOUND)
        .until(request::isAwaitingALatchWithDeadline);
  }

  private static void awaitParkedAtALatch(BoundedTask<SegmentDelivery> request) {
    await()
        .pollInterval(Duration.ofMillis(1))
        .atMost(BOUND)
        .until(() ->
            request.isAwaitingALatchWithDeadline() || request.isAwaitingALatchWithoutDeadline());
  }

  private void uploadVideo(int firstSegmentIndex, int lastSegmentIndex) {
    for (var index = firstSegmentIndex; index <= lastSegmentIndex; index++) {
      var segmentName = videoName(FIRST_VARIANT, index);
      var publication = publishedByRunningJobAttempt(session, segmentName, worker);
      publication.ifPresent(upload -> reportProgressBefore(upload, lifecycle));
      segmentStore.addSegment(reg(sessionId()), segmentName, new byte[] {1});
      publication.ifPresent(publications::onMediaSegmentPublished);
      worker.heldSegmentRequests().wakeVariant(reg(sessionId()), FIRST_VARIANT);
    }
  }

  private void storeDefaultAudioThrough(int lastSegmentIndex) {
    for (var index = 0; index <= lastSegmentIndex; index++) {
      segmentStore.addSegment(
          reg(sessionId()),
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
    return session.getStreamSessionId();
  }

  private static StreamSession encodeSession() {
    return encodeSessionBuilder().build();
  }

  private static StreamSession.StreamSessionBuilder encodeSessionBuilder() {
    return defaultSessionBuilder().transcodeDecision(fullTranscodeDecision("h264"));
  }

  private static StreamSession sessionWithAFirstSegmentOf90Seconds() {
    return copySessionBuilder(
            defaultProbeBuilder()
                .duration(Duration.ofSeconds(102))
                .keyframes(
                    keyframesAt(Duration.ZERO, Duration.ofSeconds(90), Duration.ofSeconds(96)))
                .build())
        .build();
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
    var streamingService = new FakeCreatingStreamingService(registry);
    var meters = new SimpleMeterRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(worker)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(registry)
            .clock(clock)
            .jobAttemptPauserClock(clock)
            .nanoClock(waited)
            .heldRequests(worker.heldSegmentRequests())
            .build();
    lifecycle = rig.lifecycle();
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
    register(played);
  }

  private void register(StreamSession started) {
    session = started;
    session.setLastAccessedAt(clock.instant());
    registry.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
  }
}
