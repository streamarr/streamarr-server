package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.HlsStreamingServiceFixture.hlsStreamingServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.PausingMutexFactory;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.events.HardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.streamsession.HardwareEncoderFailureListener;
import com.streamarr.server.services.streaming.streamsession.HlsStreamingService;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A hardware encoder fails before a restart, and the failure arrives after it. The playback session
 * of the restart owns the same stream session identifier (ADR 0129), and PostgreSQL cannot confirm
 * its authority, so a failure that reached it would close it.
 */
@Tag("UnitTest")
@DisplayName("Hardware Encoder Failure After A Restart Tests")
class HardwareEncoderFailureAfterARestartTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final String VARIANT = "480p";
  private static final StreamingProperties PROPERTIES =
      StreamingProperties.builder()
          .targetSegmentDuration(Duration.ofSeconds(6))
          .sessionTimeout(Duration.ofSeconds(60))
          .build();

  private enum FoundBy {
    THE_WORKERS_REPORT,
    A_SEGMENT_REQUEST
  }

  @FunctionalInterface
  private interface LateFailure {
    void arrives() throws Exception;
  }

  private final CountDownLatch requestFoundTheFailure = new CountDownLatch(1);
  private final CountDownLatch requestMayGoOn = new CountDownLatch(1);
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final FakeTranscodeExecutor workers = new FakeTranscodeExecutor();
  private final PausingMutexFactory mutexes = new PausingMutexFactory();
  private final FakePlaybackAuthorityGate authorityGate = new FakePlaybackAuthorityGate();
  private final SegmentStoreWithACleanupStep segments = new SegmentStoreWithACleanupStep();
  private final PlaybackAuthority authority = defaultPlaybackAuthorityBuilder().build();
  private final AuthenticatedIdentity identity = identityFor(authority);
  private final UUID playbackSessionId = UUID.randomUUID();
  private final UUID streamSessionId = UUID.randomUUID();
  private SegmentDeliveryCoordinator coordinator;
  private HlsStreamingService streaming;
  private PlaybackSessionService playback;
  private BoundedTask<SegmentDelivery> request;

  @BeforeEach
  void setUp() {
    var registry = new FakeRuntimeStreamSessionRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(workers)
            .segmentStore(segments)
            .properties(PROPERTIES)
            .runtimeRegistry(registry)
            .sessionMutex(mutexes)
            .heldRequests(workers.heldSegmentRequests())
            .eventPublisher(events)
            .build();
    coordinator = rig.coordinator();
    streaming =
        hlsStreamingServiceBuilder()
            .transcodeExecutor(workers)
            .segmentStore(segments)
            .properties(PROPERTIES)
            .authorityGate(authorityGate)
            .runtimeRegistry(registry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(coordinator)
            .unservedSegments(rig.unservedSegments())
            .build();
    playback =
        PlaybackSessionService.builder()
            .eventPublisher(events)
            .streamingService(streaming)
            .authorityGate(authorityGate)
            .executor(Runnable::run)
            .maximumFormatAttempts(2)
            .build();
    var workerReports = new HardwareEncoderFailureListener(rig.lifecycle(), events);
    events.whilePublishing(event -> {
      switch (event) {
        case HardwareEncoderFailedEvent failed -> workerReports.onHardwareEncoderFailed(failed);
        case RequestedVariantHardwareEncoderFailedEvent failed ->
            playback.onRequestedVariantHardwareEncoderFailed(failed);
        default -> {
          // No other event tells a listener here of the failure.
        }
      }
    });
  }

  @AfterEach
  void tearDown() {
    requestMayGoOn.countDown();
    if (request != null) {
      request.close();
    }
  }

  @ParameterizedTest(name = "found by {0}")
  @EnumSource(FoundBy.class)
  @DisplayName(
      "Should keep playback open without refreshing its idle time when a hardware encoder failure"
          + " from before the restart arrives")
  void shouldKeepPlaybackOpenWithoutRefreshingItsIdleTimeWhenAFailureFromBeforeTheRestartArrives(
      FoundBy foundBy) throws Exception {
    var failure = lateFailureOf(startAgain(), foundBy);
    endPlayback();
    var restarted = startAgain();
    restarted.setLastAccessedAt(Instant.EPOCH);
    authorityGate.cannotDecide();

    failure.arrives();

    assertThat(playback.holds(playbackSessionId)).isTrue();
    assertThat(streaming.findSession(streamSessionId)).containsSame(restarted);
    assertThat(restarted.getLastAccessedAt()).isEqualTo(Instant.EPOCH);
  }

  // The failed playback session must stay, because its stream URL would start again without it.
  @ParameterizedTest(name = "found by {0}")
  @EnumSource(FoundBy.class)
  @DisplayName(
      "Should keep the failed playback session when a hardware encoder failure from before the"
          + " restart arrives while the restarted stream session is cleaned up")
  void shouldKeepTheFailedPlaybackSessionWhenAFailureArrivesDuringTheCleanupOfTheRestart(
      FoundBy foundBy) throws Exception {
    var failure = lateFailureOf(startAgain(), foundBy);
    endPlayback();
    var restarted = startAgain();
    segments.duringNextDeletion(() -> {
      authorityGate.cannotDecide();
      failure.arrives();
    });

    playback.onTerminalTranscodeFailure(
        TerminalTranscodeFailureEvent.builder()
            .registration(restarted.getRegistration())
            .jobAttemptId(UUID.randomUUID())
            .variantLabel(VARIANT)
            .failure(TranscodeFailure.OUTPUT_MISMATCH)
            .build());

    assertThat(segments.deletionStepRan()).isTrue();
    assertThat(streaming.findSession(streamSessionId)).isEmpty();
    assertThat(playback.holds(playbackSessionId)).isTrue();
  }

  // A recovery or a track switch replaced the stream session, and its playback session still
  // learns that the codec family's hardware encoder fails (ADR 0100).
  @ParameterizedTest(name = "found by {0}")
  @EnumSource(FoundBy.class)
  @DisplayName(
      "Should report the hardware encoder failure when the stream session ended and did not start"
          + " again")
  void shouldReportTheFailureWhenTheStreamSessionEndedAndDidNotStartAgain(FoundBy foundBy)
      throws Exception {
    var ended = startAgain();
    var failure = lateFailureOf(ended, foundBy);
    endPlayback();

    failure.arrives();

    assertThat(events.getEventsOfType(RequestedVariantHardwareEncoderFailedEvent.class))
        .containsExactly(
            RequestedVariantHardwareEncoderFailedEvent.builder()
                .registration(ended.getRegistration())
                .variantLabel(VARIANT)
                .build());
  }

  // Each start of the stream session has its own registration, as a stream request's restart does.
  private StreamSession startAgain() {
    var session =
        defaultLadderSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(streamSessionId))
            .playbackSessionId(playbackSessionId)
            .authority(authority)
            .build();
    playback.startAgain(
        StartPlaybackSessionAgainCommand.builder()
            .playbackSessionId(playbackSessionId)
            .identity(identity)
            .streamSession(session)
            .build());
    assertThat(streaming.findSession(streamSessionId)).containsSame(session);
    return session;
  }

  private void endPlayback() {
    playback.close(
        PlaybackSessionRequest.builder()
            .playbackSessionId(playbackSessionId)
            .identity(identity)
            .build());
    assertThat(playback.holds(playbackSessionId)).isFalse();
  }

  // The hardware encoder fails before this returns, and nobody has learned of it yet.
  private LateFailure lateFailureOf(StreamSession failed, FoundBy foundBy) throws Exception {
    return switch (foundBy) {
      case THE_WORKERS_REPORT -> () -> events.publishEvent(reportOf(failed));
      case A_SEGMENT_REQUEST -> {
        holdARequestThatFoundTheFailureOf(failed);
        yield () -> {
          requestMayGoOn.countDown();
          assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
        };
      }
    };
  }

  private static HardwareEncoderFailedEvent reportOf(StreamSession failed) {
    return HardwareEncoderFailedEvent.builder()
        .registration(failed.getRegistration())
        .jobAttemptId(UUID.randomUUID())
        .variantLabel(VARIANT)
        .build();
  }

  // The request takes the mutex once to start its variant and once to recover it. It stops after
  // the second one, when it knows of the failure and has told nobody.
  private void holdARequestThatFoundTheFailureOf(StreamSession failed) throws Exception {
    request =
        BoundedTask.start(() -> {
          mutexes.afterThisThreadsNextUnlock(() -> {
            workers.failHardwareEncoder(streamSessionId, VARIANT);
            mutexes.afterThisThreadsNextUnlock(this::waitUntilTheRequestMayGoOn);
          });
          return coordinator.deliver(failed.getRegistration(), VARIANT, VARIANT + "/segment0.m4s");
        });
    assertThat(requestFoundTheFailure.await(BOUND.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
  }

  private void waitUntilTheRequestMayGoOn() {
    requestFoundTheFailure.countDown();
    try {
      requestMayGoOn.await();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  @FunctionalInterface
  private interface CleanupStep {
    void run() throws Exception;
  }

  private static final class SegmentStoreWithACleanupStep extends FakeSegmentStore {

    private CleanupStep duringNextDeletion;
    private boolean ran;

    private void duringNextDeletion(CleanupStep step) {
      duringNextDeletion = step;
    }

    private boolean deletionStepRan() {
      return ran;
    }

    @Override
    public void deleteSession(StreamSessionRegistration registration) {
      super.deleteSession(registration);
      if (duringNextDeletion == null) {
        return;
      }

      var step = duringNextDeletion;
      duringNextDeletion = null;
      try {
        step.run();
      } catch (Exception failure) {
        throw new AssertionError("The step during the deletion failed", failure);
      }

      ran = true;
    }
  }
}
