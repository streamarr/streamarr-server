package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.accountScopedBuilder;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.ServerSettingsFixture.defaultServerSettings;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeSessionProgressRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.StreamSessionFolders;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.SegmentFolderSpace;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("UnitTest")
@DisplayName("Session Reaper Disk Pressure Tests")
class SessionReaperDiskPressureTest {

  // The folder's file system holds this many bytes; the stored segments fill part of it.
  private static final long CAPACITY_BYTES = 1_000;

  @TempDir private Path segmentFolder;

  private final MutableClock clock = new MutableClock();
  private final FakeRuntimeStreamSessionRegistry registry = new FakeRuntimeStreamSessionRegistry();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final Map<UUID, Path> folders = new HashMap<>();
  private LocalSegmentStore segmentStore;
  private StreamSessionService streamingService;
  private final FakeTranscodeExecutor executor = new FakeTranscodeExecutor();
  private ProducerLifecycleService producerLifecycle;
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private PlaybackSessionService playback;

  @BeforeEach
  void setUp() {
    segmentStore = new LocalSegmentStore(segmentFolder);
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
            .heldRequests(executor.heldSegmentRequests())
            .build();
    producerLifecycle = rig.lifecycle();
    streamingService =
        streamSessionServiceBuilder()
            .mediaFileRepository(new FakeMediaFileRepository())
            .connectedWorkers(executor)
            .segmentStore(segmentStore)
            .playbackProbeService(
                playbackProbeServiceBuilder(new FakeMediaFileContainerInfoRepository()).build())
            .transcodeDecisionService(new TranscodeDecisionService(properties, meters))
            .qualityLadderService(new QualityLadderService())
            .properties(properties)
            .authorityGate(new FakePlaybackAuthorityGate())
            .runtimeRegistry(registry)
            .producerLifecycle(producerLifecycle)
            .deliveryCoordinator(rig.coordinator())
            .unservedSegments(rig.unservedSegments())
            .meterRegistry(meters)
            .build();
    playback = playbackServiceBuilder(streamingService).clock(clock).eventPublisher(events).build();
  }

  @Test
  @DisplayName(
      "Should delete the oldest idle sessions until a tenth of the disk is free when the segment"
          + " folder's disk is nearly full")
  void shouldDeleteOldestIdleSessionsUntilTenthOfDiskIsFreeWhenSegmentFolderDiskIsNearlyFull() {
    var idleFiveMinutes = storedSession(Duration.ofMinutes(5), 400);
    var oldest = storedSession(Duration.ofMinutes(50), 40);
    var active = storedSession(Duration.ofSeconds(10), 470);
    var idleThirtyMinutes = storedSession(Duration.ofMinutes(30), 40);

    reaperReading(new StoredSegmentBytes(segmentFolder)).reapSessions();

    assertThat(streamingService.getAllSessions())
        .extracting(StreamSession::getStreamSessionId)
        .containsExactlyInAnyOrder(idleFiveMinutes, active);
    assertThat(folders.get(oldest)).doesNotExist();
    assertThat(folders.get(idleThirtyMinutes)).doesNotExist();
    assertThat(folders.get(idleFiveMinutes)).exists();
    assertThat(folders.get(active)).exists();
    assertThat(meters.counter("streamarr.streaming.disk_pressure_evictions").count()).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "Should evict only the idle HLS session when an older idle direct-play session holds no"
          + " segments")
  void shouldEvictOnlyIdleHlsSessionWhenOlderIdleDirectPlaySessionHoldsNoSegments() {
    var directPlay = idleDirectPlaySession(Duration.ofMinutes(50));
    var hls = storedSession(Duration.ofMinutes(30), 950);

    reaperReading(new StoredSegmentBytes(segmentFolder)).reapSessions();

    assertThat(streamingService.getAllSessions())
        .extracting(StreamSession::getStreamSessionId)
        .containsExactly(directPlay);
    assertThat(folders.get(hls)).doesNotExist();
    assertThat(meters.counter("streamarr.streaming.disk_pressure_evictions").count()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should keep every active session when the segment folder's disk stays nearly full")
  void shouldKeepEveryActiveSessionWhenSegmentFolderDiskStaysNearlyFull() {
    var first = storedSession(Duration.ofSeconds(10), 470);
    var second = storedSession(Duration.ofSeconds(50), 480);

    reaperReading(new StoredSegmentBytes(segmentFolder)).reapSessions();

    assertThat(streamingService.getAllSessions())
        .extracting(StreamSession::getStreamSessionId)
        .containsExactlyInAnyOrder(first, second);
    assertThat(folders.get(first)).exists();
    assertThat(folders.get(second)).exists();
    assertThat(meters.counter("streamarr.streaming.disk_pressure_evictions").count()).isZero();
  }

  @Test
  @DisplayName("Should keep idle sessions when a tenth of the segment folder's disk is free")
  void shouldKeepIdleSessionsWhenTenthOfSegmentFolderDiskIsFree() {
    var oldest = storedSession(Duration.ofMinutes(50), 450);
    var newest = storedSession(Duration.ofMinutes(5), 450);

    reaperReading(new StoredSegmentBytes(segmentFolder)).reapSessions();

    assertThat(streamingService.getAllSessions())
        .extracting(StreamSession::getStreamSessionId)
        .containsExactlyInAnyOrder(oldest, newest);
    assertThat(meters.counter("streamarr.streaming.disk_pressure_evictions").count()).isZero();
  }

  @Test
  @DisplayName(
      "Should keep an idle session and evict the next when a request reaches it during eviction")
  void shouldKeepIdleSessionAndEvictNextWhenRequestReachesItDuringEviction() {
    var resumed = storedSession(Duration.ofMinutes(50), 450);
    var next = storedSession(Duration.ofMinutes(30), 450);
    var segmentBytes = new StoredSegmentBytes(segmentFolder);
    SegmentFolderSpace resumeBeforeFirstRead =
        () -> {
          registry.touch(registry.registrationOf(resumed), clock.instant());
          return segmentBytes.freeFraction() - 0.05;
        };

    reaperReading(resumeBeforeFirstRead).reapSessions();

    assertThat(streamingService.getAllSessions())
        .extracting(StreamSession::getStreamSessionId)
        .containsExactly(resumed);
    assertThat(folders.get(next)).doesNotExist();
    assertThat(meters.counter("streamarr.streaming.disk_pressure_evictions").count()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should keep an idle session and evict the next when a request reaches it just before its"
          + " removal")
  void shouldKeepIdleSessionAndEvictNextWhenRequestReachesItJustBeforeItsRemoval() {
    var resumed = StreamSessionFixture.defaultSessionBuilder().build();
    var resumedId = resumed.getStreamSessionId();
    playAgain(resumed);
    resumed.setLastAccessedAt(clock.instant().minus(Duration.ofMinutes(50)));
    var resumedFolder =
        StreamSessionFolders.createdBy(
            segmentFolder,
            () -> segmentStore.storeSegment(reg(resumedId), "segment0.m4s", new byte[450]));
    var next = storedSession(Duration.ofMinutes(30), 450);
    registry.beforeNextRemoval(
        () -> registry.touch(registry.registrationOf(resumedId), clock.instant()));
    SegmentFolderSpace nearlyFull =
        () -> new StoredSegmentBytes(segmentFolder).freeFraction() - 0.05;

    reaperReading(nearlyFull).reapSessions();

    assertThatThePlaybackSessionPlays(resumed);
    assertThat(resumedFolder.resolve("segment0.m4s")).hasSize(450);
    assertThat(folders.get(next)).doesNotExist();
    assertThat(meters.counter("streamarr.streaming.disk_pressure_evictions").count()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should play again at once when a request starts the stream session again while its eviction"
          + " closes the playback session")
  void
      shouldPlayAgainAtOnceWhenARequestStartsTheStreamSessionAgainWhileItsEvictionClosesThePlaybackSession() {
    var evicted = StreamSessionFixture.defaultSessionBuilder().build();
    var replacement = sameSessionStartedAgain(evicted);
    playAgain(evicted);
    evicted.setLastAccessedAt(clock.instant().minus(Duration.ofMinutes(5)));
    events.whilePublishing(_ -> {
      if (!playback.holds(evicted.getPlaybackSessionId())) {
        playAgain(replacement);
      }
    });

    reaperReading(() -> 0.05).reapSessions();

    assertThatThePlaybackSessionPlays(replacement);
  }

  private static StreamSession sameSessionStartedAgain(StreamSession ended) {
    return StreamSessionFixture.defaultSessionBuilder()
        .registration(StreamSessionRegistration.forStartOf(ended.getStreamSessionId()))
        .playbackSessionId(ended.getPlaybackSessionId())
        .mediaFileId(ended.getMediaFileId())
        .authority(ended.getAuthority())
        .build();
  }

  private void playAgain(StreamSession session) {
    playback.startAgain(
        StartPlaybackSessionAgainCommand.builder()
            .playbackSessionId(session.getPlaybackSessionId())
            .identity(StreamSessionFixture.identityFor(session.getAuthority()))
            .streamSession(session)
            .build());
  }

  private void assertThatThePlaybackSessionPlays(StreamSession session) {
    var request =
        new PlaybackSessionRequest(
            session.getPlaybackSessionId(),
            StreamSessionFixture.identityFor(session.getAuthority()));
    assertThat(streamingService.getAllSessions()).containsExactly(session);
    assertThat(playback.access(request))
        .map(PlaybackSessionSnapshot::currentFormatAttempt)
        .contains(new PlaybackFormatAttempt.Ready(session));
  }

  @Test
  @DisplayName("Should keep evicting the next idle session when ending one fails")
  void shouldKeepEvictingNextIdleSessionWhenEndingOneFails() {
    var failing = storedSession(Duration.ofMinutes(50), 40);
    var next = storedSession(Duration.ofMinutes(30), 40);
    var idleFiveMinutes = storedSession(Duration.ofMinutes(5), 400);
    var active = storedSession(Duration.ofSeconds(10), 470);
    executor.failOnStop(failing);

    reaperReading(new StoredSegmentBytes(segmentFolder)).reapSessions();

    assertThat(streamingService.getAllSessions())
        .extracting(StreamSession::getStreamSessionId)
        .containsExactlyInAnyOrder(idleFiveMinutes, active);
    assertThat(folders.get(next)).doesNotExist();
    assertThat(meters.counter("streamarr.streaming.disk_pressure_evictions").count()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should still end expired sessions and count the failure when the free space cannot be read")
  void shouldStillEndExpiredSessionsAndCountFailureWhenFreeSpaceCannotBeRead() {
    var expired = storedSession(Duration.ofMinutes(61), 100);
    var idle = storedSession(Duration.ofMinutes(5), 100);

    reaperReading(
            () -> {
              throw new UncheckedIOException(new IOException("file system unavailable"));
            })
        .reapSessions();

    assertThat(streamingService.getAllSessions())
        .extracting(StreamSession::getStreamSessionId)
        .containsExactly(idle);
    assertThat(folders.get(expired)).doesNotExist();
    assertThat(containedFailures("disk_space_read")).isEqualTo(1);
  }

  private SessionReaper reaperReading(SegmentFolderSpace space) {
    return reaperBuilderReading(space).build();
  }

  @Test
  @DisplayName("Should still evict the oldest idle session when the retention cannot be read")
  void shouldStillEvictOldestIdleSessionWhenRetentionCannotBeRead() {
    var oldest = storedSession(Duration.ofMinutes(50), 100);
    var newest = storedSession(Duration.ofMinutes(5), 850);
    var missingSettings = new FakeServerSettingsRepository();
    missingSettings.deleteAll();

    reaperBuilderReading(new StoredSegmentBytes(segmentFolder))
        .serverSettings(
            new ServerSettingsService(
                new FakeAuthorizationService(accountScopedBuilder().build()),
                missingSettings,
                _ -> {}))
        .build()
        .reapSessions();

    assertThat(streamingService.getAllSessions())
        .extracting(StreamSession::getStreamSessionId)
        .containsExactly(newest);
    assertThat(folders.get(oldest)).doesNotExist();
    assertThat(containedFailures("retention_read")).isEqualTo(1);
  }

  private double containedFailures(String operation) {
    return meters.counter("streamarr.streaming.contained_failures", "operation", operation).count();
  }

  private SessionReaper.SessionReaperBuilder reaperBuilderReading(SegmentFolderSpace space) {
    return SessionReaper.builder()
        .streamingService(streamingService)
        .properties(
            StreamingProperties.builder()
                .targetSegmentDuration(Duration.ofSeconds(6))
                .sessionTimeout(Duration.ofSeconds(60))
                .build())
        .producerLifecycle(producerLifecycle)
        .playbackSessionService(playback)
        .serverSettings(defaultServerSettings())
        .sessionProgress(new FakeSessionProgressRepository())
        .otherHolders(_ -> false)
        .segmentFolderSpace(space)
        .meterRegistry(meters)
        .containedFailures(new ContainedFailureMetrics(meters))
        .clock(clock);
  }

  private UUID storedSession(Duration idleFor, int segmentBytes) {
    var session = StreamSessionFixture.buildActiveSession();
    session.setLastAccessedAt(clock.instant().minus(idleFor));
    registry.register(session);
    segmentStore.acceptSegmentsOf(session.getRegistration());
    var sessionId = session.getStreamSessionId();
    var folder =
        StreamSessionFolders.createdBy(
            segmentFolder,
            () ->
                segmentStore.storeSegment(reg(sessionId), "segment0.m4s", new byte[segmentBytes]));
    folders.put(sessionId, folder);
    return sessionId;
  }

  private UUID idleDirectPlaySession(Duration idleFor) {
    var session = StreamSessionFixture.directPlaySessionBuilder().build();
    session.setLastAccessedAt(clock.instant().minus(idleFor));
    registry.register(session);
    return session.getStreamSessionId();
  }

  /** Reads the free share of a file system that holds only the segment folder's files. */
  private record StoredSegmentBytes(Path folder) implements SegmentFolderSpace {

    @Override
    public double freeFraction() {
      try (var files = Files.walk(folder)) {
        var used = files.filter(Files::isRegularFile).mapToLong(StoredSegmentBytes::size).sum();
        return (double) (CAPACITY_BYTES - used) / CAPACITY_BYTES;
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    private static long size(Path file) {
      try {
        return Files.size(file);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }
}
