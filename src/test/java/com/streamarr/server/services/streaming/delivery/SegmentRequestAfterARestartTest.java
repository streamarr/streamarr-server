package com.streamarr.server.services.streaming.delivery;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.ViewerPosition;
import com.streamarr.server.domain.streaming.ViewerStatus;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.PausingMutexFactory;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.services.streaming.streamsession.EndedStarts;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A segment request names the start of the stream session that it found (ADR 0129). After that
 * start ended, the request ends too, and the start that runs now never notices it.
 */
@Tag("UnitTest")
@DisplayName("Segment Request After A Restart Tests")
class SegmentRequestAfterARestartTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final int DEFAULT_TRACK = 1;
  private static final int OTHER_TRACK = 2;
  private static final StreamingProperties PROPERTIES =
      StreamingProperties.builder()
          .targetSegmentDuration(Duration.ofSeconds(6))
          .sessionTimeout(Duration.ofSeconds(60))
          .build();

  private enum Requested {
    VIDEO,
    AUDIO_RENDITION
  }

  private final FakeTranscodeExecutor workers = new FakeTranscodeExecutor();
  private final FakeSegmentStore segments = new FakeSegmentStore();
  private final PausingMutexFactory mutexes = new PausingMutexFactory();
  private final FakeRuntimeStreamSessionRegistry registry = new FakeRuntimeStreamSessionRegistry();
  private final UUID streamSessionId = UUID.randomUUID();
  private SegmentDeliveryCoordinator coordinator;
  private ProducerLifecycleService lifecycle;
  private StreamSessionService streaming;

  @BeforeEach
  void setUp() {
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(workers)
            .segmentStore(segments)
            .properties(PROPERTIES)
            .runtimeRegistry(registry)
            .sessionMutex(mutexes)
            .heldRequests(workers.heldSegmentRequests())
            .build();
    coordinator = rig.coordinator();
    lifecycle = rig.lifecycle();
    streaming =
        streamSessionServiceBuilder()
            .connectedWorkers(workers)
            .segmentStore(segments)
            .properties(PROPERTIES)
            .authorityGate(new FakePlaybackAuthorityGate())
            .runtimeRegistry(registry)
            .producerLifecycle(lifecycle)
            .deliveryCoordinator(coordinator)
            .unservedSegments(rig.unservedSegments())
            .build();
  }

  // The restart comes between the second look into the store and the look at the job attempt.
  @ParameterizedTest(name = "{0}")
  @EnumSource(Requested.class)
  @DisplayName(
      "Should end a held request and leave the restarted stream session as it is when the stream"
          + " session starts again before the request looks at its job attempt")
  void shouldEndAHeldRequestAndLeaveTheRestartAsItIsWhenTheStreamSessionStartsAgain(
      Requested requested) throws Exception {
    var ended = started();
    play(ended);

    var restarted = new AtomicReference<StreamSession>();
    var playing = new AtomicReference<TranscodeHandle>();
    segments.afterNextMiss(() -> {
      segments.afterNextMiss(() -> {
        restarted.set(startAgain());
        playing.set(play(restarted.get()));
        restarted.get().setLastAccessedAt(Instant.EPOCH);
      });
      wake(requested, ended);
    });

    try (var request = request(requested, ended, 5)) {
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.SessionEnded.class);
      assertThat(restarted.get().getVariantHandle("480p")).contains(playing.get());
      assertThat(restarted.get().getLastAccessedAt()).isEqualTo(Instant.EPOCH);
    }
  }

  // One minute of media has the segments 0 to 9. The restart stored one more, as media that
  // outlasts
  // its probed duration does.
  @ParameterizedTest(name = "{0}")
  @EnumSource(Requested.class)
  @DisplayName(
      "Should serve the restarted stream session's segments up to the end of its media only to its"
          + " own requests")
  void shouldServeTheRestartsSegmentsUpToTheEndOfItsMediaOnlyToItsOwnRequests(Requested requested)
      throws Exception {
    var ended = started(oneMinuteOfMedia());
    streaming.endStreamSession(ended.getRegistration());
    var restarted = started(oneMinuteOfMedia());
    for (var index : List.of(9, 10)) {
      segments.addSegment(
          restarted.getRegistration(),
          storedName(requested, index),
          new byte[] {index.byteValue()});
    }

    assertThat(StoredSegments.bytes(answer(requested, restarted, 9))).containsExactly(9);
    assertThat(answer(requested, restarted, 10)).isInstanceOf(SegmentDelivery.SessionEnded.class);
    assertThat(answer(requested, ended, 9)).isInstanceOf(SegmentDelivery.SessionEnded.class);
    assertThat(answer(requested, ended, 10)).isInstanceOf(SegmentDelivery.SessionEnded.class);
  }

  private StreamSession.StreamSessionBuilder oneMinuteOfMedia() {
    return sessionOf(streamSessionId)
        .mediaProbe(defaultProbeBuilder().duration(Duration.ofMinutes(1)).build());
  }

  private SegmentDelivery answer(Requested requested, StreamSession session, int segmentIndex)
      throws Exception {
    try (var request = request(requested, session, segmentIndex)) {
      return request.await(BOUND);
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Requested.class)
  @DisplayName(
      "Should start no job attempt in the restarted stream session when the restart comes after a"
          + " request of the earlier start was admitted")
  void shouldStartNoJobAttemptWhenTheRestartComesAfterARequestWasAdmitted(Requested requested)
      throws Exception {
    var ended = started();
    play(ended);
    var startedBefore = workers.getStartedRequests().size();
    var restarted = new AtomicReference<StreamSession>();
    registry.afterNextLookUp(() -> restarted.set(startAgain()));

    try (var request = request(requested, ended, 40)) {
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.SessionEnded.class);
    }

    assertThat(workers.getStartedRequests()).hasSize(startedBefore);
    assertThat(restarted.get().getVariantHandles()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Requested.class)
  @DisplayName(
      "Should end a request from before a restart without its segment when only the restarted"
          + " stream session stored that segment")
  void shouldEndARequestFromBeforeTheRestartWhenOnlyTheRestartStoredItsSegment(Requested requested)
      throws Exception {
    var ended = started();
    var restarted = new AtomicReference<StreamSession>();
    registry.afterNextLookUp(() -> {
      restarted.set(startAgain());
      segments.addSegment(
          restarted.get().getRegistration(), storedName(requested, 5), new byte[] {1});
    });

    try (var request = request(requested, ended, 5)) {
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.SessionEnded.class);
    }

    try (var ofTheRestart = request(requested, restarted.get(), 5)) {
      assertThat(StoredSegments.bytes(ofTheRestart.await(BOUND))).containsExactly(1);
    }
  }

  // Two free job slots run both variants of the restart, so the request needs no room any more.
  @Test
  @DisplayName(
      "Should keep the left variant of the restarted stream session when a request from before the"
          + " restart looks for room")
  void shouldKeepTheLeftVariantOfTheRestartWhenARequestFromBeforeTheRestartLooksForRoom()
      throws Exception {
    var ended = started();
    play(ended);
    workers.markDead(streamSessionId, "480p");
    var other = started(UUID.randomUUID());
    play(other);
    workers.limitJobSlots(1);
    var restarted = new AtomicReference<StreamSession>();

    var delivery =
        deliverPausedOnceItMakesRoom(
            ended,
            () -> {
              workers.limitJobSlots(3);
              restarted.set(startAgain());
              play(restarted.get());
              switchTo1080p(restarted.get());
            });

    assertThat(delivery).isInstanceOf(SegmentDelivery.SessionEnded.class);
    assertThat(runningVariants(restarted.get())).containsExactly("1080p", "480p");
  }

  @Test
  @DisplayName(
      "Should keep another stream session's left variant when the request's stream session ends"
          + " before the request makes room")
  void shouldKeepAnotherStreamSessionsLeftVariantWhenTheRequestsStreamSessionEnds()
      throws Exception {
    var ended = started();
    play(ended);
    workers.markDead(streamSessionId, "480p");
    var other = started(UUID.randomUUID());
    play(other);

    switchTo1080p(other);
    workers.limitJobSlots(2);

    var delivery =
        deliverPausedBeforeItMakesRoom(
            ended, () -> streaming.endStreamSession(ended.getRegistration()));

    assertThat(delivery).isInstanceOf(SegmentDelivery.SessionEnded.class);
    assertThat(runningVariants(other)).containsExactly("1080p", "480p");
  }

  private enum RoomForTheSwitch {
    A_NEW_JOB_SLOT,
    THE_END_OF_ANOTHER_STREAM_SESSION
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(RoomForTheSwitch.class)
  @DisplayName(
      "Should keep a variant that another player left only after the request's stream session ended"
          + " when the request had already begun to make room")
  void shouldKeepAVariantLeftOnlyAfterTheRequestingStreamSessionEnded(RoomForTheSwitch room)
      throws Exception {
    var ended = started();
    play(ended);
    workers.markDead(streamSessionId, "480p");
    var other = started(UUID.randomUUID());
    play(other);
    var third = started(UUID.randomUUID());
    if (room == RoomForTheSwitch.THE_END_OF_ANOTHER_STREAM_SESSION) {
      play(third);
    }

    workers.limitJobSlots(workers.getRunningCount());

    var delivery =
        deliverPausedOnceItMakesRoom(
            ended,
            () -> {
              streaming.endStreamSession(ended.getRegistration());
              streaming.endStreamSession(third.getRegistration());
              workers.limitJobSlots(2);
              switchTo1080p(other);
            });

    assertThat(delivery).isInstanceOf(SegmentDelivery.SessionEnded.class);
    assertThat(runningVariants(other)).containsExactly("1080p", "480p");
  }

  @Test
  @DisplayName(
      "Should start no job attempt when the stream session starts again after the request made room")
  void shouldStartNoJobAttemptWhenTheStreamSessionStartsAgainAfterTheRequestMadeRoom()
      throws Exception {
    var ended = started();
    play(ended);
    workers.markDead(streamSessionId, "480p");
    var other = started(UUID.randomUUID());
    play(other);

    switchTo1080p(other);
    workers.limitJobSlots(2);
    var startedBefore = workers.getStartedRequests().size();
    var restarted = new AtomicReference<StreamSession>();

    var delivery =
        deliverPausedBeforeItMakesRoom(
            ended, () -> mutexes.afterThisThreadsNextUnlock(() -> restarted.set(startAgain())));

    assertThat(delivery).isInstanceOf(SegmentDelivery.SessionEnded.class);
    assertThat(runningVariants(other)).containsExactly("1080p");
    assertThat(workers.getStartedRequests()).hasSize(startedBefore);
    assertThat(restarted.get().getVariantHandles()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep the position of the restarted stream session's viewer when an audio request from"
          + " before the restart for later media still ends")
  void shouldKeepTheRestartsViewerPositionWhenAnAudioRequestFromBeforeTheRestartStillEnds()
      throws Exception {
    var ended = started();
    play(ended);
    var restarted = new AtomicReference<StreamSession>();
    segments.afterNextMiss(() -> {
      segments.afterNextMiss(() -> {
        restarted.set(startAgain());
        play(restarted.get());
        watchFirstSegment(restarted.get());
      });
      wake(Requested.AUDIO_RENDITION, ended);
    });

    try (var request = request(Requested.AUDIO_RENDITION, ended, 5)) {
      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.SessionEnded.class);
    }

    assertThat(viewerStatusOf(restarted.get()).viewerPosition())
        .contains(new ViewerPosition(Duration.ofSeconds(6), true));
  }

  @Test
  @DisplayName(
      "Should say that a restarted stream session's seek still waits when the earlier start is"
          + " cleaned up after the restart")
  void shouldSayThatTheRestartsSeekStillWaitsWhenTheEarlierStartIsCleanedUpAfterTheRestart()
      throws Exception {
    var ended = started();
    play(ended);
    var restarted = startedAgainBeforeTheCleanup();
    play(restarted);

    try (var seek = waiting(request(Requested.VIDEO, restarted, 100))) {
      cleanUp(ended);

      assertThat(viewerStatusOf(restarted).seekWaits()).isTrue();
      assertThat(seek.isDone()).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should say that no seek of a restarted stream session waits when only the ended start has a"
          + " pending seek")
  void shouldSayThatNoSeekOfTheRestartWaitsWhenOnlyTheEndedStartHasAPendingSeek() throws Exception {
    var ended = started();
    play(ended);

    try (var seek = waiting(request(Requested.VIDEO, ended, 100))) {
      assertThat(viewerStatusOf(ended).seekWaits()).isTrue();
      var restarted = startedAgainBeforeTheCleanup();
      play(restarted);

      assertThat(viewerStatusOf(restarted).seekWaits()).isFalse();
      cleanUp(ended);
      assertThat(seek.await(BOUND)).isInstanceOf(SegmentDelivery.SessionEnded.class);
    }
  }

  private StreamSession startedAgainBeforeTheCleanup() {
    assertThat(lifecycle.removeSession(registry.registrationOf(streamSessionId))).isPresent();
    return started();
  }

  private void cleanUp(StreamSession ended) {
    coordinator.wakeHeldRequests(ended.getRegistration());
    EndedStarts.stopJobAttemptsOf(ended, lifecycle);
    coordinator.forgetSession(ended.getRegistration());
  }

  private void watchFirstSegment(StreamSession session) {
    segments.addSegment(session.getRegistration(), "480p/segment0.m4s", new byte[] {1});
    StoredSegments.bytes(
        coordinator.deliver(session.getRegistration(), "480p", "480p/segment0.m4s"));
  }

  private ViewerStatus viewerStatusOf(StreamSession session) {
    return workers.viewerStatus(session.getVariantHandle("480p").orElseThrow().attemptId());
  }

  private static BoundedTask<SegmentDelivery> waiting(BoundedTask<SegmentDelivery> request) {
    await().atMost(BOUND).until(request::isAwaitingALatchWithDeadline);
    return request;
  }

  // The request's thread takes the mutex once to look at its variant and once to recover it. It
  // then knows that the worker is full, and holds no mutex.
  private SegmentDelivery deliverPausedBeforeItMakesRoom(StreamSession session, Runnable meanwhile)
      throws Exception {
    try (var request =
        BoundedTask.start(() -> {
          mutexes.afterThisThreadsNextUnlock(() -> mutexes.afterThisThreadsNextUnlock(meanwhile));
          return coordinator.deliver(session.getRegistration(), "480p", "480p/segment5.m4s");
        })) {
      return request.await(BOUND);
    }
  }

  // The request has found its stream session once more and now looks for a left variant.
  private SegmentDelivery deliverPausedOnceItMakesRoom(StreamSession session, Runnable meanwhile)
      throws Exception {
    return deliverPausedBeforeItMakesRoom(session, () -> registry.afterNextLookUp(meanwhile));
  }

  // The player leaves 480p, which runs until 1080p delivers.
  private void switchTo1080p(StreamSession session) {
    watchFirstSegment(session);
    lifecycle.prepareRequestedVariant(session.getRegistration(), "1080p", "1080p/segment1.m4s");
  }

  private List<String> runningVariants(StreamSession session) {
    return Stream.of("1080p", "480p")
        .filter(label -> workers.isRunning(session.getRegistration(), label))
        .toList();
  }

  private StreamSession started() {
    return started(streamSessionId);
  }

  private StreamSession started(UUID id) {
    return started(sessionOf(id));
  }

  private StreamSession started(StreamSession.StreamSessionBuilder builder) {
    var session = builder.build();
    assertThat(streaming.startAgain(session)).isTrue();
    return session;
  }

  private static StreamSession.StreamSessionBuilder sessionOf(UUID id) {
    return defaultLadderSessionBuilder()
        .registration(StreamSessionRegistration.forStartOf(id))
        .transcodeDecision(
            fullTranscodeDecision("h264").toBuilder().audioDelivery(renditions()).build());
  }

  private StreamSession startAgain() {
    streaming
        .findSession(streamSessionId)
        .map(StreamSession::getRegistration)
        .ifPresent(streaming::endStreamSession);
    return started();
  }

  private TranscodeHandle play(StreamSession session) {
    segments.addSegment(session.getRegistration(), "480p/init.mp4", new byte[] {1});
    StoredSegments.bytes(coordinator.deliver(session.getRegistration(), "480p", "480p/init.mp4"));
    return session.getVariantHandle("480p").orElseThrow();
  }

  private BoundedTask<SegmentDelivery> request(
      Requested requested, StreamSession session, int segmentIndex) {
    var registration = session.getRegistration();
    var name = "segment" + segmentIndex + ".m4s";
    return BoundedTask.start(() ->
        switch (requested) {
          case VIDEO -> coordinator.deliver(registration, "480p", "480p/" + name);
          case AUDIO_RENDITION ->
              coordinator.deliverAudioRendition(registration, OTHER_TRACK, name);
        });
  }

  private static String storedName(Requested requested, int segmentIndex) {
    var name = SegmentNames.mediaSegmentName(segmentIndex);
    return switch (requested) {
      case VIDEO -> SegmentNames.storedSegmentName("480p", name);
      case AUDIO_RENDITION -> SegmentNames.storedAudioRenditionSegmentName(OTHER_TRACK, name);
    };
  }

  private void wake(Requested requested, StreamSession session) {
    var registration = session.getRegistration();
    switch (requested) {
      case VIDEO -> workers.heldSegmentRequests().wakeVariant(registration, "480p");
      case AUDIO_RENDITION ->
          workers.heldSegmentRequests().wakeAudioRendition(registration, OTHER_TRACK);
    }
  }

  private static SessionAudioDelivery renditions() {
    return SessionAudioDelivery.Renditions.builder()
        .defaultTrackStreamIndex(DEFAULT_TRACK)
        .renditions(
            List.of(
                new AudioRendition(DEFAULT_TRACK, AudioDecision.stereoAac()),
                new AudioRendition(OTHER_TRACK, AudioDecision.stereoAac())))
        .replacementAudioTrackStreamIndexes(List.of())
        .build();
  }
}
