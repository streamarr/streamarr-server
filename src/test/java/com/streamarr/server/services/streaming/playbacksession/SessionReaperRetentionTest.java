package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.ServerSettingsFixture.defaultServerSettings;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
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
import com.streamarr.server.services.streaming.SessionDeliveryCleanup;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Session Reaper Retention Tests")
class SessionReaperRetentionTest {

  private static final Duration RETENTION = Duration.ofHours(1);
  private static final Duration BOUND = Duration.ofSeconds(5);

  private final MutableClock clock = new MutableClock();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final FakeRuntimeStreamSessionRegistry registry = new FakeRuntimeStreamSessionRegistry();
  private final PlaybackAuthority authority = defaultPlaybackAuthorityBuilder().build();
  private final UUID playbackSessionId = UUID.randomUUID();
  private final PausingMutexFactory mutexes = new PausingMutexFactory();
  private Runnable beforeTheStreamIdIsFree = () -> {};
  private Runnable afterNextCleanup = () -> {};
  private StreamSessionService streams;
  private PlaybackSessionService playback;
  private SessionReaper reaper;

  @BeforeEach
  void setUp() {
    var executor = new FakeTranscodeExecutor();
    var segmentStore = new FakeSegmentStore();
    var properties =
        StreamingProperties.builder()
            .targetSegmentDuration(Duration.ofSeconds(6))
            .sessionTimeout(Duration.ofSeconds(60))
            .build();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(executor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(registry)
            .sessionMutex(mutexes)
            .build();
    streams =
        streamSessionServiceBuilder()
            .mediaFileRepository(new FakeMediaFileRepository())
            .transcodeExecutor(executor)
            .segmentStore(segmentStore)
            .playbackProbeService(
                playbackProbeServiceBuilder(new FakeMediaFileContainerInfoRepository()).build())
            .transcodeDecisionService(new TranscodeDecisionService(properties, meters))
            .qualityLadderService(new QualityLadderService())
            .properties(properties)
            .authorityGate(new FakePlaybackAuthorityGate())
            .runtimeRegistry(registry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(
                new SessionDeliveryCleanup() {
                  @Override
                  public void wakeHeldRequests(StreamSessionRegistration registration) {
                    rig.coordinator().wakeHeldRequests(registration);
                  }

                  @Override
                  public void forgetSession(StreamSessionRegistration registration) {
                    runBeforeTheStreamIdIsFree();
                    rig.coordinator().forgetSession(registration);
                    runAfterCleanup();
                  }
                })
            .unservedSegments(rig.unservedSegments())
            .meterRegistry(meters)
            .build();
    playback = playbackServiceBuilder(streams).clock(clock).build();
    reaper =
        SessionReaper.builder()
            .streamingService(streams)
            .properties(properties)
            .producerLifecycle(rig.lifecycle())
            .playbackSessionService(playback)
            .serverSettings(defaultServerSettings())
            .segmentFolderSpace(() -> 1.0)
            .meterRegistry(meters)
            .containedFailures(new ContainedFailureMetrics(meters))
            .clock(clock)
            .build();
  }

  @ParameterizedTest(name = "{0}, idle for {2}")
  @MethodSource("expiredStreamSessions")
  @DisplayName(
      "Should keep playing when a request arrives just before the sweep ends the expired stream"
          + " session")
  void shouldKeepPlayingWhenARequestArrivesJustBeforeTheSweepEndsTheExpiredStreamSession(
      String delivery, StreamSession.StreamSessionBuilder session, Duration idleFor) {
    var playing = ownedSession(session);
    play(playing);
    clock.advance(idleFor);
    registry.beforeNextRemoval(() -> registry.touch(playing.getRegistration(), clock.instant()));

    reaper.reapSessions();

    assertThatThePlaybackSessionPlays(playing);
  }

  @ParameterizedTest(name = "{0}, idle for {2}")
  @MethodSource("expiredStreamSessions")
  @DisplayName(
      "Should keep playing when a request arrives just before the sweep ends the expired stream"
          + " session of a playback session that the client still reads")
  void shouldKeepPlayingWhenARequestArrivesAndTheClientStillReadsThePlaybackSession(
      String delivery, StreamSession.StreamSessionBuilder session, Duration idleFor) {
    var playing = ownedSession(session);
    play(playing);
    clock.advance(idleFor);
    readThePlaybackSession();
    registry.beforeNextRemoval(() -> registry.touch(playing.getRegistration(), clock.instant()));

    reaper.reapSessions();

    assertThatThePlaybackSessionPlays(playing);
  }

  static Stream<Arguments> expiredStreamSessions() {
    return Stream.of(
        Arguments.of("HLS", defaultSessionBuilder(), RETENTION.plusMinutes(1)),
        Arguments.of("HLS", defaultSessionBuilder(), RETENTION.plusMillis(500)),
        Arguments.of("direct play", directPlaySessionBuilder(), RETENTION.plusMinutes(1)));
  }

  @Test
  @DisplayName(
      "Should keep playing when a request starts the stream session again as soon as the sweep"
          + " ended it")
  void shouldKeepPlayingWhenARequestStartsTheStreamSessionAgainAsSoonAsTheSweepEndedIt() {
    var expired = ownedSession(defaultSessionBuilder());
    play(expired);
    clock.advance(RETENTION.plusMinutes(1));
    readThePlaybackSession();
    var startedAgain =
        ownedSession(
            defaultSessionBuilder()
                .registration(StreamSessionRegistration.forStartOf(expired.getStreamSessionId())));
    afterNextCleanup = () -> play(startedAgain);

    reaper.reapSessions();

    assertThatThePlaybackSessionPlays(startedAgain);
  }

  @Test
  @DisplayName(
      "Should keep playing when a request starts both sessions again before the sweep closes the"
          + " expired playback session")
  void shouldKeepPlayingWhenARequestStartsBothSessionsAgainBeforeTheSweepClosesTheExpiredOne()
      throws Exception {
    var expired = ownedSession(defaultSessionBuilder());
    play(expired);
    clock.advance(RETENTION.plusMinutes(1));
    var startedAgain =
        ownedSession(
            defaultSessionBuilder()
                .registration(StreamSessionRegistration.forStartOf(expired.getStreamSessionId())));
    var clientStopped = new CountDownLatch(1);
    var requestHoldsThePlaybackSession = new CountDownLatch(1);
    var sweepEnded = new CountDownLatch(1);

    try (var request =
        BoundedTask.start(() -> {
          awaitWithinBound(clientStopped);
          mutexes.beforeThisThreadsNextLock(() -> {
            requestHoldsThePlaybackSession.countDown();
            awaitWithinBound(sweepEnded);
          });
          play(startedAgain);
        })) {
      registry.beforeNextRemoval(() ->
          mutexes.afterThisThreadsNextUnlock(() -> {
            playback.close(playbackRequest());
            clientStopped.countDown();
            awaitWithinBound(requestHoldsThePlaybackSession);
          }));
      reaper.reapSessions();
      sweepEnded.countDown();
      request.await(BOUND);
    }

    assertThatThePlaybackSessionPlays(startedAgain);
  }

  @Test
  @DisplayName(
      "Should keep the restarted stream session when a client stop finishes after the sweep ended"
          + " the earlier one")
  void shouldKeepTheRestartedStreamWhenAClientStopFinishesAfterTheSweep() {
    var expired = ownedSession(defaultSessionBuilder());
    play(expired);
    clock.advance(RETENTION.plusMinutes(1));
    var startedAgain =
        ownedSession(
            defaultSessionBuilder()
                .registration(StreamSessionRegistration.forStartOf(expired.getStreamSessionId())));
    mutexes.beforeThisThreadsNextLock(() -> {
      reaper.reapSessions();
      play(startedAgain);
    });

    playback.close(playbackRequest());

    // The first request found no stream session, so the client asks again.
    play(startedAgain);

    assertThatThePlaybackSessionPlays(startedAgain);
  }

  @Test
  @DisplayName("Should keep the retry when a refused restart loses the close to a client stop")
  void shouldKeepTheRetryWhenARefusedRestartLosesTheCloseToAClientStop() throws Exception {
    var expired = ownedSession(defaultSessionBuilder());
    play(expired);
    clock.advance(RETENTION.plusMinutes(1));
    var refused =
        ownedSession(
            defaultSessionBuilder()
                .registration(StreamSessionRegistration.forStartOf(expired.getStreamSessionId())));
    var retried =
        ownedSession(
            defaultSessionBuilder()
                .registration(StreamSessionRegistration.forStartOf(expired.getStreamSessionId())));
    var restartRefused = new CountDownLatch(1);
    var stopClosedThePlaybackSession = new CountDownLatch(1);
    var requestRetried = new CountDownLatch(1);

    try (var clientStop =
        BoundedTask.start(() -> {
          awaitWithinBound(restartRefused);
          mutexes.beforeThisThreadsNextLock(() -> {
            stopClosedThePlaybackSession.countDown();
            awaitWithinBound(requestRetried);
          });
          playback.close(playbackRequest());
        })) {
      beforeTheStreamIdIsFree =
          () -> {
            mutexes.afterThisThreadsNextUnlock(() -> {
              restartRefused.countDown();
              awaitWithinBound(stopClosedThePlaybackSession);
            });
            play(refused);
          };
      reaper.reapSessions();
      play(retried);
      requestRetried.countDown();
      clientStop.await(BOUND);
    }

    // The client stop still ended the stream session at the first retry, so the client asks again.
    play(retried);

    assertThatThePlaybackSessionPlays(retried);
  }

  private void runBeforeTheStreamIdIsFree() {
    var callback = beforeTheStreamIdIsFree;
    beforeTheStreamIdIsFree = () -> {};
    callback.run();
  }

  private void runAfterCleanup() {
    var callback = afterNextCleanup;
    afterNextCleanup = () -> {};
    callback.run();
  }

  private StreamSession ownedSession(StreamSession.StreamSessionBuilder builder) {
    return builder.playbackSessionId(playbackSessionId).authority(authority).build();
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

  private void readThePlaybackSession() {
    assertThat(playback.access(playbackRequest())).isPresent();
  }

  private void assertThatThePlaybackSessionPlays(StreamSession session) {
    assertThat(streams.getAllSessions()).containsExactly(session);
    assertThat(playback.access(playbackRequest()))
        .map(PlaybackSessionSnapshot::currentFormatAttempt)
        .contains(new PlaybackFormatAttempt.Ready(session));
  }

  private PlaybackSessionRequest playbackRequest() {
    return new PlaybackSessionRequest(playbackSessionId, identityFor(authority));
  }

  private static void awaitWithinBound(CountDownLatch latch) {
    try {
      assertThat(latch.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted at the race point", interrupted);
    }
  }
}
