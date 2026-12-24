package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.ServerSettingsFixture.defaultServerSettings;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fakes.PausingMutexFactory;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.HangingCleanup;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import lombok.RequiredArgsConstructor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Each deletion of an ended stream session's segments hangs until the test releases it. */
@Tag("UnitTest")
@DisplayName("Playback Session Closes Before Cleanup Tests")
class PlaybackSessionClosesBeforeCleanupTest {

  private static final Duration RETENTION = Duration.ofHours(1);
  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final String VARIANT = StreamSession.defaultVariant();
  private static final String INITIALIZATION_SEGMENT = "init.mp4";

  private final MutableClock clock = new MutableClock();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final FakeRuntimeStreamSessionRegistry registry = new FakeRuntimeStreamSessionRegistry();
  private final HangingSegmentStore segments = new HangingSegmentStore();
  private final PausingMutexFactory mutexes = new PausingMutexFactory();
  private final PlaybackAuthority authority = defaultPlaybackAuthorityBuilder().build();
  private final UUID playbackSessionId = UUID.randomUUID();
  private final FakeTranscodeExecutor executor = new FakeTranscodeExecutor();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private double freeFraction = 1.0;
  private SegmentDeliveryCoordinator coordinator;
  private StreamSessionService streams;
  private PlaybackSessionService playback;
  private SessionReaper reaper;

  @BeforeEach
  void setUp() {
    var properties =
        StreamingProperties.builder()
            .targetSegmentDuration(Duration.ofSeconds(6))
            .sessionTimeout(Duration.ofSeconds(60))
            .build();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(executor)
            .segmentStore(segments)
            .properties(properties)
            .runtimeRegistry(registry)
            .sessionMutex(mutexes)
            .build();
    coordinator = rig.coordinator();
    streams =
        streamSessionServiceBuilder()
            .mediaFileRepository(new FakeMediaFileRepository())
            .transcodeExecutor(executor)
            .segmentStore(segments)
            .playbackProbeService(
                playbackProbeServiceBuilder(new FakeMediaFileContainerInfoRepository()).build())
            .transcodeDecisionService(new TranscodeDecisionService(properties, meters))
            .qualityLadderService(new QualityLadderService())
            .properties(properties)
            .authorityGate(new FakePlaybackAuthorityGate())
            .runtimeRegistry(registry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(coordinator)
            .unservedSegments(rig.unservedSegments())
            .meterRegistry(meters)
            .build();
    playback = playbackServiceBuilder(streams).clock(clock).eventPublisher(events).build();
    reaper =
        SessionReaper.builder()
            .streamingService(streams)
            .properties(properties)
            .producerLifecycle(rig.lifecycle())
            .playbackSessionService(playback)
            .serverSettings(defaultServerSettings())
            .segmentFolderSpace(() -> freeFraction)
            .meterRegistry(meters)
            .containedFailures(new ContainedFailureMetrics(meters))
            .clock(clock)
            .build();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(End.class)
  @DisplayName(
      "Should start the stream session again when the deletion of the ended one's segments hangs")
  void shouldStartTheStreamSessionAgainWhenTheDeletionOfTheEndedOnesSegmentsHangs(End end)
      throws Exception {
    var ended = ownedSession(StreamSessionRegistration.forNewStreamSession());
    var again = ownedSession(StreamSessionRegistration.forStartOf(ended.getStreamSessionId()));
    play(ended);

    try (var ending =
        BoundedTask.start(() -> {
          end.of(this, ended);
          return true;
        })) {
      segments.awaitTheDeletionOf(ended);
      assertThat(playback.holds(playbackSessionId)).isFalse();

      play(again);

      assertThatThePlaybackSessionPlays(again);
      segments.release();
      ending.await(BOUND);
    }

    assertThatThePlaybackSessionPlays(again);
    assertThat(segments.deletions).containsExactly(ended.getRegistration());
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = End.class,
      names = {"RETENTION", "SHORT_DISK"})
  @DisplayName("Should keep both sessions when a request arrives before the sweep's last check")
  void shouldKeepBothSessionsWhenARequestArrivesBeforeTheSweepsLastCheck(End sweep) {
    var playing = ownedSession(StreamSessionRegistration.forNewStreamSession());
    play(playing);
    registry.beforeNextRemoval(() -> registry.touch(playing.getRegistration(), clock.instant()));

    sweep.of(this, playing);

    assertThatThePlaybackSessionPlays(playing);
    assertThat(playback.holds(playbackSessionId)).isTrue();
    assertThat(segments.deletions).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = End.class,
      names = {"RETENTION", "SHORT_DISK"})
  @DisplayName(
      "Should refuse no request when it finds the stream session ended before the sweep closed the"
          + " playback session")
  void shouldRefuseNoRequestWhenItFindsTheStreamSessionEndedBeforeTheSweepClosedThePlaybackSession(
      End sweep) throws Exception {
    var ended = ownedSession(StreamSessionRegistration.forNewStreamSession());
    play(ended);
    segments.release();
    var found = new CopyOnWriteArrayList<Boolean>();
    var refused = new CopyOnWriteArrayList<Boolean>();
    var requests = new ArrayList<Thread>();
    registry.afterNextConditionalRemoval(() -> {
      var request =
          Thread.ofPlatform()
              .start(() -> {
                found.add(streams.findSession(ended.getStreamSessionId()).isPresent());
                refused.add(playback.holds(playbackSessionId));
              });
      requests.add(request);
      await()
          .atMost(BOUND)
          .until(() -> !refused.isEmpty() || request.getState() == Thread.State.WAITING);
    });

    sweep.of(this, ended);

    for (var request : requests) {
      request.join(BOUND);
    }

    assertThat(found).containsExactly(false);
    assertThat(refused).containsExactly(false);
  }

  @Test
  @DisplayName(
      "Should answer a restart when the client stops the playback session right after the stream"
          + " session registered and the stop of its job attempt hangs")
  void shouldAnswerARestartWhenTheClientStopsThePlaybackSessionAfterTheRegistrationAndTheStopHangs()
      throws Exception {
    var restarted = ownedSession(StreamSessionRegistration.forNewStreamSession());
    segments.release();

    try (var stop = new HangingCleanup(executor::duringNextStreamSessionEnd);
        var restart =
            BoundedTask.start(() -> {
              mutexes.afterThisThreadsNextUnlock(
                  () -> stop.begin(() -> End.CLIENT_STOP.of(this, restarted)));
              play(restarted);
            })) {
      restart.await(Duration.ofSeconds(2));
      assertThat(streams.getAllSessions()).isEmpty();
      assertThat(playback.holds(playbackSessionId)).isFalse();
      stop.finish();
    }
  }

  // No later sweep finds the stream session, so nothing else would free its worker slot.
  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = End.class,
      names = {"RETENTION", "SHORT_DISK"})
  @DisplayName(
      "Should stop the job attempt and delete the segments when a sweep's change of the playback"
          + " session ends in an Error")
  void shouldStopTheJobAttemptAndDeleteTheSegmentsWhenASweepsChangeEndsInAnError(End sweep) {
    var ended = ownedSession(StreamSessionRegistration.forNewStreamSession());
    play(ended);
    startTheJobAttemptOf(ended);
    segments.release();
    var failure = new StackOverflowError("A listener of the change recurses");
    events.whilePublishing(_ -> {
      throw failure;
    });

    assertThatThrownBy(() -> sweep.of(this, ended)).isSameAs(failure);

    assertThat(executor.isRunning(ended.getRegistration(), VARIANT)).isFalse();
    assertThat(segments.deletions).containsExactly(ended.getRegistration());
  }

  @Test
  @DisplayName(
      "Should throw the change's failure with the stop's failure suppressed when a client stop fails"
          + " at both")
  void shouldThrowTheChangesFailureWithTheStopsSuppressedWhenAClientStopFailsAtBoth() {
    var ended = ownedSession(StreamSessionRegistration.forNewStreamSession());
    play(ended);
    segments.release();
    var changeFailure = new IllegalStateException("A listener of the change fails");
    events.whilePublishing(_ -> {
      throw changeFailure;
    });
    executor.failOnStop(ended.getStreamSessionId());

    assertThatThrownBy(() -> End.CLIENT_STOP.of(this, ended))
        .isSameAs(changeFailure)
        .hasSuppressedException(
            new TranscodeException(
                "Simulated stop failure for session: " + ended.getStreamSessionId()));
  }

  @RequiredArgsConstructor
  enum End {
    RETENTION((test, _) -> {
      test.clock.advance(PlaybackSessionClosesBeforeCleanupTest.RETENTION.plusMinutes(1));
      test.reaper.reapSessions();
    }),
    SHORT_DISK((test, _) -> {
      test.clock.advance(Duration.ofMinutes(5));
      test.freeFraction = 0.05;
      test.reaper.reapSessions();
    }),
    CLIENT_STOP((test, _) ->
        test.playback.close(
            new PlaybackSessionRequest(test.playbackSessionId, identityFor(test.authority)))),
    REMOVED_MEDIA_FILE(
        (test, ended) -> test.playback.closeMediaFiles(Set.of(ended.getMediaFileId())));

    private final BiConsumer<PlaybackSessionClosesBeforeCleanupTest, StreamSession> end;

    private void of(PlaybackSessionClosesBeforeCleanupTest test, StreamSession ended) {
      end.accept(test, ended);
    }
  }

  private StreamSession ownedSession(StreamSessionRegistration registration) {
    return defaultSessionBuilder()
        .registration(registration)
        .playbackSessionId(playbackSessionId)
        .authority(authority)
        .build();
  }

  // As a request whose URL carries signed decisions does: both sessions keep their identifiers.
  private void play(StreamSession session) {
    session.setLastAccessedAt(clock.instant());
    playback.startAgain(
        StartPlaybackSessionAgainCommand.builder()
            .playbackSessionId(playbackSessionId)
            .identity(identityFor(authority))
            .streamSession(session)
            .build());
  }

  // The player's request for the initialization segment starts the job attempt.
  private void startTheJobAttemptOf(StreamSession session) {
    var registration = session.getRegistration();
    segments.addSegment(registration, INITIALIZATION_SEGMENT, new byte[] {1});
    coordinator.deliver(registration, VARIANT, INITIALIZATION_SEGMENT);
    assertThat(executor.isRunning(registration, VARIANT)).isTrue();
  }

  private void assertThatThePlaybackSessionPlays(StreamSession session) {
    assertThat(streams.getAllSessions()).containsExactly(session);
    assertThat(
            playback.access(new PlaybackSessionRequest(playbackSessionId, identityFor(authority))))
        .map(PlaybackSessionSnapshot::currentFormatAttempt)
        .contains(new PlaybackFormatAttempt.Ready(session));
  }

  private static final class HangingSegmentStore extends FakeSegmentStore {

    private final List<StreamSessionRegistration> deletions = new CopyOnWriteArrayList<>();
    private final CompletableFuture<Void> released = new CompletableFuture<>();

    @Override
    public void deleteSegmentsOf(StreamSessionRegistration registration) {
      deletions.add(registration);
      released.orTimeout(BOUND.toSeconds(), TimeUnit.SECONDS).join();
      super.deleteSegmentsOf(registration);
    }

    private void awaitTheDeletionOf(StreamSession ended) {
      await().atMost(BOUND).until(() -> deletions.contains(ended.getRegistration()));
    }

    private void release() {
      released.complete(null);
    }
  }
}
