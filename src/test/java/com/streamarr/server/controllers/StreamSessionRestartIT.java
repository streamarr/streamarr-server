package com.streamarr.server.controllers;

import static com.streamarr.server.support.PostgresLockTestSupport.backendPid;
import static com.streamarr.server.support.PostgresLockTestSupport.cancelOnceBlocked;
import static com.streamarr.server.support.PostgresLockTestSupport.waitersBehind;
import static com.streamarr.server.support.TestFixtureWork.runAsTestFixtureActor;
import static java.net.http.HttpResponse.BodyHandlers.ofByteArray;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Named.named;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.SessionRevocationReason;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.domain.subtitle.SubtitleFont;
import com.streamarr.server.domain.subtitle.SubtitleFontOutcome;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.auth.TokenSigningKeys;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.concurrency.MutexFactoryProvider;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentFolderSpace;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.SubtitleRenditionSource;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.events.HardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.SessionReaper;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.services.subtitle.SubtitleAttemptFile;
import com.streamarr.server.services.subtitle.SubtitleAttemptFolder;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.HangingCleanup;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.sql.DataSource;
import lombok.NonNull;
import lombok.SneakyThrows;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import tools.jackson.databind.ObjectMapper;

/**
 * A stream request starts the stream session again from the signed decisions in its URL when the
 * process holds neither it nor its playback session, as after a restart (ADR 0119). Each test
 * destroys the playback session through GraphQL, so the process lacks both.
 */
@Tag("IntegrationTest")
@DisplayName("Stream Session Restart Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = "streaming.remote.source-root=${java.io.tmpdir}")
class StreamSessionRestartIT extends AbstractIntegrationTest {

  private static final int SOURCE_LENGTH = 1000;
  private static final byte[] SEGMENT_BYTES = {1, 2, 3, 4};
  private static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(10);
  private static final String HELD_SEGMENT_REQUESTS = "streamarr.streaming.held_segment_requests";
  private static final String LIVE_AUTHORITY_TABLES = "auth_session, user_account, media_file";
  private static final byte[] FONT_BYTES = {5, 6, 7, 8, 9};
  private static final int FONT_ATTACHMENT = 4;
  private static final Pattern AUDIO_RENDITION_URI = Pattern.compile("URI=\"(audio/[^\"]+)\"");
  private static final FakeTranscodeExecutor FAKE_EXECUTOR = new FakeTranscodeExecutor();
  private static final FakeRuntimeStreamSessionRegistry REGISTRY =
      new FakeRuntimeStreamSessionRegistry();
  private static final PausingMutexes MUTEXES = new PausingMutexes();
  private static final AtomicReference<StreamSessionSubtitles> STORED_SUBTITLES =
      new AtomicReference<>(StreamSessionSubtitles.none());

  private static final String CAPABILITIES =
      """
      {
        video: [{
          codecFamily: H264
          codecProfiles: [{profile: H264_HIGH, maxLevel: 52}]
          maxBitDepth: 8, maxWidth: 3840, maxHeight: 2160, maxFrameRate: 60
          compatibleBases: [SDR], dolbyVisionProfiles: [], hdr10Plus: false
          hls: true, directPlayContainers: [MATROSKA, MP4, MOV], directPlaySampleEntries: [AVC1]
        }]
        audio: [{codec: AAC, maxChannels: 2, hls: true, directPlayContainers: [MATROSKA, MP4, MOV]}]
        selectsAudioTrackInDirectPlay: false
      }\
      """;

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private AuthSessionRepository authSessionRepository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private MediaFileContainerInfoRepository probeResults;
  @Autowired private StreamingService streamingService;
  @Autowired private PlaybackSessionService playbackSessionService;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private SegmentStore segmentStore;
  @Autowired private HeldSegmentRequests heldSegmentRequests;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private TokenSigningKeys signingKeys;
  @Autowired private StreamingProperties streamingProperties;
  @Autowired private ProducerLifecycleService producerLifecycle;
  @Autowired private ServerSettingsService serverSettings;
  @Autowired private SegmentFolderSpace segmentFolderSpace;
  @Autowired private ContainedFailureMetrics containedFailures;
  @Autowired private SubtitleDocumentStore subtitleDocuments;
  @Autowired private ApplicationEventPublisher eventPublisher;

  @TestBean JobAttemptControl jobAttemptControl;
  @TestBean SubtitleRenditionSource subtitleRenditionSource;
  @TestBean RuntimeStreamSessionRegistry runtimeStreamSessionRegistry;
  @TestBean MutexFactoryProvider mutexFactoryProvider;

  @TempDir private Path directory;

  private final HttpClient client = HttpClient.newHttpClient();
  private AuthTestSupport.TestIdentity identity;
  private byte[] sourceBytes;
  private Path sourcePath;
  private MediaFile mediaFile;

  static JobAttemptControl jobAttemptControl() {
    return FAKE_EXECUTOR;
  }

  static RuntimeStreamSessionRegistry runtimeStreamSessionRegistry() {
    return REGISTRY;
  }

  static MutexFactoryProvider mutexFactoryProvider() {
    return MUTEXES;
  }

  static SubtitleRenditionSource subtitleRenditionSource() {
    return (_, _) -> STORED_SUBTITLES.get();
  }

  @BeforeEach
  void setUp() throws Exception {
    FAKE_EXECUTOR.reset();
    STORED_SUBTITLES.set(StreamSessionSubtitles.none());
    identity = authTestSupport.createIdentity();
    sourceBytes = new byte[SOURCE_LENGTH];
    for (var index = 0; index < SOURCE_LENGTH; index++) {
      sourceBytes[index] = (byte) (index % 251);
    }

    sourcePath = Files.write(directory.resolve("movie.mkv"), sourceBytes);
    mediaFile = sourceFile();
    publish(snapshotOfTheSource(), h264ProbeBuilder().build());
  }

  @AfterEach
  void tearDown() {
    changeEncoderPreset("AUTOMATIC");
    playbackSessionService.closeMediaFiles(Set.of(mediaFile.getId()));
    authTestSupport.deleteIdentity(identity);
    client.close();
  }

  @Test
  @DisplayName(
      "Should serve the requested segment from a job started there when the process lacks the"
          + " stream session")
  void shouldServeTheRequestedSegmentFromAJobStartedThereWhenTheProcessLacksTheStreamSession()
      throws Exception {
    var playing = play(VideoQuality.AUTO);
    var segment = firstSegmentOf(playing, 30);
    stop(playing);
    var jobsBefore = FAKE_EXECUTOR.getStartedRequests().size();

    var answer = client.sendAsync(HttpRequest.newBuilder(segment).GET().build(), ofByteArray());
    FAKE_EXECUTOR.awaitStartedRequestCount(jobsBefore + 1);
    var job = FAKE_EXECUTOR.getStartedRequests().getLast();
    segmentStore.storeSegment(job.registration(), storedName(job, 30), SEGMENT_BYTES);
    heldSegmentRequests.wakeVariant(job.registration(), job.variantLabel());

    var response = answer.get(ANSWER_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).isEqualTo(SEGMENT_BYTES);
    assertThat(job.registration().streamSessionId()).isEqualTo(playing.streamSessionId());
    assertThat(job.startSequenceNumber()).isEqualTo(30);
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "ORIGINAL"})
  @DisplayName(
      "Should start the stream session again when a sweep ends it after a request looked it up")
  void shouldStartTheStreamSessionAgainWhenASweepEndsItAfterARequestLookedItUp(VideoQuality quality)
      throws Exception {
    var playing = play(quality);
    var swept = registrationOf(playing);
    var reaper = reaperAfter(serverSettings.idleSegmentRetention().plusMinutes(1));
    REGISTRY.afterNextLookUp(reaper::reapSessions);

    assertThat(get(playing.streamUrl()).statusCode()).isEqualTo(200);

    assertThat(registrationOf(playing)).isNotEqualTo(swept);
  }

  @Test
  @DisplayName("Should serve the playlist when a sweep races with recording the request's access")
  void shouldServeThePlaylistWhenASweepRacesWithRecordingItsAccess() throws Exception {
    var playing = play(VideoQuality.AUTO);
    var reaper = reaperAfter(serverSettings.idleSegmentRetention().plusMinutes(1));
    var recordsItsAccess = new CountDownLatch(1);
    var removed = new CountDownLatch(1);
    var answered = new CountDownLatch(1);
    REGISTRY.afterNextConditionalRemoval(() -> {
      removed.countDown();
      awaitWithinTheTimeout(answered);
    });
    afterTheAccessLookUp(() -> {
      recordsItsAccess.countDown();
      awaitWithinTheTimeout(removed);
    });

    try (var sweep =
        BoundedTask.start(() -> {
          recordsItsAccess.await();
          reaper.reapSessions();
        })) {
      assertThat(get(playing.streamUrl()).statusCode()).isEqualTo(200);

      answered.countDown();
      sweep.await(ANSWER_TIMEOUT);
    }
  }

  @Test
  @DisplayName(
      "Should start nothing when the stream session refuses the request's delivery just before a"
          + " sweep ends it")
  void shouldStartNothingWhenADeliveryMismatchCoincidesWithASweep() throws Exception {
    var playing = play(VideoQuality.AUTO);
    var reaper = reaperAfter(serverSettings.idleSegmentRetention().plusMinutes(1));
    afterTheAccessLookUp(reaper::reapSessions);

    assertThat(get(playing.resource("source.mp4")).statusCode()).isEqualTo(404);

    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
    assertThat(playbackSessionService.holds(playing.playbackSessionId())).isFalse();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(End.class)
  @DisplayName(
      "Should serve every request from one restart when two arrive while the stop of the ended"
          + " stream session's job attempt hangs")
  void shouldServeEveryRequestFromOneRestartWhenTwoArriveWhileTheCleanupHangs(End end)
      throws Exception {
    var playing = play(VideoQuality.AUTO);
    var segment = firstSegmentOf(playing, 30);
    var ended = registrationOf(playing);
    var jobsBefore = FAKE_EXECUTOR.getStartedRequests().size();

    try (var cleanup =
        HangingCleanup.of(FAKE_EXECUTOR::duringNextStreamSessionEnd, () -> end.of(this, playing))) {
      var answers = List.of(segmentRequest(segment), segmentRequest(segment));
      FAKE_EXECUTOR.awaitStartedRequestCount(jobsBefore + 1);
      var job = FAKE_EXECUTOR.getStartedRequests().getLast();
      assertThat(job.registration()).isNotEqualTo(ended);
      storeAndWake(job, 30);

      for (var answer : answers) {
        var response = answer.get(ANSWER_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(SEGMENT_BYTES);
      }

      cleanup.finish();

      assertThat(FAKE_EXECUTOR.getStartedRequests()).hasSize(jobsBefore + 1);
      assertThat(FAKE_EXECUTOR.isRunning(job.registration(), job.variantLabel())).isTrue();
      assertThat(registrationOf(playing)).isEqualTo(job.registration());
      assertThat(segmentStore.segmentExists(job.registration(), storedName(job, 30))).isTrue();
      assertThat(playbackSessionService.holds(playing.playbackSessionId())).isTrue();
    }
  }

  @Test
  @DisplayName(
      "Should serve the requested bytes without a worker when a range request for direct play"
          + " arrives while the cleanup of the ended stream session hangs")
  void shouldServeTheRequestedBytesWhenARangeRequestArrivesWhileTheCleanupHangs() throws Exception {
    var playing = play(VideoQuality.ORIGINAL);
    var ended = registrationOf(playing);

    try (var cleanup =
        HangingCleanup.of(
            FAKE_EXECUTOR::duringNextStreamSessionEnd, () -> End.RETENTION.of(this, playing))) {
      FAKE_EXECUTOR.setHealthy(false);

      var response =
          client.send(
              HttpRequest.newBuilder(playing.streamUrl())
                  .header("Range", "bytes=0-99")
                  .timeout(ANSWER_TIMEOUT)
                  .GET()
                  .build(),
              ofByteArray());
      cleanup.finish();

      assertThat(response.statusCode()).isEqualTo(206);
      assertThat(response.body()).isEqualTo(Arrays.copyOfRange(sourceBytes, 0, 100));
      assertThat(registrationOf(playing)).isNotEqualTo(ended);
    }
  }

  @Test
  @DisplayName(
      "Should answer an empty 503 and serve the retry when the ended stream session's job attempt"
          + " still holds the only job slot")
  void shouldAnswerAnEmpty503AndServeTheRetryWhenTheEndedJobAttemptHoldsTheOnlyJobSlot()
      throws Exception {
    FAKE_EXECUTOR.limitJobSlots(1);
    var playing = play(VideoQuality.HIGH_720P);
    var segment = firstSegmentOf(playing, 0);
    var jobsBefore = FAKE_EXECUTOR.getStartedRequests().size();

    try (var cleanup =
        HangingCleanup.of(
            FAKE_EXECUTOR::duringNextStreamSessionEnd, () -> End.RETENTION.of(this, playing))) {
      var refused = get(segment);

      assertThat(refused.statusCode()).isEqualTo(503);
      assertThat(refused.body()).isEmpty();
      assertThat(FAKE_EXECUTOR.getStartedRequests()).hasSize(jobsBefore);
      cleanup.finish();
    }

    jobServing(segment);
  }

  @Test
  @DisplayName(
      "Should serve the segment of the restart when a short disk ends the stream session after the"
          + " request looked it up")
  void shouldServeTheSegmentOfTheRestartWhenAShortDiskEndsTheStreamSessionAfterTheLookUp()
      throws Exception {
    var playing = play(VideoQuality.AUTO);
    var segment = firstSegmentOf(playing, 0);
    var restart = new CompletableFuture<TranscodeRequest>();
    REGISTRY.afterNextLookUp(() -> {
      End.SHORT_DISK.of(this, playing);
      restart.complete(jobServing(segment));
    });

    var response = segmentRequest(segment).get(ANSWER_TIMEOUT.toSeconds(), TimeUnit.SECONDS);

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).isEqualTo(SEGMENT_BYTES);
    assertThat(restart).isCompleted();
    assertThat(registrationOf(playing)).isEqualTo(restart.join().registration());
  }

  // The stop arrives after the playback session opened again and before its stream session started.
  @Test
  @DisplayName(
      "Should start the stream session for a waiting request when a stop ends the one that another"
          + " request starts")
  void shouldStartTheStreamSessionForAWaitingRequestWhenAStopEndsTheOneThatAnotherRequestStarts()
      throws Exception {
    var playing = play(VideoQuality.AUTO);
    stop(playing);
    var heldBefore = heldRequestCount();
    var waiting = new CompletableFuture<CompletableFuture<HttpResponse<byte[]>>>();
    MUTEXES.beforeTheNextLockOf(
        playing.streamSessionId(),
        () -> {
          waiting.complete(segmentRequest(playing.streamUrl()));
          await().atMost(ANSWER_TIMEOUT).until(() -> heldRequestCount() == heldBefore + 1);
          destroyThePlaybackSessionOf(playing);
        });

    var starting = segmentRequest(playing.streamUrl());

    assertThat(starting).succeedsWithin(ANSWER_TIMEOUT);
    assertThat(waiting.join())
        .succeedsWithin(ANSWER_TIMEOUT)
        .extracting(HttpResponse::statusCode)
        .isEqualTo(200);
    assertThat(streamingService.findSession(playing.streamSessionId())).isPresent();
    assertThat(playbackSessionService.holds(playing.playbackSessionId())).isTrue();
  }

  enum End {
    RETENTION {
      @Override
      void of(StreamSessionRestartIT test, Playing playing) {
        test.idleFor(playing, test.serverSettings.idleSegmentRetention().plusMinutes(1));
        test.reaperBuilder().build().reapSessions();
      }
    },
    SHORT_DISK {
      @Override
      void of(StreamSessionRestartIT test, Playing playing) {
        test.idleFor(playing, test.streamingProperties.sessionTimeout().plusSeconds(5));
        test.reaperBuilder().segmentFolderSpace(() -> 0.05).build().reapSessions();
      }
    },
    CLIENT_STOP {
      @Override
      void of(StreamSessionRestartIT test, Playing playing) {
        test.destroyThePlaybackSessionOf(playing);
      }
    },
    REMOVED_MEDIA_FILE {
      @Override
      void of(StreamSessionRestartIT test, Playing playing) {
        test.playbackSessionService.closeMediaFiles(Set.of(test.mediaFile.getId()));
      }
    };

    abstract void of(StreamSessionRestartIT test, Playing playing);
  }

  // A request looks for its stream session once to start a missing one, and once to access it.
  private static void afterTheAccessLookUp(Runnable callback) {
    REGISTRY.afterNextLookUp(() -> REGISTRY.afterNextLookUp(callback));
  }

  private static void awaitWithinTheTimeout(CountDownLatch latch) {
    try {
      assertThat(latch.await(ANSWER_TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  // The worker sees the same job, and the player the same playlists, as before the restart.
  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "HIGH_720P"})
  @DisplayName(
      "Should start the same job and list the same playlists when the stream session starts again")
  void shouldStartTheSameJobAndListTheSamePlaylistsWhenTheStreamSessionStartsAgain(
      VideoQuality quality) throws Exception {
    var jobsBefore = FAKE_EXECUTOR.getStartedRequests().size();
    var playing = play(quality);
    FAKE_EXECUTOR.awaitStartedRequestCount(jobsBefore + 1);
    var firstJob = FAKE_EXECUTOR.getStartedRequests().get(jobsBefore);
    var segment = segmentOf(playing, firstJob.variantLabel(), 0);
    var playlists = playlistsOf(playing);
    stop(playing);
    // The stream session keeps the preset that the server signed (ADR 0098).
    changeEncoderPreset("VERYSLOW");
    var jobsBeforeRestart = FAKE_EXECUTOR.getStartedRequests().size();

    var answer = client.sendAsync(HttpRequest.newBuilder(segment).GET().build(), ofByteArray());
    FAKE_EXECUTOR.awaitStartedRequestCount(jobsBeforeRestart + 1);
    var restartedJob = FAKE_EXECUTOR.getStartedRequests().getLast();
    segmentStore.storeSegment(
        restartedJob.registration(), storedName(restartedJob, 0), SEGMENT_BYTES);
    heldSegmentRequests.wakeVariant(restartedJob.registration(), restartedJob.variantLabel());

    assertThat(answer.get(ANSWER_TIMEOUT.toSeconds(), TimeUnit.SECONDS).statusCode())
        .isEqualTo(200);
    assertThatTheWorkerSeesTheSameJob(restartedJob, firstJob);
    assertThat(playlistsOf(playing)).isEqualTo(playlists);
  }

  private static void assertThatTheWorkerSeesTheSameJob(
      TranscodeRequest restartedJob, TranscodeRequest firstJob) {
    assertThat(restartedJob)
        .usingRecursiveComparison()
        .ignoringFields(
            "attemptId",
            "registration.id",
            "transcodeDecision.reasons",
            "transcodeDecision.videoCapabilityEntryRefusals",
            "transcodeDecision.dynamicRangeChoice")
        .isEqualTo(firstJob);
  }

  @Test
  @DisplayName(
      "Should encode the same lower variant beside the copy when the stream session starts again")
  void shouldEncodeTheSameLowerVariantBesideTheCopyWhenTheStreamSessionStartsAgain()
      throws Exception {
    var jobsBefore = FAKE_EXECUTOR.getStartedRequests().size();
    var playing = play(VideoQuality.AUTO);
    FAKE_EXECUTOR.awaitStartedRequestCount(jobsBefore + 1);
    var segment = segmentOf(playing, "720p", 0);
    var firstJob = jobServing(segment);
    stop(playing);
    // The stream session keeps the preset that the server signed (ADR 0098).
    changeEncoderPreset("VERYSLOW");

    var restartedJob = jobServing(segment);

    assertThat(firstJob.transcodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThatTheWorkerSeesTheSameJob(restartedJob, firstJob);
  }

  // The declaration and the failure are gone after the restart, so the signed decisions alone keep
  // the failed lower variant and its siblings out (ADR 0119).
  @Test
  @DisplayName(
      "Should list the copy alone when the stream session that replaced a failed lower variant's"
          + " starts again")
  void shouldListTheCopyAloneWhenTheStreamSessionThatReplacedAFailedLowerVariantsStartsAgain()
      throws Exception {
    var playing = play(VideoQuality.AUTO);
    failTerminally(jobServing(segmentOf(playing, "720p", 0)));
    var copyAlone = replacementOf(playing);
    var playlists = playlistsOf(copyAlone);
    stop(copyAlone);

    var playlistsAfterTheRestart = playlistsOf(copyAlone);

    assertThat(urisIn(copyAlone.streamUrl(), playlists.getFirst()))
        .singleElement()
        .extracting(URI::getPath)
        .isEqualTo(copyAlone.streamUrl().resolve("stream.m3u8").getPath());
    assertThat(playlistsAfterTheRestart).isEqualTo(playlists);
  }

  // The client recovers in a new playback session once its request for the lower variant fails.
  @Test
  @DisplayName(
      "Should serve the copy and refuse the lower variant when the lower variant fails for good"
          + " after the stream session started again")
  void shouldServeTheCopyWhenALowerVariantFailsForGoodAfterTheStreamSessionStartedAgain()
      throws Exception {
    var playing = play(VideoQuality.AUTO);
    var copy = segmentOf(playing, StreamSession.defaultVariant(), 0);
    var lowerVariant = segmentOf(playing, "720p", 0);
    var laterInTheLowerVariant = segmentOf(playing, "720p", 1);
    stop(playing);
    var failedJob = jobServing(lowerVariant);

    failTerminally(failedJob);

    assertThat(segmentRequest(laterInTheLowerVariant))
        .succeedsWithin(ANSWER_TIMEOUT)
        .extracting(HttpResponse::statusCode)
        .isEqualTo(503);
    assertThat(jobServing(copy))
        .satisfies(copyJob -> {
          assertThat(copyJob.registration()).isEqualTo(failedJob.registration());
          assertThat(copyJob.transcodeDecision().transcodeMode().copiesVideo()).isTrue();
        });
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "ORIGINAL"})
  @DisplayName("Should get three distinct registrations when the stream session restarts twice")
  void shouldGetThreeDistinctRegistrationsWhenTheStreamSessionRestartsTwice(VideoQuality quality)
      throws Exception {
    var playing = play(quality);
    var firstStart = registrationOf(playing);
    stop(playing);
    get(playing.streamUrl());
    var firstRestart = registrationOf(playing);
    stop(playing);

    get(playing.streamUrl());

    assertThat(List.of(firstStart, firstRestart, registrationOf(playing))).doesNotHaveDuplicates();
  }

  private StreamSessionRegistration registrationOf(Playing playing) {
    return streamingService.findSession(playing.streamSessionId()).orElseThrow().getRegistration();
  }

  @Test
  @DisplayName(
      "Should answer 404 before any PostgreSQL query when the URL's signed decisions are not valid")
  void shouldAnswer404BeforeAnyPostgresqlQueryWhenTheUrlsSignedDecisionsAreNotValid()
      throws Exception {
    var playing = play(VideoQuality.AUTO);
    stop(playing);
    var tampered = playing.withSignedDecisions(playing.signedDecisions() + "A");

    try (var lock = lockLiveAuthorityTables()) {
      var response = get(tampered.streamUrl());

      assertThat(response.statusCode()).isEqualTo(404);
      assertThat(waitersBehind(jdbcTemplate, backendPid(lock), "%")).isZero();
      lock.rollback();
    }

    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
  }

  @Test
  @DisplayName("Should start the stream session once when several requests arrive together")
  void shouldStartTheStreamSessionOnceWhenSeveralRequestsArriveTogether() throws Exception {
    var playing = play(VideoQuality.AUTO);
    var multivariant = get(playing.streamUrl()).body();
    stop(playing);
    var heldBefore = heldRequestCount();

    var answers = new ArrayList<CompletableFuture<HttpResponse<String>>>();
    try (var lock = lockLiveAuthorityTables()) {
      for (var request = 0; request < 3; request++) {
        answers.add(
            client.sendAsync(
                HttpRequest.newBuilder(playing.streamUrl()).GET().build(),
                BodyHandlers.ofString()));
      }

      // One request checks live authority while the others wait for its start.
      await()
          .atMost(ANSWER_TIMEOUT)
          .untilAsserted(() -> {
            assertThat(heldRequestCount()).isEqualTo(heldBefore + 2);
            assertThat(waitersBehind(jdbcTemplate, backendPid(lock), "%")).isEqualTo(1);
          });
      lock.rollback();
    }

    for (var answer : answers) {
      var response = answer.get(ANSWER_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
      assertThat(response.statusCode()).isEqualTo(200);
      assertThat(response.body()).isEqualTo(multivariant);
    }
  }

  @Test
  @DisplayName("Should answer 404 when the source file changed after the stream session started")
  void shouldAnswer404WhenTheSourceFileChangedAfterTheStreamSessionStarted() throws Exception {
    var playing = play(VideoQuality.AUTO);
    stop(playing);
    var changed =
        new SourceFileSnapshot(
            SOURCE_LENGTH + 1L, Files.getLastModifiedTime(sourcePath).toInstant().plusSeconds(60));
    publish(changed, h264ProbeBuilder().build());

    assertThat(get(playing.streamUrl()).statusCode()).isEqualTo(404);
    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should answer 404 when the source file was replaced before a scan read it again after the"
          + " stream session started")
  void shouldAnswer404WhenTheSourceFileWasReplacedBeforeAScanReadItAgain() throws Exception {
    var playing = play(VideoQuality.ORIGINAL);
    stop(playing);
    Files.write(sourcePath, new byte[SOURCE_LENGTH + 1]);

    var response =
        client.send(
            HttpRequest.newBuilder(playing.streamUrl()).header("Range", "bytes=0-99").GET().build(),
            ofByteArray());

    assertThat(response.statusCode()).isEqualTo(404);
    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should answer 404 when the keyframes no longer give the copy's segment list after the stream"
          + " session started")
  void shouldAnswer404WhenTheKeyframesNoLongerGiveTheCopysSegmentList() throws Exception {
    var playing = play(VideoQuality.AUTO);
    stop(playing);
    var probe = h264ProbeBuilder().build();
    publish(
        snapshotOfTheSource(),
        h264ProbeBuilder()
            .keyframes(ProbeFixture.keyframesEvery(Duration.ofSeconds(3), probe.duration()))
            .build());

    assertThat(get(playing.streamUrl()).statusCode()).isEqualTo(404);
    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should answer 404 when the connected workers no longer offer the stream session's encoder")
  void shouldAnswer404WhenTheConnectedWorkersNoLongerOfferTheStreamSessionsEncoder()
      throws Exception {
    var playing = play(VideoQuality.HIGH_720P);
    stop(playing);
    FAKE_EXECUTOR.setTargetEncoders(
        ExecutionTargetId.LOCAL,
        List.of(
            WorkerVerifiedEncoder.builder()
                .backend(
                    EncoderBackend.builder()
                        .codecFamily("h264")
                        .encoder("libopenh264")
                        .kind(EncoderBackend.Kind.SOFTWARE)
                        .build())
                .keyframeVerified(true)
                .encodeFeatures(Set.of())
                .build()));

    assertThat(get(playing.streamUrl()).statusCode()).isEqualTo(404);
    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
  }

  @Test
  @DisplayName("Should answer 404 when the signed decisions name an unknown format version")
  void shouldAnswer404WhenTheSignedDecisionsNameAnUnknownFormatVersion() throws Exception {
    var playing = play(VideoQuality.AUTO);
    stop(playing);
    var original = SignedJWT.parse(playing.signedDecisions());
    var otherVersion =
        new SignedJWT(
            original.getHeader(),
            new JWTClaimsSet.Builder(original.getJWTClaimsSet()).claim("v", 2).build());
    otherVersion.sign(new ECDSASigner(signingKeys.signingKey()));

    var response = get(playing.withSignedDecisions(otherVersion.serialize()).streamUrl());

    assertThat(response.statusCode()).isEqualTo(404);
    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
  }

  @Test
  @DisplayName("Should answer 404 and start nothing when live authority denies the restart")
  void shouldAnswer404AndStartNothingWhenLiveAuthorityDeniesTheRestart() throws Exception {
    var playing = play(VideoQuality.AUTO);
    stop(playing);
    authSessionRepository.revoke(
        identity.session().getId(), SessionRevocationReason.LOGOUT, Instant.now());

    assertThat(get(playing.streamUrl()).statusCode()).isEqualTo(404);
    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("differingPs")
  @DisplayName(
      "Should answer 404 and start nothing when the stream URL's ps differs from the signed"
          + " playback session ID")
  void shouldAnswer404AndStartNothingWhenTheStreamUrlsPsDiffersFromTheSignedPlaybackSessionId(
      UnaryOperator<Optional<String>> differing) throws Exception {
    var playing = play(VideoQuality.AUTO, aPlaybackSessionIdWithLetters());
    stop(playing);
    var jobsBefore = FAKE_EXECUTOR.getStartedRequests().size();
    var issuedPs = Optional.of(playing.playbackSessionId().toString());

    var response = get(playing.withPs(differing.apply(issuedPs)).streamUrl());

    assertThat(response.statusCode()).isEqualTo(404);
    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
    assertThat(playbackSessionService.holds(playing.playbackSessionId())).isFalse();
    assertThat(FAKE_EXECUTOR.getStartedRequests()).hasSize(jobsBefore);
    // The URL as issued still starts both again, so ps alone refused the request.
    assertThat(get(playing.streamUrl()).statusCode()).isEqualTo(200);
  }

  // A random UUID can hold only digits, which uppercase leaves unchanged.
  private static UUID aPlaybackSessionIdWithLetters() {
    return UUID.fromString("abcdef00" + UUID.randomUUID().toString().substring(8));
  }

  static Stream<Named<UnaryOperator<Optional<String>>>> differingPs() {
    return Stream.of(
        named("another playback session", _ -> Optional.of(UUID.randomUUID().toString())),
        named("the same ID in uppercase", ps -> ps.map(String::toUpperCase)),
        named("no ps", _ -> Optional.empty()));
  }

  @Test
  @DisplayName(
      "Should answer an empty 503, then start the stream session on the retry, when no worker"
          + " session has opened")
  void shouldAnswerAnEmpty503AndStartOnTheRetryWhenNoWorkerSessionHasOpened() throws Exception {
    var playing = play(VideoQuality.AUTO);
    stop(playing);
    FAKE_EXECUTOR.setHealthy(false);

    var response = get(playing.streamUrl());

    assertThat(response.statusCode()).isEqualTo(503);
    assertThat(response.body()).isEmpty();
    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
    FAKE_EXECUTOR.setHealthy(true);
    assertThat(get(playing.streamUrl()).statusCode()).isEqualTo(200);
    assertThat(streamingService.findSession(playing.streamSessionId())).isPresent();
  }

  @Test
  @DisplayName(
      "Should answer an empty 503, then start the stream session on the retry, when PostgreSQL"
          + " cannot decide live authority")
  void shouldAnswerAnEmpty503AndStartOnTheRetryWhenPostgresqlCannotDecideLiveAuthority()
      throws Exception {
    var playing = play(VideoQuality.AUTO);
    stop(playing);

    assertThatTheRestartWaitsForPostgresql(playing, LIVE_AUTHORITY_TABLES);
  }

  @Test
  @DisplayName(
      "Should answer an empty 503, then start the stream session on the retry, when PostgreSQL"
          + " cannot read the media file after live authority allowed the restart")
  void shouldAnswerAnEmpty503AndStartOnTheRetryWhenPostgresqlCannotReadTheMediaFile()
      throws Exception {
    var playing = play(VideoQuality.AUTO);
    stop(playing);

    assertThatTheRestartWaitsForPostgresql(playing, "media_file");
  }

  // The first request finds PostgreSQL blocked and cancelled; the request after it finds it back.
  private void assertThatTheRestartWaitsForPostgresql(Playing playing, String lockedTables)
      throws Exception {
    try (var lock = lockTables(lockedTables)) {
      var cancelled = cancelOnceBlocked(dataSource, backendPid(lock), "%");

      var response = get(playing.streamUrl());

      assertThat(cancelled).succeedsWithin(ANSWER_TIMEOUT);
      assertThat(response.statusCode()).isEqualTo(503);
      assertThat(response.body()).isEmpty();
      lock.rollback();
    }

    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
    assertThat(get(playing.streamUrl()).statusCode()).isEqualTo(200);
    assertThat(streamingService.findSession(playing.streamSessionId())).isPresent();
  }

  @Test
  @DisplayName(
      "Should serve the requested bytes and the signed attempt's fonts when a direct-play stream"
          + " session starts again from its URL")
  void shouldServeTheRequestedBytesAndFontsWhenADirectPlayStreamSessionStartsAgain()
      throws Exception {
    var attemptId = UUID.randomUUID();
    storeTheFontOf(attemptId);
    var playing = play(VideoQuality.ORIGINAL);
    assertThat(playing.typename()).isEqualTo("DirectPlayStreamSession");
    stop(playing);

    var response =
        client.send(
            HttpRequest.newBuilder(playing.streamUrl()).header("Range", "bytes=0-99").GET().build(),
            ofByteArray());
    var font =
        client.send(
            HttpRequest.newBuilder(playing.resource("fonts/" + FONT_ATTACHMENT)).GET().build(),
            ofByteArray());

    assertThat(response.statusCode()).isEqualTo(206);
    assertThat(response.headers().firstValue("Content-Type")).hasValue("video/x-matroska");
    assertThat(response.body()).isEqualTo(Arrays.copyOfRange(sourceBytes, 0, 100));
    assertThat(font.statusCode()).isEqualTo(200);
    assertThat(font.body()).isEqualTo(FONT_BYTES);
  }

  @Test
  @DisplayName(
      "Should serve the requested bytes when a direct-play stream session starts again before a"
          + " worker session opens")
  void
      shouldServeTheRequestedBytesWhenADirectPlayStreamSessionStartsAgainBeforeAWorkerSessionOpens()
          throws Exception {
    var playing = play(VideoQuality.ORIGINAL);
    stop(playing);
    FAKE_EXECUTOR.setHealthy(false);

    var response =
        client.send(
            HttpRequest.newBuilder(playing.streamUrl()).header("Range", "bytes=0-99").GET().build(),
            ofByteArray());

    assertThat(response.statusCode()).isEqualTo(206);
    assertThat(response.body()).isEqualTo(Arrays.copyOfRange(sourceBytes, 0, 100));
  }

  @Test
  @DisplayName(
      "Should answer 404 and start nothing when the media file was deleted after the playback"
          + " session stopped")
  void shouldAnswer404AndStartNothingWhenTheMediaFileWasDeletedAfterStop() throws Exception {
    var playing = play(VideoQuality.AUTO);
    stop(playing);
    mediaFileRepository.deleteById(mediaFile.getId());

    assertThat(get(playing.streamUrl()).statusCode()).isEqualTo(404);
    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start the requested variant at the audio segment when an audio rendition's segment is"
          + " the first request after the playback session stopped")
  void shouldStartTheRequestedVariantAtTheAudioSegmentWhenAnAudioSegmentIsTheFirstRequest()
      throws Exception {
    FAKE_EXECUTOR.setDeliversAudioRenditions(true);
    var playing = play(VideoQuality.AUTO);
    var audioPlaylist = audioPlaylistOf(playing);
    var audioSegment = segmentIn(audioPlaylist, 30);
    var streamIndex = Integer.parseInt(audioPlaylist.getPath().split("/")[6]);
    stop(playing);
    var jobsBefore = FAKE_EXECUTOR.getStartedRequests().size();

    var answer =
        client.sendAsync(HttpRequest.newBuilder(audioSegment).GET().build(), ofByteArray());
    FAKE_EXECUTOR.awaitStartedRequestCount(jobsBefore + 1);
    var job = FAKE_EXECUTOR.getStartedRequests().getLast();
    segmentStore.storeSegment(
        job.registration(),
        SegmentNames.storedAudioRenditionSegmentName(
            streamIndex, SegmentNames.mediaSegmentName(30)),
        SEGMENT_BYTES);
    heldSegmentRequests.wakeAudioRendition(job.registration(), streamIndex);

    var response = answer.get(ANSWER_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).isEqualTo(SEGMENT_BYTES);
    assertThat(job.registration().streamSessionId()).isEqualTo(playing.streamSessionId());
    assertThat(job.startSequenceNumber()).isEqualTo(30);
  }

  @Test
  @DisplayName(
      "Should answer the missing playback session and start nothing when GraphQL asks for a"
          + " playback session the process lacks")
  void shouldAnswerTheMissingPlaybackSessionWhenGraphQlAsksForAPlaybackSessionTheProcessLacks()
      throws Exception {
    var playing = play(VideoQuality.AUTO);
    stop(playing);

    var answer =
        graphql(
            playing.playbackSessionId(),
            "query { playbackSession(id: \"%s\") { id } }".formatted(playing.playbackSessionId()));

    assertThat(answer.read("$", Map.class)).doesNotContainKey("errors");
    assertThat(answer.read("$.data.playbackSession", Object.class)).isNull();
    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({
    "AUTO, LOCAL_NETWORK, LOCAL_NETWORK_ATTESTED",
    "AUTO, INTERNET, BUDGET_OFF",
    "ORIGINAL, LOCAL_NETWORK, LOCAL_NETWORK_ATTESTED",
    "ORIGINAL, INTERNET, BUDGET_OFF"
  })
  @DisplayName(
      "Should keep the network route that the client attested when the stream session starts again")
  void shouldKeepTheNetworkRouteThatTheClientAttestedWhenTheStreamSessionStartsAgain(
      VideoQuality quality, NetworkRoute route, UploadBudgetUse use) throws Exception {
    var playing = play(quality, route);
    stop(playing);

    assertThat(get(playing.streamUrl()).statusCode()).isEqualTo(200);

    var answer =
        graphql(
            playing.playbackSessionId(),
            """
            query {
              playbackSession(id: "%s") {
                currentFormatAttempt {
                  ... on ReadyPlaybackFormatAttempt { streamSession { uploadBudgetUse } }
                }
              }
            }\
            """
                .formatted(playing.playbackSessionId()));
    assertThat(
            answer.read(
                "$.data.playbackSession.currentFormatAttempt.streamSession.uploadBudgetUse",
                String.class))
        .isEqualTo(use.name());
  }

  @ParameterizedTest
  @CsvSource({"AUTO, AUTO", "ORIGINAL, ORIGINAL", "HIGH_720P, AUTO"})
  @DisplayName(
      "Should answer a playback session that plays the stream session at its URL when a stream"
          + " request started both again")
  void shouldAnswerAPlaybackSessionThatPlaysTheStreamSessionWhenAStreamRequestStartedBothAgain(
      VideoQuality quality, VideoQuality restartedChoice) throws Exception {
    var playing = play(quality);
    stop(playing);

    assertThat(get(playing.streamUrl()).statusCode()).isEqualTo(200);

    var answer =
        graphql(
            playing.playbackSessionId(),
            """
            query {
              playbackSession(id: "%s") {
                requestedChoice
                playbackChoice
                offeredChoices
                currentFormatAttempt {
                  ... on ReadyPlaybackFormatAttempt { streamSession { id streamUrl } }
                }
              }
            }\
            """
                .formatted(playing.playbackSessionId()));
    var session = "$.data.playbackSession";
    var streamSession = session + ".currentFormatAttempt.streamSession";
    assertThat(answer.read(session + ".requestedChoice", String.class))
        .isEqualTo(restartedChoice.name());
    assertThat(answer.read(session + ".playbackChoice", String.class))
        .isEqualTo(restartedChoice.name());
    assertThat(answer.read(session + ".offeredChoices", List.class))
        .containsExactly("ORIGINAL", "AUTO");
    assertThat(answer.read(streamSession + ".id", String.class))
        .isEqualTo(playing.streamSessionId().toString());
    assertThat(URI.create(answer.read(streamSession + ".streamUrl")).getPath())
        .isEqualTo(playing.streamUrl().getPath());
  }

  @Test
  @DisplayName(
      "Should answer the requested choice and the format change when a stream request starts the"
          + " encode after a failed Original copy again")
  void shouldAnswerTheRequestedChoiceAndTheFormatChangeWhenAStreamRequestStartsTheEncodeAgain()
      throws Exception {
    var directPlay = play(VideoQuality.ORIGINAL);
    assertThat(directPlay.typename()).isEqualTo("DirectPlayStreamSession");
    reportFormatFailure(directPlay);
    var copy = replacementOf(directPlay);
    assertThat(copiesVideo(copy)).isTrue();
    reportFormatFailure(copy);
    var encode = replacementOf(copy);
    assertThat(copiesVideo(encode)).isFalse();
    stop(encode);

    assertThat(get(encode.streamUrl()).statusCode()).isEqualTo(200);

    var answer =
        graphql(
            encode.playbackSessionId(),
            """
            query {
              playbackSession(id: "%s") { requestedChoice playbackChoice formatChange }
            }\
            """
                .formatted(encode.playbackSessionId()));
    var session = "$.data.playbackSession";
    assertThat(answer.read(session + ".requestedChoice", String.class)).isEqualTo("ORIGINAL");
    assertThat(answer.read(session + ".playbackChoice", String.class)).isEqualTo("AUTO");
    assertThat(answer.read(session + ".formatChange", String.class)).isEqualTo("COPY_FAILED");
  }

  @Test
  @DisplayName(
      "Should answer the closed playback session and keep the stream session when the client"
          + " reports a format failure after a restart")
  void shouldAnswerTheClosedPlaybackSessionWhenTheClientReportsAFormatFailureAfterARestart()
      throws Exception {
    var playing = play(VideoQuality.AUTO);
    stop(playing);
    assertThat(get(playing.streamUrl()).statusCode()).isEqualTo(200);
    var jobsBefore = FAKE_EXECUTOR.getStartedRequests().size();

    var reported = reportFormatFailure(playing);

    assertThat(
            reported.read(
                "$.data.reportPlaybackFormatFailure.userErrors[*].__typename", List.class))
        .containsExactly("PlaybackSessionClosedError");
    assertThat(playbackSessionService.holds(playing.playbackSessionId())).isTrue();
    assertThat(streamingService.findSession(playing.streamSessionId())).isPresent();
    assertThat(FAKE_EXECUTOR.getStartedRequests()).hasSize(jobsBefore);
  }

  @Test
  @DisplayName(
      "Should answer 404 and start nothing when the process holds the playback session that"
          + " replaced the stream session")
  void shouldAnswer404AndStartNothingWhenTheProcessHoldsThePlaybackSessionThatReplacedIt()
      throws Exception {
    var playing = play(VideoQuality.AUTO);
    var jobsBeforeReport = FAKE_EXECUTOR.getStartedRequests().size();
    var reported = reportFormatFailure(playing);
    assertThat(reported.read("$.data.reportPlaybackFormatFailure.userErrors", List.class))
        .isEmpty();
    // The next format attempt's job starts after the replaced stream session ends.
    FAKE_EXECUTOR.awaitStartedRequestCount(jobsBeforeReport + 1);
    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
    var jobsBefore = FAKE_EXECUTOR.getStartedRequests().size();

    assertThat(get(playing.streamUrl()).statusCode()).isEqualTo(404);
    assertThat(playbackSessionService.holds(playing.playbackSessionId())).isTrue();
    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
    assertThat(FAKE_EXECUTOR.getStartedRequests()).hasSize(jobsBefore);
  }

  @Test
  @DisplayName(
      "Should answer 404 and start nothing when the playback session waits for its next format"
          + " attempt")
  void shouldAnswer404AndStartNothingWhenThePlaybackSessionWaitsForItsNextFormatAttempt()
      throws Exception {
    var playing = play(VideoQuality.AUTO);
    var answeredWhileItWaits = new CompletableFuture<Integer>();
    FAKE_EXECUTOR.runBeforeNextDecisionEncoderRead(() -> {
      assertThat(currentFormatAttemptTypeOf(playing)).isEqualTo("PendingPlaybackFormatAttempt");
      answeredWhileItWaits.complete(segmentRequest(playing.streamUrl()).join().statusCode());
    });

    reportFormatFailure(playing);

    assertThat(answeredWhileItWaits).succeedsWithin(ANSWER_TIMEOUT).isEqualTo(404);
    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
  }

  // The failed playback session stays held until the reaper ends it, so no request restarts it.
  @Test
  @DisplayName(
      "Should fail the playback session and answer 404 without a new job when the restarted stream"
          + " session's job fails terminally")
  void shouldFailThePlaybackSessionAndAnswer404WhenTheRestartedStreamSessionsJobFailsTerminally()
      throws Exception {
    var playing = play(VideoQuality.AUTO);
    var segment = firstSegmentOf(playing, 0);
    stop(playing);
    var jobsBefore = FAKE_EXECUTOR.getStartedRequests().size();
    var job = jobServing(segment);
    var stopsBefore = FAKE_EXECUTOR.stopCount(playing.streamSessionId());

    failTerminally(job);
    FAKE_EXECUTOR.awaitStopCount(playing.streamSessionId(), stopsBefore + 1);

    assertThat(currentFormatAttemptTypeOf(playing)).isEqualTo("FailedPlaybackFormatAttempt");
    assertThat(get(segment).statusCode()).isEqualTo(404);
    assertThat(FAKE_EXECUTOR.getStartedRequests()).hasSize(jobsBefore + 1);
    assertThat(playbackSessionService.holds(playing.playbackSessionId())).isTrue();
    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
  }

  // A failure that reached the failed playback session would close it while live authority refuses
  // it, and the next request would start the same failing job again.
  @Test
  @DisplayName(
      "Should answer 404 without a new job when a hardware encoder failure from before the restart"
          + " arrives while the failed stream session is cleaned up")
  void shouldAnswer404WhenAnEarlierHardwareEncoderFailureArrivesDuringTheCleanupOfTheRestart()
      throws Exception {
    var playing = play(VideoQuality.AUTO);
    var beforeTheRestart = registrationOf(playing);
    var segment = firstSegmentOf(playing, 0);
    stop(playing);
    var jobsBefore = FAKE_EXECUTOR.getStartedRequests().size();
    var job = jobServing(segment);
    var lateFailure =
        HardwareEncoderFailedEvent.builder()
            .registration(beforeTheRestart)
            .jobAttemptId(UUID.randomUUID())
            .variantLabel(job.variantLabel())
            .build();
    FAKE_EXECUTOR.duringNextStreamSessionEnd(
        () -> whileLiveAuthorityRefuses(() -> eventPublisher.publishEvent(lateFailure)));
    var stopsBefore = FAKE_EXECUTOR.stopCount(playing.streamSessionId());

    failTerminally(job);
    FAKE_EXECUTOR.awaitStopCount(playing.streamSessionId(), stopsBefore + 1);

    assertThat(playbackSessionService.holds(playing.playbackSessionId())).isTrue();
    assertThat(get(segment).statusCode()).isEqualTo(404);
    assertThat(FAKE_EXECUTOR.getStartedRequests()).hasSize(jobsBefore + 1);
  }

  // No tombstone keeps a stopped stream session from starting again; the reaper ends it.
  @Test
  @DisplayName(
      "Should start the stream session again and let the reaper end it when a request arrives"
          + " after the playback session stopped")
  void shouldStartTheStreamSessionAgainAndLetTheReaperEndItWhenARequestArrivesAfterStop()
      throws Exception {
    var playing = play(VideoQuality.AUTO);
    stop(playing);

    assertThat(get(playing.streamUrl()).statusCode()).isEqualTo(200);
    assertThat(streamingService.findSession(playing.streamSessionId())).isPresent();

    reaperAfter(serverSettings.idleSegmentRetention().plusMinutes(1)).reapSessions();

    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
    assertThat(get(playing.streamUrl()).statusCode()).isEqualTo(200);
  }

  private record Playing(
      UUID playbackSessionId, UUID streamSessionId, String typename, URI streamUrl) {

    // Another resource of the stream session, under the same signed decisions and token.
    URI resource(String path) {
      return URI.create(streamUrl.resolve(path) + "?" + streamUrl.getRawQuery());
    }

    // The stream URL's path is /api/stream/{streamSessionId}/{signedDecisions}/{resource}.
    String signedDecisions() {
      return streamUrl.getPath().split("/")[4];
    }

    // The stream URL with ps, or without one when empty, beside the same playback token.
    Playing withPs(Optional<String> ps) {
      var others =
          Arrays.stream(streamUrl.getRawQuery().split("&"))
              .filter(param -> !param.startsWith("ps="));
      var query =
          Stream.concat(ps.map(id -> "ps=" + id).stream(), others).collect(Collectors.joining("&"));
      return new Playing(
          playbackSessionId,
          streamSessionId,
          typename,
          URI.create(streamUrl.toString().replace(streamUrl.getRawQuery(), query)));
    }

    Playing withSignedDecisions(String signedDecisions) {
      return new Playing(
          playbackSessionId,
          streamSessionId,
          typename,
          URI.create(streamUrl.toString().replace(signedDecisions(), signedDecisions)));
    }
  }

  private Playing play(VideoQuality quality) throws Exception {
    return play(quality, UUID.randomUUID());
  }

  private Playing play(VideoQuality quality, NetworkRoute route) throws Exception {
    return play(quality, UUID.randomUUID(), route);
  }

  private Playing play(VideoQuality quality, UUID playbackSessionId) throws Exception {
    return play(quality, playbackSessionId, NetworkRoute.INTERNET);
  }

  private Playing play(VideoQuality quality, UUID playbackSessionId, NetworkRoute route)
      throws Exception {
    var answer =
        graphql(
            playbackSessionId,
            """
            mutation {
              createPlaybackSession(input: {
                playbackSessionId: "%s", mediaFileId: "%s", networkRoute: %s, options: {quality: %s},
                capabilities: %s
              }) {
                playbackSession {
                  id
                  currentFormatAttempt {
                    ... on ReadyPlaybackFormatAttempt { streamSession { __typename id streamUrl } }
                  }
                }
                userErrors { __typename }
              }
            }\
            """
                .formatted(playbackSessionId, mediaFile.getId(), route, quality, CAPABILITIES));
    assertThat(answer.read("$.data.createPlaybackSession.userErrors", List.class)).isEmpty();
    return playingIn(answer, playbackSessionId, "$.data.createPlaybackSession.playbackSession");
  }

  // The stream session that takes the place of the one that failed, once it is ready.
  private Playing replacementOf(Playing failed) {
    return await()
        .atMost(ANSWER_TIMEOUT)
        .until(
            () -> currentlyPlaying(failed.playbackSessionId()),
            current ->
                current
                    .filter(it -> !it.streamSessionId().equals(failed.streamSessionId()))
                    .isPresent())
        .orElseThrow();
  }

  private boolean copiesVideo(Playing playing) {
    var session = streamingService.findSession(playing.streamSessionId()).orElseThrow();
    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    return session.getTranscodeDecision().transcodeMode().copiesVideo();
  }

  private Optional<Playing> currentlyPlaying(UUID playbackSessionId) throws Exception {
    var answer =
        graphql(
            playbackSessionId,
            """
            query {
              playbackSession(id: "%s") {
                currentFormatAttempt {
                  __typename
                  ... on ReadyPlaybackFormatAttempt { streamSession { __typename id streamUrl } }
                }
              }
            }\
            """
                .formatted(playbackSessionId));
    var session = "$.data.playbackSession";
    var ready = "ReadyPlaybackFormatAttempt";
    return answer.read(session + ".currentFormatAttempt['__typename']").equals(ready)
        ? Optional.of(playingIn(answer, playbackSessionId, session))
        : Optional.empty();
  }

  private Playing playingIn(DocumentContext answer, UUID playbackSessionId, String session) {
    var streamSession = session + ".currentFormatAttempt.streamSession";
    return new Playing(
        playbackSessionId,
        UUID.fromString(answer.read(streamSession + ".id")),
        answer.read(streamSession + ".__typename"),
        URI.create(
            "http://localhost:%d%s".formatted(port, answer.read(streamSession + ".streamUrl"))));
  }

  // Requests a first segment that no job writes yet, and serves it from the job that the request
  // starts.
  private TranscodeRequest jobServing(URI firstSegment) {
    var jobsBefore = FAKE_EXECUTOR.getStartedRequests().size();
    var answer = segmentRequest(firstSegment);
    FAKE_EXECUTOR.awaitStartedRequestCount(jobsBefore + 1);
    var job = FAKE_EXECUTOR.getStartedRequests().getLast();
    storeAndWake(job, 0);
    assertThat(answer)
        .succeedsWithin(ANSWER_TIMEOUT)
        .extracting(HttpResponse::statusCode)
        .isEqualTo(200);
    return job;
  }

  private void storeAndWake(TranscodeRequest job, int index) {
    segmentStore.storeSegment(job.registration(), storedName(job, index), SEGMENT_BYTES);
    heldSegmentRequests.wakeVariant(job.registration(), job.variantLabel());
  }

  private CompletableFuture<HttpResponse<byte[]>> segmentRequest(URI uri) {
    return client.sendAsync(HttpRequest.newBuilder(uri).GET().build(), ofByteArray());
  }

  // The auth session is live again afterwards, so a later 404 has another cause.
  private void whileLiveAuthorityRefuses(Runnable step) {
    runAsTestFixtureActor(() ->
        authSessionRepository.revoke(
            identity.session().getId(), SessionRevocationReason.LOGOUT, Instant.now()));
    try {
      step.run();
    } finally {
      runAsTestFixtureActor(() -> authSessionRepository.saveAndFlush(identity.session()));
    }
  }

  // A worker's report of a terminal failure, as the worker session receives it.
  private void failTerminally(TranscodeRequest job) {
    FAKE_EXECUTOR.failTerminally(
        job.registration(), job.variantLabel(), TranscodeFailure.OUTPUT_MISMATCH);
    eventPublisher.publishEvent(
        TerminalTranscodeFailureEvent.builder()
            .registration(job.registration())
            .jobAttemptId(job.attemptId())
            .variantLabel(job.variantLabel())
            .failure(TranscodeFailure.OUTPUT_MISMATCH)
            .build());
  }

  private DocumentContext reportFormatFailure(Playing playing) throws Exception {
    return graphql(
        playing.playbackSessionId(),
        """
        mutation {
          reportPlaybackFormatFailure(input: {
            playbackSessionId: "%s", streamSessionId: "%s", reason: UNSUPPORTED_FORMAT
          }) { userErrors { __typename } }
        }\
        """
            .formatted(playing.playbackSessionId(), playing.streamSessionId()));
  }

  @SneakyThrows
  private String currentFormatAttemptTypeOf(Playing playing) {
    return graphql(
            playing.playbackSessionId(),
            """
            query {
              playbackSession(id: "%s") { currentFormatAttempt { __typename } }
            }\
            """
                .formatted(playing.playbackSessionId()))
        .read("$.data.playbackSession.currentFormatAttempt['__typename']");
  }

  private void stop(Playing playing) {
    destroyThePlaybackSessionOf(playing);
    assertThat(playbackSessionService.holds(playing.playbackSessionId())).isFalse();
    assertThat(streamingService.findSession(playing.streamSessionId())).isEmpty();
  }

  @SneakyThrows
  private void destroyThePlaybackSessionOf(Playing playing) {
    var answer =
        graphql(
            playing.playbackSessionId(),
            """
            mutation {
              destroyPlaybackSession(input: {playbackSessionId: "%s"}) { userErrors { __typename } }
            }\
            """
                .formatted(playing.playbackSessionId()));
    assertThat(answer.read("$.data.destroyPlaybackSession.userErrors", List.class)).isEmpty();
  }

  private DocumentContext graphql(UUID playbackSessionId, String query) throws Exception {
    var response =
        client.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://localhost:%d/graphql?ps=%s".formatted(port, playbackSessionId)))
                .header("Authorization", "Bearer " + authTestSupport.profileBearer(identity))
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        objectMapper.writeValueAsString(Map.of("query", query))))
                .build(),
            BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(200);
    return JsonPath.parse(response.body());
  }

  private HttpResponse<String> get(URI uri) throws Exception {
    return client.send(
        HttpRequest.newBuilder(uri).timeout(ANSWER_TIMEOUT).GET().build(), BodyHandlers.ofString());
  }

  // The multivariant playlist, then each media playlist it lists.
  private List<String> playlistsOf(Playing playing) throws Exception {
    var multivariant = get(playing.streamUrl()).body();
    var playlists = new ArrayList<>(List.of(multivariant));
    for (var mediaPlaylist : urisIn(playing.streamUrl(), multivariant)) {
      playlists.add(get(mediaPlaylist).body());
    }

    return playlists;
  }

  private URI audioPlaylistOf(Playing playing) throws Exception {
    var matcher = AUDIO_RENDITION_URI.matcher(get(playing.streamUrl()).body());
    assertThat(matcher.find()).isTrue();
    return playing.streamUrl().resolve(matcher.group(1));
  }

  // The stream session reads the attempt, which delivered one font of the media file.
  private void storeTheFontOf(UUID attemptId) throws Exception {
    STORED_SUBTITLES.set(
        StreamSessionSubtitles.of(attemptId, List.of())
            .withFonts(
                List.of(
                    SubtitleFont.builder()
                        .streamIndex(FONT_ATTACHMENT)
                        .mediaType(Optional.of("font/ttf"))
                        .outcome(new SubtitleFontOutcome.Delivered(FONT_BYTES.length))
                        .build())));
    try (var font =
        subtitleDocuments.create(
            new SubtitleAttemptFolder(mediaFile.getId(), attemptId),
            new SubtitleAttemptFile.Font(FONT_ATTACHMENT))) {
      font.write(FONT_BYTES);
    }
  }

  private void changeEncoderPreset(String preset) {
    var admin = authTestSupport.createAdminIdentity();
    try {
      assertThat(serverSettings.changeEncoderPreset(authTestSupport.identityOf(admin), preset))
          .isInstanceOf(Outcome.Accepted.class);
    } finally {
      authTestSupport.deleteIdentity(admin);
    }
  }

  private URI firstSegmentOf(Playing playing, int index) throws Exception {
    var mediaPlaylist = urisIn(playing.streamUrl(), get(playing.streamUrl()).body()).getFirst();
    return segmentIn(mediaPlaylist, index);
  }

  // An encode lists its media playlist below its label. A copy lists its own first, beside the
  // multivariant playlist.
  private URI segmentOf(Playing playing, String variantLabel, int index) throws Exception {
    var below = playing.streamUrl().resolve(variantLabel + "/stream.m3u8").getPath();
    var mediaPlaylists = urisIn(playing.streamUrl(), get(playing.streamUrl()).body());
    var mediaPlaylist =
        mediaPlaylists.stream()
            .filter(uri -> uri.getPath().equals(below))
            .findFirst()
            .orElseGet(mediaPlaylists::getFirst);
    return segmentIn(mediaPlaylist, index);
  }

  private URI segmentIn(URI mediaPlaylist, int index) throws Exception {
    var first = urisIn(mediaPlaylist, get(mediaPlaylist).body()).getFirst().toString();
    return URI.create(
        first.replace(SegmentNames.mediaSegmentName(0), SegmentNames.mediaSegmentName(index)));
  }

  private static List<URI> urisIn(URI playlistUrl, String playlist) {
    return playlist
        .lines()
        .filter(line -> !line.startsWith("#"))
        .map(playlistUrl::resolve)
        .toList();
  }

  private static String storedName(TranscodeRequest job, int index) {
    return SegmentNames.storedSegmentName(job.variantLabel(), SegmentNames.mediaSegmentName(index));
  }

  private double heldRequestCount() {
    return meterRegistry.get(HELD_SEGMENT_REQUESTS).gauge().value();
  }

  private Connection lockLiveAuthorityTables() throws Exception {
    return lockTables(LIVE_AUTHORITY_TABLES);
  }

  private Connection lockTables(String tables) throws Exception {
    var lock = dataSource.getConnection();
    lock.setAutoCommit(false);
    try (var statement = lock.createStatement()) {
      statement.execute("LOCK TABLE %s IN ACCESS EXCLUSIVE MODE".formatted(tables));
    }

    return lock;
  }

  // The reaper keeps the real clock, so a stream session that starts again meanwhile is not idle.
  private void idleFor(Playing playing, Duration idle) {
    streamingService
        .findSession(playing.streamSessionId())
        .orElseThrow()
        .setLastAccessedAt(Instant.now().minus(idle));
  }

  private SessionReaper reaperAfter(Duration elapsed) {
    return reaperBuilder().clock(Clock.offset(Clock.systemUTC(), elapsed)).build();
  }

  private SessionReaper.SessionReaperBuilder reaperBuilder() {
    return SessionReaper.builder()
        .streamingService(streamingService)
        .properties(streamingProperties)
        .producerLifecycle(producerLifecycle)
        .playbackSessionService(playbackSessionService)
        .serverSettings(serverSettings)
        .segmentFolderSpace(segmentFolderSpace)
        .meterRegistry(meterRegistry)
        .containedFailures(containedFailures)
        .clock(Clock.systemUTC());
  }

  private SourceFileSnapshot snapshotOfTheSource() throws Exception {
    return new SourceFileSnapshot(
        Files.size(sourcePath), Files.getLastModifiedTime(sourcePath).toInstant());
  }

  private MediaFile sourceFile() {
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    return mediaFileRepository.saveAndFlush(
        MediaFile.builder()
            .filepathUri(FilepathCodec.encode(sourcePath))
            .filename("movie.mkv")
            .status(MediaFileStatus.MATCHED)
            .size((long) SOURCE_LENGTH)
            .libraryId(library.getId())
            .build());
  }

  private void publish(SourceFileSnapshot snapshot, MediaProbe probe) {
    assertThat(
            probeResults.publish(
                ProbePublication.builder()
                    .mediaFileId(mediaFile.getId())
                    .snapshot(snapshot)
                    .probeVersion(ProbeVersion.CURRENT)
                    .outcome(ProbeFixture.completeProbe(probe))
                    .build()))
        .isTrue();
  }

  // An H.264 and stereo AAC file in Matroska.
  private static MediaProbe.MediaProbeBuilder h264ProbeBuilder() {
    return StreamSessionFixture.defaultProbeBuilder()
        .containerFormat(Optional.of("matroska,webm"))
        .audioChannels(OptionalInt.of(2))
        .videoPlaybackFacts(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .streamIndex(0)
                    .videoProperties(
                        Optional.of(VideoPlaybackFactsFixture.h264HighPropertiesBuilder().build()))
                    .build()));
  }

  /** Stops a thread once, just before it takes the mutex of the given stream session's start. */
  private static final class PausingMutexes extends MutexFactoryProvider {

    private final Map<UUID, Runnable> pauses = new ConcurrentHashMap<>();

    private void beforeTheNextLockOf(UUID streamSessionId, Runnable pause) {
      pauses.put(streamSessionId, pause);
    }

    @Override
    public <K> MutexFactory<K> getMutexFactory() {
      return new MutexFactory<>() {
        @Override
        public ReentrantLock getMutex(@NonNull K key) {
          if (key instanceof StreamSessionRegistration registration) {
            Optional.ofNullable(pauses.remove(registration.streamSessionId()))
                .ifPresent(Runnable::run);
          }

          return super.getMutex(key);
        }
      };
    }
  }
}
