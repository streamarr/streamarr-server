package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.defaultIdentityBuilder;
import static com.streamarr.server.fixtures.HlsStreamingServiceFixture.hlsStreamingServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.ServerSettingsFixture.defaultServerSettings;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Stream Request Activity Tests")
class StreamRequestActivityTest {

  private static final Duration SESSION_TIMEOUT = Duration.ofSeconds(60);
  private static final Duration BOUND = Duration.ofSeconds(5);

  // Starts at the wall clock, which the streaming service stamps on each request it counts.
  private final MutableClock clock = new MutableClock(new AtomicReference<>(Instant.now()));
  private final FakeMediaFileRepository mediaFileRepository = new FakeMediaFileRepository();
  private final FakeTranscodeExecutor worker = new FakeTranscodeExecutor();
  private final FakePlaybackAuthorityGate liveCheck = new FakePlaybackAuthorityGate();
  private final CountDownLatch liveCheckWaitsOnPostgres = new CountDownLatch(1);
  private final CountDownLatch postgresAnswers = new CountDownLatch(1);
  private HlsStreamingService streamingService;
  private SessionReaper reaper;

  @BeforeEach
  void setUp() {
    var meters = new SimpleMeterRegistry();
    var properties =
        StreamingProperties.builder()
            .targetSegmentDuration(Duration.ofSeconds(6))
            .sessionTimeout(SESSION_TIMEOUT)
            .build();
    var registry = new FakeRuntimeStreamSessionRegistry();
    var segmentStore = new FakeSegmentStore();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(worker)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(registry)
            .heldRequests(worker.heldSegmentRequests())
            .build();
    var probeResults = new FakeMediaFileContainerInfoRepository();
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    streamingService =
        hlsStreamingServiceBuilder()
            .mediaFileRepository(mediaFileRepository)
            .transcodeExecutor(worker)
            .segmentStore(segmentStore)
            .playbackProbeService(playbackProbeServiceBuilder(probeResults).build())
            .transcodeDecisionService(new TranscodeDecisionService(properties, meters))
            .qualityLadderService(new QualityLadderService())
            .properties(properties)
            .authorityGate(liveCheck)
            .runtimeRegistry(registry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(rig.coordinator())
            .unservedSegments(rig.unservedSegments())
            .meterRegistry(meters)
            .build();
    reaper =
        SessionReaper.builder()
            .streamingService(streamingService)
            .properties(properties)
            .producerLifecycle(rig.lifecycle())
            .playbackSessionService(playbackServiceBuilder(streamingService).clock(clock).build())
            .serverSettings(defaultServerSettings())
            .segmentFolderSpace(() -> 1.0)
            .meterRegistry(meters)
            .containedFailures(new ContainedFailureMetrics(meters))
            .clock(clock)
            .build();
  }

  @Test
  @DisplayName(
      "Should keep job attempts running when the live check of a valid stream request stalls past"
          + " the session timeout")
  void shouldKeepJobAttemptsRunningWhenLiveCheckOfValidStreamRequestStallsPastSessionTimeout()
      throws Exception {
    var session = streamSessionLastRequestedOneSessionTimeoutAgo();
    var runningJobAttempts = worker.getRunningCount();
    stallTheNextLiveCheckOnPostgres();

    try (var request =
        BoundedTask.start(
            () -> streamingService.accessSession(streamRequest(session, session.getAuthority())))) {
      assertThat(liveCheckWaitsOnPostgres.await(BOUND.toMillis(), TimeUnit.MILLISECONDS))
          .as("the stream request waits in the live check")
          .isTrue();

      reaper.reapSessions();

      postgresAnswers.countDown();
      request.await(BOUND);
    }

    assertThat(worker.getRunningCount())
        .as("job attempts still running after the reaper's sweep")
        .isPositive()
        .isEqualTo(runningJobAttempts);
  }

  @Test
  @DisplayName(
      "Should suspend job attempts after the session timeout when the stream request's token names"
          + " another Profile")
  void shouldSuspendJobAttemptsAfterSessionTimeoutWhenStreamRequestsTokenNamesAnotherProfile() {
    var session = streamSessionLastRequestedOneSessionTimeoutAgo();
    var anotherProfile = defaultPlaybackAuthorityBuilder().build();

    streamingService.accessSession(streamRequest(session, anotherProfile));
    reaper.reapSessions();

    assertThat(worker.getRunningCount())
        .as("job attempts still running after the reaper's sweep")
        .isZero();
  }

  // The live check waits as a query on a stalled PostgreSQL does, until the test lets it answer.
  private void stallTheNextLiveCheckOnPostgres() {
    liveCheck.onNextCheck(
        () -> {
          liveCheckWaitsOnPostgres.countDown();
          try {
            postgresAnswers.await();
          } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
          }
        });
  }

  private StreamSession streamSessionLastRequestedOneSessionTimeoutAgo() {
    var file =
        mediaFileRepository.save(
            MediaFile.builder()
                .filepathUri("file:///media/movies/test.mkv")
                .filename("test.mkv")
                .status(MediaFileStatus.MATCHED)
                .size(1_000_000L)
                .build());
    var session =
        accepted(
            streamingService.createSession(
                createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID()).build()));
    session.setLastAccessedAt(clock.instant().minus(SESSION_TIMEOUT).minusSeconds(1));
    return session;
  }

  // A request whose playback token verified and names the stream session and this Profile.
  private static PlaybackRequest streamRequest(StreamSession session, PlaybackAuthority profile) {
    return PlaybackRequest.builder()
        .streamSessionId(session.getSessionId())
        .identity(
            defaultIdentityBuilder()
                .authSessionId(profile.authSessionId())
                .accountId(profile.accountId())
                .householdId(profile.householdId())
                .contextHouseholdId(profile.householdId())
                .profileId(profile.profileId())
                .streamSessionId(session.getSessionId())
                .build())
        .delivery(StreamDelivery.HLS)
        .build();
  }
}
