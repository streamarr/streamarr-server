package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.accountScopedBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.SessionProgressFixture.progressBuilder;
import static com.streamarr.server.fixtures.SessionProgressServiceFixture.timelineReportsFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.playbackRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.SessionProgress;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeSessionProgressRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fakes.PausingMutexFactory;
import com.streamarr.server.fixtures.PlaybackSessionFixture;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.services.watchprogress.SessionProgressService;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;

@Tag("UnitTest")
@DisplayName("Session Reaper Tests")
class SessionReaperTest {

  // Starts at the wall clock, which new stream sessions stamp as their last access.
  private final MutableClock clock = new MutableClock(new AtomicReference<>(Instant.now()));
  private final FakeServerSettingsRepository serverSettingsRepository =
      new FakeServerSettingsRepository();
  private final ServerSettingsService serverSettings =
      new ServerSettingsService(
          new FakeAuthorizationService(accountScopedBuilder().build()),
          serverSettingsRepository,
          _ -> {});
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final FakeSegmentStore segments = new FakeSegmentStore();
  private FakeSessionProgressRepository storedProgress = new FakeSessionProgressRepository();
  private FakeTranscodeExecutor executor;
  private FakeCreatingStreamingService streamingService;
  private PlaybackSessionService playback;
  private ArrayDeque<Runnable> work;
  private StreamingProperties properties;
  private ProducerLifecycleService producerLifecycle;
  private SessionReaper reaper;

  @BeforeEach
  void setUp() {
    executor = new FakeTranscodeExecutor();
    var runtimeRegistry = new FakeRuntimeStreamSessionRegistry();
    streamingService = new FakeCreatingStreamingService(runtimeRegistry);
    work = new ArrayDeque<>();
    playback = playbackServiceBuilder(streamingService).executor(work::add).build();
    properties =
        StreamingProperties.builder()
            .targetSegmentDuration(Duration.ofSeconds(6))
            .sessionTimeout(Duration.ofSeconds(60))
            .build();
    producerLifecycle =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(executor)
            .segmentStore(segments)
            .properties(properties)
            .runtimeRegistry(runtimeRegistry)
            .build()
            .lifecycle();
    reaper = reaperBuilder().build();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  @DisplayName("Should finish reaping child sessions when closing logical playback throws")
  void shouldFinishReapingChildSessionsWhenClosingLogicalPlaybackThrows(
      boolean logicalActivityExpired) {
    var now = clock.instant();
    var logicalActivity = logicalActivityExpired ? now.minus(Duration.ofHours(25)) : now;
    playback =
        playbackServiceBuilder(streamingService)
            .clock(Clock.fixed(logicalActivity, ZoneOffset.UTC))
            .build();
    var command = startPlaybackBuilder().build();
    var initial = acceptedPlayback(playback.start(command));
    streamingService
        .getAllSessions()
        .iterator()
        .next()
        .setLastAccessedAt(now.minus(Duration.ofHours(25)));
    streamingService.addSession(buildSession(now.minus(Duration.ofHours(25))));
    streamingService.failNextEnd(initial.currentFormatAttempt().streamSessionId());
    var cleanup = reaperBuilder().build();

    assertThatNoException().isThrownBy(cleanup::reapSessions);

    assertThat(playback.access(PlaybackSessionFixture.playbackRequest(initial, command))).isEmpty();
    assertThat(streamingService.getAllSessions()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "ORIGINAL"})
  @DisplayName(
      "Should reap expired logical playback when its pending or terminal attempt has no child")
  void shouldReapExpiredLogicalPlaybackWhenItsPendingOrTerminalAttemptHasNoChild(
      VideoQuality quality) {
    playback =
        playbackServiceBuilder(streamingService)
            .executor(work::add)
            .clock(Clock.fixed(clock.instant().minus(Duration.ofHours(25)), ZoneOffset.UTC))
            .build();
    var command =
        startPlaybackBuilder().options(StreamingOptions.builder().quality(quality).build()).build();
    var initial = acceptedPlayback(playback.start(command));
    var unrelated = startPlaybackBuilder().build();
    var retained = acceptedPlayback(playback.start(unrelated));
    var child = initial.currentFormatAttempt().registration();
    playback.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(child, UUID.randomUUID(), "default"));
    streamingService.endStreamSession(child);
    assertThat(
            playback
                .access(PlaybackSessionFixture.playbackRequest(initial, command))
                .orElseThrow()
                .currentFormatAttempt())
        .isNotInstanceOf(PlaybackFormatAttempt.Ready.class);

    reaperBuilder().build().reapSessions();
    work.forEach(Runnable::run);

    assertThat(playback.access(PlaybackSessionFixture.playbackRequest(initial, command))).isEmpty();
    assertThat(playback.access(PlaybackSessionFixture.playbackRequest(retained, unrelated)))
        .contains(retained);
    assertThat(streamingService.getAllSessions())
        .extracting(StreamSession::getStreamSessionId)
        .containsExactly(retained.currentFormatAttempt().streamSessionId());
  }

  @Test
  @DisplayName("Should preserve replacement playback when the expired child snapshot is stale")
  void shouldPreserveReplacementPlaybackWhenTheExpiredChildSnapshotIsStale() {
    playback = playbackServiceBuilder(streamingService).build();
    var command = startPlaybackBuilder().build();
    var initial = acceptedPlayback(playback.start(command));
    var oldChild = initial.currentFormatAttempt().registration();
    streamingService
        .getAllSessions()
        .iterator()
        .next()
        .setLastAccessedAt(clock.instant().minus(Duration.ofHours(25)));
    streamingService.afterNextSnapshot(() ->
        playback.onVideoCopyOutputMismatch(
            new VideoCopyOutputMismatchEvent(oldChild, UUID.randomUUID(), "default")));

    reaperBuilder().build().reapSessions();

    var current =
        playback
            .access(PlaybackSessionFixture.playbackRequest(initial, command))
            .orElseThrow()
            .currentFormatAttempt();
    assertThat(current).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(current.streamSessionId()).isNotEqualTo(oldChild.streamSessionId());
    assertThat(streamingService.getAllSessions())
        .extracting(StreamSession::getStreamSessionId)
        .containsExactly(current.streamSessionId());
  }

  @Test
  @DisplayName("Should close logical playback before an expired child reports a format mismatch")
  void shouldCloseLogicalPlaybackBeforeAnExpiredChildReportsAFormatMismatch() {
    var command = startPlaybackBuilder().build();
    var initial = acceptedPlayback(playback.start(command));
    var child = initial.currentFormatAttempt().registration();
    streamingService
        .getAllSessions()
        .iterator()
        .next()
        .setLastAccessedAt(clock.instant().minus(Duration.ofHours(25)));
    streamingService.beforeNextEnd(() ->
        playback.onVideoCopyOutputMismatch(
            new VideoCopyOutputMismatchEvent(child, UUID.randomUUID(), "default")));

    reaper.reapSessions();
    work.forEach(Runnable::run);

    assertThat(playback.access(PlaybackSessionFixture.playbackRequest(initial, command))).isEmpty();
    assertThat(streamingService.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should mark handle as suspended when session is idle past timeout")
  void shouldMarkHandleAsSuspendedWhenIdlePastTimeout() {
    var session = buildSession(clock.instant().minusSeconds(120));
    streamingService.addSession(session);

    reaper.reapSessions();

    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.SUSPENDED);
  }

  @Test
  @DisplayName("Should preserve session when suspending idle session")
  void shouldPreserveSessionWhenSuspendingIdleSession() {
    var session = buildSession(clock.instant().minusSeconds(120));
    streamingService.addSession(session);

    reaper.reapSessions();

    assertThat(streamingService.accessSession(playbackRequest(session)).granted()).isPresent();
  }

  @Test
  @DisplayName("Should end stream session when idle past retention timeout")
  void shouldEndStreamSessionWhenIdlePastRetentionTimeout() {
    var session = buildSession(clock.instant().minusSeconds(90_000));
    streamingService.addSession(session);

    reaper.reapSessions();

    assertThat(streamingService.accessSession(playbackRequest(session)).granted()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should end only its own server instance's expired stream session when each instance runs its"
          + " reaper")
  void shouldEndOnlyItsOwnServerInstancesExpiredStreamSessionWhenEachInstanceRunsItsReaper() {
    var otherRegistry = new FakeRuntimeStreamSessionRegistry();
    var otherStreaming = new FakeCreatingStreamingService(otherRegistry);
    var otherReaper =
        reaperBuilder()
            .streamingService(otherStreaming)
            .producerLifecycle(
                StreamingRigFixture.streamingRigBuilder()
                    .transcodeExecutor(new FakeTranscodeExecutor())
                    .segmentStore(new FakeSegmentStore())
                    .properties(properties)
                    .runtimeRegistry(otherRegistry)
                    .build()
                    .lifecycle())
            .playbackSessionService(playbackServiceBuilder(otherStreaming).build())
            .build();
    var expired = buildSession(clock.instant().minusSeconds(90_000));
    streamingService.addSession(expired);
    otherStreaming.addSession(buildSession(clock.instant().minusSeconds(90_000)));

    otherReaper.reapSessions();
    var keptUntilItsOwnReaperRuns = streamingService.getAllSessions().contains(expired);
    reaper.reapSessions();

    assertThat(keptUntilItsOwnReaperRuns).isTrue();
    assertThat(otherStreaming.getAllSessions()).isEmpty();
    assertThat(streamingService.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should end a direct-play session when the retention passes without requests")
  void shouldEndDirectPlaySessionWhenRetentionPassesWithoutRequests() {
    var expired = StreamSessionFixture.directPlaySessionBuilder().build();
    expired.setLastAccessedAt(clock.instant().minus(Duration.ofHours(1)).minusSeconds(1));
    var recent = StreamSessionFixture.directPlaySessionBuilder().build();
    recent.setLastAccessedAt(clock.instant().minus(Duration.ofHours(1)).plusSeconds(60));
    streamingService.addSession(expired);
    streamingService.addSession(recent);

    reaper.reapSessions();

    assertThat(streamingService.getAllSessions()).containsExactly(recent);
  }

  @Test
  @DisplayName(
      "Should end a stream session idle past one hour when no ServerAdmin has changed the"
          + " retention")
  void shouldEndStreamSessionIdlePastOneHourWhenNoServerAdminHasChangedRetention() {
    var session = buildSession(clock.instant());
    streamingService.addSession(session);
    clock.advance(Duration.ofMinutes(61));

    reaper.reapSessions();

    assertThat(streamingService.accessSession(playbackRequest(session)).granted()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should close logical playback idle past one hour when its stream session is already gone")
  void shouldCloseLogicalPlaybackIdlePastOneHourWhenItsStreamSessionIsAlreadyGone() {
    playback = playbackServiceBuilder(streamingService).clock(clock).build();
    var command = startPlaybackBuilder().build();
    var initial = acceptedPlayback(playback.start(command));
    streamingService.endStreamSession(initial.currentFormatAttempt().registration());
    clock.advance(Duration.ofMinutes(61));

    reaperBuilder().build().reapSessions();

    assertThat(playback.access(PlaybackSessionFixture.playbackRequest(initial, command))).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep an idle session until the stored retention passes when it is three hours")
  void shouldKeepIdleSessionUntilStoredRetentionPassesWhenItIsThreeHours() {
    serverSettingsRepository.findAll().getFirst().setIdleSegmentRetentionMinutes(180);
    var session = buildSession(clock.instant());
    streamingService.addSession(session);
    clock.advance(Duration.ofHours(2));

    reaper.reapSessions();

    assertThat(streamingService.accessSession(playbackRequest(session)).granted()).isPresent();

    clock.advance(Duration.ofMinutes(61));
    reaper.reapSessions();

    assertThat(streamingService.accessSession(playbackRequest(session)).granted()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should still suspend an idle session and keep an old one when the retention cannot be read")
  void shouldStillSuspendIdleSessionAndKeepOldOneWhenRetentionCannotBeRead() {
    var idle = buildSession(clock.instant().minusSeconds(120));
    var old = buildSession(clock.instant().minus(Duration.ofHours(25)));
    streamingService.addSession(idle);
    streamingService.addSession(old);
    serverSettingsRepository.deleteAll();

    reaper.reapSessions();

    assertThat(idle.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.SUSPENDED);
    assertThat(streamingService.accessSession(playbackRequest(old)).granted()).isPresent();
    assertThat(
            meters
                .counter("streamarr.streaming.contained_failures", "operation", "retention_read")
                .count())
        .isEqualTo(1);
  }

  @Test
  @DisplayName("Should not suspend session when already suspended")
  void shouldNotSuspendSessionWhenAlreadySuspended() {
    var session = buildSession(clock.instant().minusSeconds(120));
    session.setHandle(StreamSessionFixture.mintHandle(1L, TranscodeStatus.SUSPENDED));
    streamingService.addSession(session);

    reaper.reapSessions();

    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.SUSPENDED);
    assertThat(streamingService.accessSession(playbackRequest(session)).granted()).isPresent();
  }

  @Test
  @DisplayName(
      "Should wait for the player again when it left after it played on from stored segments")
  void shouldWaitForThePlayerAgainWhenItLeftAfterItPlayedOnFromStoredSegments() {
    var session = buildSession(clock.instant().minusSeconds(120));
    streamingService.addSession(session);
    reaper.reapSessions();
    segments.addSegment(session.getRegistration(), "segment0.m4s", new byte[] {1});
    producerLifecycle.prepareRequestedVariant(
        session.getRegistration(), StreamSession.defaultVariant(), "segment0.m4s");
    assertThat(session.waitsForItsPlayer()).isFalse();

    reaper.reapSessions();

    assertThat(session.waitsForItsPlayer()).isTrue();
  }

  @Test
  @DisplayName(
      "Should wait for the player when a stream session without a job attempt gets no request")
  void shouldWaitForThePlayerWhenAStreamSessionWithoutAJobAttemptGetsNoRequest() {
    var withoutAVariant = StreamSessionFixture.defaultSessionBuilder().build();
    withoutAVariant.setLastAccessedAt(clock.instant().minusSeconds(120));
    var failed = buildSession(clock.instant().minusSeconds(120));
    failed.setHandle(StreamSessionFixture.mintHandle(1L, TranscodeStatus.FAILED));
    streamingService.addSession(withoutAVariant);
    streamingService.addSession(failed);

    reaper.reapSessions();

    assertThat(withoutAVariant.waitsForItsPlayer()).isTrue();
    assertThat(failed.waitsForItsPlayer()).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep a suspended direct play until the retention passes when its player stays away")
  void shouldKeepASuspendedDirectPlayUntilTheRetentionPassesWhenItsPlayerStaysAway() {
    var directPlay = idleDirectPlay();
    streamingService.addSession(directPlay);

    reaper.reapSessions();
    clock.advance(Duration.ofMinutes(57));
    reaper.reapSessions();

    assertThat(directPlay.waitsForItsPlayer()).isTrue();
    assertThat(streamingService.getAllSessions()).containsExactly(directPlay);

    clock.advance(Duration.ofMinutes(2));
    reaper.reapSessions();

    assertThat(streamingService.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should not suspend a direct play when its player reports after the sweep found it idle")
  void shouldNotSuspendADirectPlayWhenItsPlayerReportsAfterTheSweepFoundItIdle() {
    var registry = new FakeRuntimeStreamSessionRegistry();
    streamingService = new FakeCreatingStreamingService(registry);
    var directPlay = idleDirectPlay();
    streamingService.addSession(directPlay);
    var sessionMutex = new PausingMutexFactory();
    producerLifecycle = lifecycleOver(registry, sessionMutex);
    var timelineReports = timelineReportsFor(registry, producerLifecycle);
    // The sweep found the direct play idle and has yet to take its mutex.
    sessionMutex.beforeThisThreadsNextLock(() -> reportThatItPlays(timelineReports, directPlay));

    reaperBuilder().build().reapSessions();

    assertThat(directPlay.waitsForItsPlayer()).isFalse();
  }

  @Test
  @DisplayName(
      "Should end a direct play's suspension when its player reports while the sweep suspends it")
  void shouldEndADirectPlaysSuspensionWhenItsPlayerReportsWhileTheSweepSuspendsIt()
      throws Exception {
    var sweepSuspends = new CountDownLatch(1);
    var sessionMutex = new ContendedMutexFactory();
    // It holds the sweep before the mark. The sweep reads the last access from before the report.
    var registry =
        new FakeRuntimeStreamSessionRegistry() {
          @Override
          public Optional<StreamSession> find(StreamSessionRegistration registration) {
            if (sessionMutex.getMutex(registration).isHeldByCurrentThread()) {
              sweepSuspends.countDown();
              awaitWithinBound(sessionMutex.contended);
            }

            return super.find(registration);
          }

          @Override
          public void updatePlaybackState(
              StreamSessionRegistration registration, int positionSeconds, PlaybackState state) {
            // The sweep has already read the last access.
          }
        };
    streamingService = new FakeCreatingStreamingService(registry);
    var directPlay = idleDirectPlay();
    streamingService.addSession(directPlay);
    producerLifecycle = lifecycleOver(registry, sessionMutex);
    var timelineReports = timelineReportsFor(registry, producerLifecycle);

    try (var report =
        BoundedTask.start(() -> {
          awaitWithinBound(sweepSuspends);
          reportThatItPlays(timelineReports, directPlay);
        })) {
      reaperBuilder().build().reapSessions();

      report.await(Duration.ofSeconds(5));
    }

    assertThat(directPlay.waitsForItsPlayer()).isFalse();
  }

  @Test
  @DisplayName(
      "Should leave every idle direct play to the next sweep when the stored progress cannot be"
          + " read")
  void shouldLeaveEveryIdleDirectPlayToTheNextSweepWhenTheStoredProgressCannotBeRead() {
    var databaseIsAway = new AtomicBoolean(true);
    storedProgress = progressThatCannotBeReadWhile(databaseIsAway);
    var directPlay = idleDirectPlay();
    var another = idleDirectPlay();
    streamingService.addSession(directPlay);
    streamingService.addSession(another);

    reaperBuilder().build().reapSessions();

    assertThat(directPlay.waitsForItsPlayer()).isFalse();
    assertThat(another.waitsForItsPlayer()).isFalse();
    assertThat(
            meters
                .counter(
                    "streamarr.streaming.contained_failures", "operation", "stored_progress_read")
                .count())
        .isEqualTo(2);

    databaseIsAway.set(false);
    reaperBuilder().build().reapSessions();

    assertThat(directPlay.waitsForItsPlayer()).isTrue();
    assertThat(another.waitsForItsPlayer()).isTrue();
  }

  @Test
  @DisplayName(
      "Should keep a direct play suspended until the stored progress that changed can be read")
  void shouldKeepADirectPlaySuspendedUntilTheStoredProgressThatChangedCanBeRead() {
    var databaseIsAway = new AtomicBoolean();
    storedProgress = progressThatCannotBeReadWhile(databaseIsAway);
    var directPlay = idleDirectPlay();
    streamingService.addSession(directPlay);
    var sweeps = reaperBuilder().build();
    sweeps.reapSessions();
    storedProgress.save(
        progressBuilder(directPlay.getAuthority().profileId(), directPlay.getMediaFileId())
            .sessionId(directPlay.getStreamSessionId())
            .build());

    databaseIsAway.set(true);
    sweeps.reapSessions();

    assertThat(directPlay.waitsForItsPlayer()).isTrue();

    databaseIsAway.set(false);
    sweeps.reapSessions();

    assertThat(directPlay.waitsForItsPlayer()).isFalse();
  }

  @Test
  @DisplayName(
      "Should not suspend a direct play when its player reports while the sweep reads the stored"
          + " progress")
  void shouldNotSuspendADirectPlayWhenItsPlayerReportsWhileTheSweepReadsTheStoredProgress() {
    var registry = new FakeRuntimeStreamSessionRegistry();
    streamingService = new FakeCreatingStreamingService(registry);
    var directPlay = idleDirectPlay();
    streamingService.addSession(directPlay);
    producerLifecycle = lifecycleOver(registry, new MutexFactory<>());
    var timelineReports = timelineReportsFor(registry, producerLifecycle);
    storedProgress =
        new FakeSessionProgressRepository() {
          @Override
          public Optional<SessionProgress> findBySessionId(UUID sessionId) {
            // On another thread, the report would wait here if the read held the session mutex.
            finishWithinBound(() -> reportThatItPlays(timelineReports, directPlay));
            return super.findBySessionId(sessionId);
          }
        };

    reaperBuilder().build().reapSessions();

    assertThat(directPlay.waitsForItsPlayer()).isFalse();
  }

  @Test
  @DisplayName("Should suspend an idle HLS stream session when its stored progress just changed")
  void shouldSuspendAnIdleHlsStreamSessionWhenItsStoredProgressJustChanged() {
    var session = buildSession(clock.instant().minusSeconds(120));
    streamingService.addSession(session);
    storedProgress.save(
        progressBuilder(session.getAuthority().profileId(), session.getMediaFileId())
            .sessionId(session.getStreamSessionId())
            .build());

    reaper.reapSessions();

    assertThat(session.isSuspended()).isTrue();
  }

  @Test
  @DisplayName("Should keep a failed variant failed when its stream session gets no request")
  void shouldKeepAFailedVariantFailedWhenItsStreamSessionGetsNoRequest() {
    var session = buildSession(clock.instant().minusSeconds(120));
    session.setHandle(StreamSessionFixture.mintHandle(1L, TranscodeStatus.FAILED));
    streamingService.addSession(session);

    reaper.reapSessions();

    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.FAILED);
    assertThat(streamingService.accessSession(playbackRequest(session)).granted()).isPresent();
  }

  @Test
  @DisplayName("Should stop executor when suspending idle session")
  void shouldStopExecutorWhenSuspendingIdleSession() {
    var session = buildSession(clock.instant().minusSeconds(120));
    streamingService.addSession(session);

    reaper.reapSessions();

    assertThat(executor.getStopped()).contains(session.getStreamSessionId());
  }

  @Test
  @DisplayName("Should preserve session when recently accessed")
  void shouldPreserveSessionWhenRecentlyAccessed() {
    var session = buildSession(clock.instant().minusSeconds(10));
    streamingService.addSession(session);

    reaper.reapSessions();

    assertThat(streamingService.accessSession(playbackRequest(session)).granted()).isPresent();
  }

  @Test
  @DisplayName("Should leave dead producer handles untouched when session is recently accessed")
  void shouldLeaveDeadProducerHandlesUntouchedWhenSessionIsRecentlyAccessed() {
    var session = buildSession(clock.instant().minusSeconds(10));
    session.setHandle(StreamSessionFixture.mintHandle(1234L, TranscodeStatus.ACTIVE));
    streamingService.addSession(session);
    executor.markDead(session.getStreamSessionId());

    reaper.reapSessions();

    // Dead-producer detection and recovery happen at request time, never on the reaper's timer.
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
    assertThat(session.getHandle().orElseThrow().processId()).hasValue(1234L);
  }

  @Test
  @DisplayName("Should not change handles when all variants are running")
  void shouldNotChangeHandlesWhenAllVariantsRunning() {
    var session = buildAbrSession(clock.instant().minusSeconds(10));
    streamingService.addSession(session);

    reaper.reapSessions();

    assertThat(session.getVariantHandle("1080p").orElseThrow().status())
        .isEqualTo(TranscodeStatus.ACTIVE);
    assertThat(session.getVariantHandle("720p").orElseThrow().status())
        .isEqualTo(TranscodeStatus.ACTIVE);
  }

  @Test
  @DisplayName("Should skip already failed handles when suspending idle session")
  void shouldSkipAlreadyFailedHandlesWhenSuspendingIdleSession() {
    var session = buildSession(clock.instant().minusSeconds(120));
    session.setVariantHandle(
        "1080p", StreamSessionFixture.mintHandle(100L, TranscodeStatus.ACTIVE));
    session.setVariantHandle("720p", StreamSessionFixture.mintHandle(101L, TranscodeStatus.FAILED));

    executor.start(
        TranscodeRequest.builder()
            .registration(session.getRegistration())
            .sourcePath(Path.of("/media/movie.mkv"))
            .targetSegmentDuration(6)
            .transcodeDecision(session.getTranscodeDecision())
            .width(1920)
            .height(1080)
            .bitrate(5_000_000)
            .variantLabel("1080p")
            .encoderPreset(Optional.of(EncoderPreset.FASTER))
            .build());

    streamingService.addSession(session);

    reaper.reapSessions();

    assertThat(session.getVariantHandle("1080p").orElseThrow().status())
        .isEqualTo(TranscodeStatus.SUSPENDED);
    assertThat(session.getVariantHandle("720p").orElseThrow().status())
        .isEqualTo(TranscodeStatus.FAILED);
  }

  @Test
  @DisplayName("Should keep reaping remaining sessions when one session fails to suspend")
  void shouldKeepReapingRemainingSessionsWhenOneSessionFailsToSuspend() {
    var failing = buildSession(clock.instant().minusSeconds(120));
    var expired = buildSession(clock.instant().minusSeconds(90_000));
    streamingService.addSession(failing);
    streamingService.addSession(expired);
    executor.failOnStop(failing.getStreamSessionId());

    assertThatNoException().isThrownBy(reaper::reapSessions);

    assertThat(streamingService.accessSession(playbackRequest(expired)).granted()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep the job attempt running when a request arrives after the sweep found the stream session idle")
  void shouldKeepTheJobAttemptRunningWhenARequestArrivesAfterTheSweepFoundTheStreamSessionIdle() {
    var registry = new FakeRuntimeStreamSessionRegistry();
    streamingService = new FakeCreatingStreamingService(registry);
    var session = StreamSessionFixture.defaultSessionBuilder().build();
    var sessionId = session.getStreamSessionId();
    streamingService.addSession(session);
    var beforeTheNextLock = new AtomicReference<Runnable>(() -> {});
    producerLifecycle =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(executor)
            .segmentStore(new FakeSegmentStore())
            .properties(properties)
            .runtimeRegistry(registry)
            .sessionMutex(
                new MutexFactory<>() {
                  @Override
                  public ReentrantLock getMutex(StreamSessionRegistration registration) {
                    beforeTheNextLock.getAndSet(() -> {}).run();
                    return super.getMutex(registration);
                  }
                })
            .build()
            .lifecycle();
    producerLifecycle.startListedVariant(session, firstListedVariant(session));
    var runningAttempt = session.getHandle().orElseThrow().attemptId();
    session.setLastAccessedAt(clock.instant().minusSeconds(120));
    // The sweep found the stream session idle and has yet to take its mutex.
    beforeTheNextLock.set(
        () -> registry.touch(registry.registrationOf(sessionId), clock.instant()));

    reaperBuilder().build().reapSessions();

    assertThat(executor.getStopped()).isEmpty();
    assertThat(executor.isRunning(reg(sessionId), StreamSession.defaultVariant())).isTrue();
    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(runningAttempt);
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
  }

  @Test
  @DisplayName(
      "Should deliver from a new job attempt when a request arrives while the sweep suspends the stream session")
  void shouldDeliverFromANewJobAttemptWhenARequestArrivesWhileTheSweepSuspendsTheStreamSession()
      throws Exception {
    var registry = new FakeRuntimeStreamSessionRegistry();
    streamingService = new FakeCreatingStreamingService(registry);
    var session = StreamSessionFixture.defaultSessionBuilder().build();
    streamingService.addSession(session);
    var store = new FakeSegmentStore();
    var heldRequests = new HeldSegmentRequests(meters);
    var sweepStopsTheJobAttempt = new CountDownLatch(1);
    var sessionMutex = new ContendedMutexFactory();
    executor =
        new FakeTranscodeExecutor() {
          @Override
          public void stop(StreamSessionRegistration registration) {
            sweepStopsTheJobAttempt.countDown();
            awaitWithinBound(sessionMutex.contended);
            super.stop(registration);
          }

          @Override
          public TranscodeHandle start(TranscodeRequest request) {
            var handle = super.start(request);
            var firstSegment = SegmentNames.mediaSegmentName(request.startSequenceNumber());
            store.addSegment(request.registration(), firstSegment, new byte[] {1});
            heldRequests.wakeVariant(request.registration(), request.variantLabel());
            return handle;
          }
        };
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(executor)
            .segmentStore(store)
            .properties(properties)
            .runtimeRegistry(registry)
            .heldRequests(heldRequests)
            .sessionMutex(sessionMutex)
            .build();
    producerLifecycle = rig.lifecycle();
    producerLifecycle.startListedVariant(session, firstListedVariant(session));
    var stoppedAttempt = session.getHandle().orElseThrow().attemptId();
    session.setLastAccessedAt(clock.instant().minusSeconds(120));

    try (var request =
        BoundedTask.start(() -> {
          awaitWithinBound(sweepStopsTheJobAttempt);
          registry.touch(session.getRegistration(), clock.instant());
          return rig.coordinator()
              .deliver(session.getRegistration(), StreamSession.defaultVariant(), "segment5.m4s");
        })) {
      reaperBuilder().build().reapSessions();

      assertThat(request.await(Duration.ofSeconds(5))).isInstanceOf(SegmentDelivery.Ready.class);
    }

    assertThat(executor.getStopped()).containsExactly(session.getStreamSessionId());
    assertThat(executor.isRunning(session.getRegistration(), StreamSession.defaultVariant()))
        .isTrue();
    assertThat(session.getHandle().orElseThrow().attemptId()).isNotEqualTo(stoppedAttempt);
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
  }

  /** Its one mutex reports the first thread that finds it held, just before that thread waits. */
  private static final class ContendedMutexFactory extends MutexFactory<StreamSessionRegistration> {

    private final CountDownLatch contended = new CountDownLatch(1);
    private final ReentrantLock mutex =
        new ReentrantLock() {
          @Override
          public void lock() {
            if (tryLock()) {
              return;
            }

            contended.countDown();
            super.lock();
          }
        };

    @Override
    public ReentrantLock getMutex(StreamSessionRegistration registration) {
      return mutex;
    }
  }

  private static void awaitWithinBound(CountDownLatch latch) {
    try {
      assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted at the race point", interrupted);
    }
  }

  private static void finishWithinBound(BoundedTask.Action action) {
    try {
      BoundedTask.runWithin(Duration.ofSeconds(5), action);
    } catch (Exception failure) {
      throw new AssertionError("The action did not finish", failure);
    }
  }

  private SessionReaper.SessionReaperBuilder reaperBuilder() {
    return SessionReaper.builder()
        .streamingService(streamingService)
        .properties(properties)
        .producerLifecycle(producerLifecycle)
        .playbackSessionService(playback)
        .serverSettings(serverSettings)
        .sessionProgress(storedProgress)
        .otherHolders(_ -> false)
        .segmentFolderSpace(() -> 1.0)
        .meterRegistry(meters)
        .containedFailures(new ContainedFailureMetrics(meters))
        .clock(clock);
  }

  private static FakeSessionProgressRepository progressThatCannotBeReadWhile(
      AtomicBoolean databaseIsAway) {
    return new FakeSessionProgressRepository() {
      @Override
      public Optional<SessionProgress> findBySessionId(UUID sessionId) {
        if (databaseIsAway.get()) {
          throw new DataAccessResourceFailureException("The database is away");
        }

        return super.findBySessionId(sessionId);
      }
    };
  }

  private StreamSession idleDirectPlay() {
    var directPlay = StreamSessionFixture.directPlaySessionBuilder().build();
    directPlay.setLastAccessedAt(clock.instant().minusSeconds(120));
    return directPlay;
  }

  private ProducerLifecycleService lifecycleOver(
      FakeRuntimeStreamSessionRegistry registry,
      MutexFactory<StreamSessionRegistration> sessionMutex) {
    return StreamingRigFixture.streamingRigBuilder()
        .transcodeExecutor(executor)
        .segmentStore(segments)
        .properties(properties)
        .runtimeRegistry(registry)
        .sessionMutex(sessionMutex)
        .build()
        .lifecycle();
  }

  private static void reportThatItPlays(
      SessionProgressService timelineReports, StreamSession session) {
    timelineReports.reportStreamSessionTimeline(
        identityFor(session.getAuthority()),
        session.getStreamSessionId(),
        30,
        PlaybackState.PLAYING);
  }

  private StreamSession buildSession(Instant lastAccessedAt) {
    var session = StreamSessionFixture.buildActiveSession();
    session.setLastAccessedAt(lastAccessedAt);
    return session;
  }

  private StreamSession buildAbrSession(Instant lastAccessedAt) {
    var session = StreamSessionFixture.buildActiveSession();
    session.setLastAccessedAt(lastAccessedAt);

    session.setVariantHandle(
        "1080p", StreamSessionFixture.mintHandle(100L, TranscodeStatus.ACTIVE));
    session.setVariantHandle("720p", StreamSessionFixture.mintHandle(101L, TranscodeStatus.ACTIVE));

    executor.start(
        TranscodeRequest.builder()
            .registration(session.getRegistration())
            .sourcePath(Path.of("/media/movie.mkv"))
            .targetSegmentDuration(6)
            .transcodeDecision(session.getTranscodeDecision())
            .width(1920)
            .height(1080)
            .bitrate(5_000_000)
            .variantLabel("1080p")
            .encoderPreset(Optional.of(EncoderPreset.FASTER))
            .build());
    executor.start(
        TranscodeRequest.builder()
            .registration(session.getRegistration())
            .sourcePath(Path.of("/media/movie.mkv"))
            .targetSegmentDuration(6)
            .transcodeDecision(session.getTranscodeDecision())
            .width(1280)
            .height(720)
            .bitrate(3_000_000)
            .variantLabel("720p")
            .encoderPreset(Optional.of(EncoderPreset.FASTER))
            .build());

    return session;
  }
}
