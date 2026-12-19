package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.HlsStreamingServiceFixture.hlsStreamingServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.playbackRequest;
import static com.streamarr.server.support.HlsPlaylistLines.streamUrlQuery;
import static com.streamarr.server.support.SessionAudioDeliveryTestSupport.renditionsOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.DecimalSeconds;
import com.streamarr.server.domain.streaming.ProbeExecutionRequest;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.ProbePriority;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fixtures.Fmp4Fixture;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.StreamingRigFixture.StreamingRig;
import com.streamarr.server.fixtures.WorkerContainerFixture.AudioPacket;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.events.AudioRenditionSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.JobAttemptCompletedEvent;
import com.streamarr.server.services.streaming.local.InMemoryStreamSessionRegistry;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.playlist.SegmentNames;
import com.streamarr.server.services.streaming.remote.probe.RemoteFfprobeService;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.OutcomeTestSupport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("SmokeTest")
@DisplayName("HLS Streaming Smoke Tests")
class HlsStreamingSmokeTest {

  private FakeMediaFileRepository mediaFileRepository;
  private FakeMediaFileContainerInfoRepository probeRepository;
  private LocalSegmentStore segmentStore;
  private HlsStreamingService streamingService;
  private StreamingRig rig;
  private final ConcurrentHashMap<String, CompletableFuture<AudioRenditionSegmentStoredEvent>>
      audioUploads = new ConcurrentHashMap<>();
  private HlsPlaylistService playlistService;
  private Path segmentBaseDir;
  private WorkerStreamingSmokeFixture workerFixture;
  @TempDir private Path temporaryDirectory;
  private Path testVideo;

  @BeforeEach
  void setUp() throws Exception {
    var sourceRoot = Files.createDirectory(temporaryDirectory.resolve("media"));
    testVideo = sourceRoot.resolve("synthetic-h264-aac.mp4");
    segmentBaseDir = Files.createDirectory(temporaryDirectory.resolve("segments"));
    segmentStore = new LocalSegmentStore(segmentBaseDir);

    workerFixture =
        WorkerStreamingSmokeFixture.builder()
            .sourceRoot(sourceRoot)
            .eventPublisher(this::onWorkerEvent)
            .ffmpegScript(
                """
                if [[ -f /media/hold-producer ]]; then
                  if [[ -f /media/limit-source-read ]]; then
                    set -- -t 18 "$@"
                  fi
                  ffmpeg "$@" || exit $?
                  while IFS= read -r -n 1 input; do
                    if [[ "$input" == q ]]; then exit 0; fi
                  done
                  exit 0
                fi
                if [[ -f /media/verbose-stderr ]]; then
                  for ((line=0; line<4096; line++)); do
                    printf '%064d\n' 0 >&2
                  done
                fi
                """)
            .segmentStore(segmentStore)
            .build();
    var transcodeExecutor =
        new RemoteTranscodeExecutor(
            workerFixture.workerSessions(),
            workerFixture.sourceNamespaceId(),
            testVideo.getParent());
    var properties =
        StreamingProperties.builder()
            .targetSegmentDuration(Duration.ofSeconds(6))
            .sessionTimeout(Duration.ofSeconds(60))
            .build();
    var sessionRegistry = new InMemoryStreamSessionRegistry();
    rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .runtimeRegistry(sessionRegistry)
            .properties(properties)
            .heldRequests(workerFixture.workerSessions().heldSegmentRequests())
            .build();
    workerFixture.creditUploadsTo(rig.mediaSegmentPublications());
    workerFixture.start();
    workerFixture
        .worker()
        .generateMedia(
            testVideo,
            List.of(
                "-f",
                "lavfi",
                "-i",
                "testsrc2=size=320x180:rate=24:duration=10",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:sample_rate=48000:duration=10",
                "-c:v",
                "libx264",
                "-preset",
                "veryfast",
                "-pix_fmt",
                "yuv420p",
                "-g",
                "48",
                "-keyint_min",
                "48",
                "-sc_threshold",
                "0",
                "-c:a",
                "aac",
                "-b:a",
                "128k",
                "-shortest"));
    probeRepository = new FakeMediaFileContainerInfoRepository();
    probeRepository.setDefaultOutcome(probe(testVideo));

    var qualityLadderService = new QualityLadderService();
    var decisionService = new TranscodeDecisionService(properties, new SimpleMeterRegistry());

    mediaFileRepository = new FakeMediaFileRepository();
    streamingService =
        hlsStreamingServiceBuilder()
            .meterRegistry(new SimpleMeterRegistry())
            .mediaFileRepository(mediaFileRepository)
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .playbackProbeService(playbackProbeServiceBuilder(probeRepository).build())
            .transcodeDecisionService(decisionService)
            .qualityLadderService(qualityLadderService)
            .properties(properties)
            .authorityGate((_, _) -> PlaybackAuthorityDecision.ALLOWED)
            .runtimeRegistry(sessionRegistry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(rig.coordinator())
            .unservedSegments(rig.unservedSegments())
            .build();

    playlistService = new HlsPlaylistService(properties);
  }

  private void onWorkerEvent(Object event) {
    switch (event) {
      case AudioRenditionSegmentStoredEvent stored -> {
        rig.passedOverAudioSegments().onAudioRenditionSegmentStored(stored);
        audioUpload(stored.streamIndex(), stored.segmentName()).complete(stored);
      }
      case JobAttemptCompletedEvent completed ->
          rig.passedOverAudioSegments().onJobAttemptCompleted(completed);
      default -> {
        // Only audio stores and completions contribute evidence of passed-over segments.
      }
    }
  }

  private CompletableFuture<AudioRenditionSegmentStoredEvent> audioUpload(
      int streamIndex, String name) {
    var segment = SegmentNames.storedAudioRenditionSegmentName(streamIndex, name);
    return audioUploads.computeIfAbsent(segment, _ -> new CompletableFuture<>());
  }

  @AfterEach
  void tearDown() {
    try {
      if (streamingService != null) {
        streamingService
            .getAllSessions()
            .forEach(session -> streamingService.destroySession(session.getSessionId()));
      }
    } finally {
      if (workerFixture != null) {
        workerFixture.close();
      }
    }
  }

  private StreamingOptions defaultOptions() {
    return StreamingOptions.builder().quality(VideoQuality.AUTO).build();
  }

  private ProbeOutcome.Success probe(Path source) {
    var outcome =
        new RemoteFfprobeService(
                workerFixture.workerSessions(),
                workerFixture.sourceNamespaceId(),
                source.getParent())
            .probe(
                ProbeExecutionRequest.builder()
                    .sourcePath(source)
                    .attemptId(UUID.randomUUID())
                    .probeVersion(ProbeVersion.CURRENT)
                    .priority(ProbePriority.BACKGROUND)
                    .build());
    assertThat(outcome).isInstanceOf(ProbeOutcome.Success.class);
    return (ProbeOutcome.Success) outcome;
  }

  private MediaFile seedMediaFile() {
    return seedMediaFile(testVideo);
  }

  private MediaFile seedMediaFile(Path source) {
    var file =
        MediaFile.builder()
            .filepathUri(FilepathCodec.encode(source))
            .filename(source.getFileName().toString())
            .status(MediaFileStatus.MATCHED)
            .size(source.toFile().length())
            .build();
    return mediaFileRepository.save(file);
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return OutcomeTestSupport.accepted(
        streamingService.createSession(
            createStreamSessionCommand(mediaFileId, profileId, options)));
  }

  @Test
  @DisplayName("Should detect correct codecs when probing test video")
  void shouldDetectCorrectCodecsWhenProbingTestVideo() {
    var file = seedMediaFile();
    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    var probe = session.getMediaProbe();
    assertThat(probe.videoCodec()).isEqualTo("h264");
    assertThat(probe.audioCodec()).isEqualTo("aac");
  }

  @Test
  @DisplayName("Should detect correct resolution when probing test video")
  void shouldDetectCorrectResolutionWhenProbingTestVideo() {
    var file = seedMediaFile();
    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    var probe = session.getMediaProbe();
    assertThat(probe.width()).isEqualTo(320);
    assertThat(probe.height()).isEqualTo(180);
  }

  @Test
  @DisplayName("Should detect valid duration and bitrate when probing test video")
  void shouldDetectValidDurationAndBitrateWhenProbingTestVideo() {
    var file = seedMediaFile();
    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    var probe = session.getMediaProbe();
    assertThat(probe.framerate().orElseThrow()).isPositive();
    assertThat(probe.duration()).isGreaterThan(Duration.ofSeconds(9));
    assertThat(probe.bitrate()).isGreaterThan(0);
  }

  @Test
  @DisplayName("Should choose remux when source codec is compatible")
  void shouldChooseRemuxWhenSourceCodecIsCompatible() {
    var file = seedMediaFile();
    var options = StreamingOptions.builder().quality(VideoQuality.AUTO).build();

    var session = createSession(file.getId(), UUID.randomUUID(), options);

    assertThat(session.getHandle().orElseThrow().processId()).isEmpty();
    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
  }

  @Test
  @DisplayName("Should start FFmpeg and produce segments when session is created")
  void shouldStartFfmpegAndProduceSegmentsWhenSessionIsCreated() {
    var file = seedMediaFile();
    var options = StreamingOptions.builder().quality(VideoQuality.AUTO).build();

    var session = createSession(file.getId(), UUID.randomUUID(), options);

    assertThat(session.getHandle()).isPresent();
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);

    await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> segmentStore.segmentExists(session.getSessionId(), "segment0.m4s"));

    var initialization = StoredSegments.bytes(segmentStore, session.getSessionId(), "init.mp4");
    var segmentData = StoredSegments.bytes(segmentStore, session.getSessionId(), "segment0.m4s");
    assertThat(Fmp4Fixture.firstBoxType(initialization)).isEqualTo("ftyp");
    assertThat(Fmp4Fixture.firstBoxType(segmentData)).isEqualTo("moof");
  }

  @Test
  @DisplayName("Should start multivariant playlist with EXTM3U and no BOM when session is active")
  void shouldStartMultivariantPlaylistWithExtm3uAndNoBomWhenSessionIsActive() {
    var file = seedMediaFile();
    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var playlist = playlistService.generateMultivariantPlaylist(session, "smoke-token");

    assertThat(playlist).startsWith("#EXTM3U\n").doesNotContain("\uFEFF");
  }

  @Test
  @DisplayName("Should include stream variant info in multivariant playlist when session is active")
  void shouldIncludeStreamVariantInfoInMultivariantPlaylistWhenSessionIsActive() {
    var file = seedMediaFile();
    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var playlist = playlistService.generateMultivariantPlaylist(session, "smoke-token");

    assertThat(playlist)
        .contains("#EXT-X-STREAM-INF:")
        .contains("BANDWIDTH=")
        .contains("RESOLUTION=320x180")
        .contains("CODECS=")
        .contains("stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should bound every delivered segment by the advertised bandwidth when a measured copy has"
          + " uneven video complexity")
  void shouldBoundEveryDeliveredSegmentByAdvertisedBandwidthWhenAMeasuredCopyHasUnevenVideo()
      throws Exception {
    var source = generateUnevenVideo();
    probeRepository.setDefaultOutcome(probe(source));
    var file = seedMediaFile(source);
    var session =
        createSession(
            file.getId(),
            UUID.randomUUID(),
            StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(session.getMediaProbe().streamMeasurements()).isPresent();
    var master = playlistService.generateMultivariantPlaylist(session, "smoke-token");
    var bandwidth = bandwidthAttribute(master, "BANDWIDTH");
    var average = bandwidthAttribute(master, "AVERAGE-BANDWIDTH");
    var media =
        playlistService.generateMediaPlaylist(
            session, StreamSession.defaultVariant(), "smoke-token");
    var durations =
        media
            .lines()
            .filter(line -> line.startsWith("#EXTINF:"))
            .map(line -> Double.parseDouble(line.substring(8, line.indexOf(','))))
            .toList();
    var segments =
        media
            .lines()
            .filter(line -> line.startsWith("segment"))
            .map(line -> line.substring(0, line.indexOf('?')))
            .toList();
    assertThat(segments).hasSize(durations.size()).hasSizeGreaterThan(1);
    var audio = renditionsOf(session).defaultTrackStreamIndex();
    await()
        .atMost(Duration.ofSeconds(30))
        .until(
            () ->
                segmentStore.segmentExists(session.getSessionId(), segments.getLast())
                    && segmentStore.segmentExists(
                        session.getSessionId(),
                        SegmentNames.storedAudioRenditionSegmentName(audio, segments.getLast())));

    // RFC 8216 4.3.4.2: BANDWIDTH bounds the variant's segment with the audio rendition's.
    long highestDeliveredBitrate = 0;
    for (var index = 0; index < segments.size(); index++) {
      var bytes =
          StoredSegments.bytes(segmentStore, session.getSessionId(), segments.get(index)).length
              + StoredSegments.bytes(
                      segmentStore,
                      session.getSessionId(),
                      SegmentNames.storedAudioRenditionSegmentName(audio, segments.get(index)))
                  .length;
      var bitrate = (long) Math.ceil(bytes * 8.0 / durations.get(index));
      assertThat(bitrate).as(segments.get(index)).isLessThanOrEqualTo(bandwidth);
      highestDeliveredBitrate = Math.max(highestDeliveredBitrate, bitrate);
    }

    assertThat(highestDeliveredBitrate)
        .as("the dense scene exceeds the old average-times-1.2 estimate")
        .isGreaterThan((long) Math.ceil(average * 1.2));
  }

  private static long bandwidthAttribute(String playlist, String attribute) {
    var matcher = Pattern.compile("[:,]" + attribute + "=(\\d+)").matcher(playlist);
    assertThat(matcher.find()).as(attribute).isTrue();
    return Long.parseLong(matcher.group(1));
  }

  private Path generateUnevenVideo() throws Exception {
    return workerFixture
        .worker()
        .generateMedia(
            testVideo.getParent().resolve("uneven-video.mp4"),
            List.of(
                "-f",
                "lavfi",
                "-i",
                "color=black:size=320x180:rate=24:duration=12",
                "-f",
                "lavfi",
                "-i",
                "testsrc2=size=320x180:rate=24:duration=12",
                "-f",
                "lavfi",
                "-i",
                "color=black:size=320x180:rate=24:duration=12",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:sample_rate=48000:duration=36",
                "-filter_complex",
                "[0:v][1:v][2:v]concat=n=3:v=1:a=0[v]",
                "-map",
                "[v]",
                "-map",
                "3:a",
                "-c:v",
                "libx264",
                "-preset",
                "veryfast",
                "-pix_fmt",
                "yuv420p",
                "-g",
                "96",
                "-keyint_min",
                "96",
                "-sc_threshold",
                "0",
                "-c:a",
                "aac",
                "-b:a",
                "128k",
                "-shortest"));
  }

  @Test
  @DisplayName("Should include required HLS tags in media playlist when session is active")
  void shouldIncludeRequiredHlsTagsInMediaPlaylistWhenSessionIsActive() {
    var file = seedMediaFile();
    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var playlist =
        playlistService.generateMediaPlaylist(
            session, StreamSession.defaultVariant(), "smoke-token");

    assertThat(playlist)
        .startsWith("#EXTM3U\n")
        .contains("#EXT-X-VERSION:6")
        .contains("#EXT-X-TARGETDURATION:6")
        .contains("#EXT-X-MEDIA-SEQUENCE:0")
        .contains("#EXT-X-PLAYLIST-TYPE:VOD")
        .contains("#EXT-X-MAP:URI=\"init.mp4?" + streamUrlQuery(session, "smoke-token") + "\"")
        .contains("#EXT-X-ENDLIST")
        .doesNotContain("#EXT-X-STREAM-INF");
  }

  @Test
  @DisplayName("Should generate valid segment entries in media playlist when session is active")
  void shouldGenerateValidSegmentEntriesInMediaPlaylistWhenSessionIsActive() {
    var file = seedMediaFile();
    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var playlist =
        playlistService.generateMediaPlaylist(
            session, StreamSession.defaultVariant(), "smoke-token");

    var extinfLines = playlist.lines().filter(l -> l.startsWith("#EXTINF:")).toList();
    assertThat(extinfLines).isNotEmpty();

    for (var line : extinfLines) {
      var durationStr = line.replace("#EXTINF:", "").replace(",", "");
      var duration = Double.parseDouble(durationStr);
      assertThat(duration).isGreaterThan(0);
      assertThat(Math.round(duration)).isLessThanOrEqualTo(6);
    }

    var segmentLines =
        playlist
            .lines()
            .filter(
                l ->
                    l.startsWith("segment")
                        && l.endsWith(".m4s?" + streamUrlQuery(session, "smoke-token")))
            .toList();
    assertThat(segmentLines).hasSizeGreaterThan(1);
    assertThat(segmentLines.getFirst())
        .isEqualTo("segment0.m4s?" + streamUrlQuery(session, "smoke-token"));
  }

  @Test
  @DisplayName(
      "Should produce the first segment at the start position without a job attempt at segment 0"
          + " when the session starts at a later position")
  void
      shouldProduceTheFirstSegmentAtTheStartPositionWithoutAJobAttemptAtSegment0WhenTheSessionStartsAtALaterPosition() {
    var file = seedMediaFile();
    var startPosition = Duration.ofMillis(9_500);

    var session =
        OutcomeTestSupport.accepted(
            streamingService.createSession(
                createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
                    .startPosition(Optional.of(startPosition))
                    .build()));
    var sessionId = session.getSessionId();
    var extinfDurations =
        playlistService
            .generateMediaPlaylist(session, StreamSession.defaultVariant(), "smoke-token")
            .lines()
            .filter(line -> line.startsWith("#EXTINF:"))
            .map(line -> new BigDecimal(line.substring("#EXTINF:".length(), line.indexOf(','))))
            .toList();
    var expectedFirstSegment = segmentHolding(extinfDurations, startPosition);
    var handle = session.getHandle().orElseThrow();

    assertThat(expectedFirstSegment).isPositive();
    assertThat(session.getVariantHandles()).hasSize(1);
    assertThat(handle.startSequenceNumber()).isEqualTo(expectedFirstSegment);
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              assertThat(
                      segmentStore.segmentExists(
                          sessionId, SegmentNames.mediaSegmentName(expectedFirstSegment)))
                  .isTrue();
              assertThat(workerFixture.worker().processRunning(handle.attemptId())).isFalse();
            });
    assertThat(segmentStore.segmentExists(sessionId, "segment0.m4s")).isFalse();
  }

  // The segment that a player starts in: the first whose summed EXTINF durations pass the position.
  private static int segmentHolding(List<BigDecimal> extinfDurations, Duration position) {
    var seconds = DecimalSeconds.of(position);
    var end = BigDecimal.ZERO;
    for (int index = 0; index < extinfDurations.size(); index++) {
      end = end.add(extinfDurations.get(index));
      if (seconds.compareTo(end) < 0) {
        return index;
      }
    }

    return extinfDurations.size() - 1;
  }

  @Test
  @DisplayName("Should terminate FFmpeg process when session is destroyed")
  void shouldTerminateFfmpegProcessWhenSessionIsDestroyed() throws Exception {
    Files.createFile(testVideo.getParent().resolve("hold-producer"));
    var file = seedMediaFile();
    var options = StreamingOptions.builder().quality(VideoQuality.AUTO).build();

    var session = createSession(file.getId(), UUID.randomUUID(), options);
    var sessionId = session.getSessionId();

    await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> segmentStore.segmentExists(sessionId, "segment0.m4s"));

    var handle = session.getHandle().orElseThrow();
    assertThat(handle.status()).isEqualTo(TranscodeStatus.ACTIVE);
    assertThat(workerFixture.worker().processRunning(handle.attemptId())).isTrue();

    streamingService.destroySession(sessionId);

    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> assertThat(workerFixture.worker().processRunning(handle.attemptId())).isFalse());
  }

  @Test
  @DisplayName("Should remove session state when session is destroyed")
  void shouldRemoveSessionStateWhenSessionIsDestroyed() {
    var file = seedMediaFile();
    var options = StreamingOptions.builder().quality(VideoQuality.AUTO).build();

    var session = createSession(file.getId(), UUID.randomUUID(), options);
    var sessionId = session.getSessionId();

    await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> segmentStore.segmentExists(sessionId, "segment0.m4s"));

    streamingService.destroySession(sessionId);

    assertThat(streamingService.accessSession(playbackRequest(session))).isEmpty();
  }

  @Test
  @DisplayName("Should not deadlock when FFmpeg produces verbose stderr output")
  void shouldNotDeadlockWhenFfmpegProducesVerboseStderrOutput() throws Exception {
    Files.createFile(testVideo.getParent().resolve("verbose-stderr"));
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var attemptId = session.getHandle().orElseThrow().attemptId();

    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              assertThat(segmentStore.segmentExists(session.getSessionId(), "segment0.m4s"))
                  .isTrue();
              assertThat(segmentStore.segmentExists(session.getSessionId(), "segment1.m4s"))
                  .isTrue();
              assertThat(workerFixture.worker().processRunning(attemptId)).isFalse();
            });
  }

  @Test
  @DisplayName(
      "Should send the named audio track over HLS when the request names a later track of the file")
  void shouldSendTheNamedAudioTrackOverHlsWhenTheRequestNamesALaterTrackOfTheFile()
      throws Exception {
    var source = generateStereoThenMonoAudioTracks(8);
    probeRepository.setDefaultOutcome(probe(source));
    var file = seedMediaFile(source);

    var session =
        OutcomeTestSupport.accepted(
            streamingService.createSession(
                createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
                    .audioTrackPosition(OptionalInt.of(1))
                    .build()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    var firstSegment =
        SegmentNames.storedAudioRenditionSegmentName(
            renditionsOf(session).defaultTrackStreamIndex(), SegmentNames.mediaSegmentName(0));
    await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> segmentStore.segmentExists(session.getSessionId(), firstSegment));
    var sent =
        Files.write(
            temporaryDirectory.resolve("sent.mp4"),
            Fmp4Fixture.withInitializationSegmentBeside(
                segmentStore, session.getSessionId(), firstSegment));
    assertThat(workerFixture.worker().decodedAudio(source).channelLayout())
        .as("the file's first audio track")
        .isEqualTo("stereo");
    assertThat(workerFixture.worker().decodedAudio(sent).channelLayout())
        .as("the audio track that the stream session sends as its default rendition")
        .isEqualTo("mono");
  }

  @Test
  @DisplayName(
      "Should relocate twice when audio requests a distant segment then the segment just before it")
  void shouldRelocateTwiceWhenAudioRequestsADistantSegmentThenTheSegmentJustBeforeIt()
      throws Exception {
    // The held producer closes its final audio segment only at end of output, so leave media
    // beyond segment 9.
    var source = generateStereoThenMonoAudioTracks(72);
    probeRepository.setDefaultOutcome(probe(source));
    var file = seedMediaFile(source);
    var mono = workerFixture.worker().audioPackets(source, "a:1");
    // Keep each attempt alive until stopped. The first reads only 18 s, so segment 8 at 48 s
    // stays beyond the 24 s relocation gap even if the worker runs ahead.
    Files.createFile(source.getParent().resolve("hold-producer"));
    var limit = Files.createFile(source.getParent().resolve("limit-source-read"));
    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var original = session.getHandle().orElseThrow();
    var audio = renditionsOf(session);
    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(audio.defaultTrackStreamIndex()).isEqualTo(1);
    assertThat(audio.renditions()).hasSize(2);
    var second = audio.renditions().getLast().streamIndex();
    var sessionId = session.getSessionId();
    var initialization = requestAudio(sessionId, second, "init.mp4");
    assertThat(requestAudio(sessionId, second, "segment0.m4s")).isNotEmpty();
    Files.delete(limit);
    assertThat(original.startSequenceNumber()).isZero();
    assertThat(workerFixture.worker().processRunning(original.attemptId())).isTrue();

    var distant = requestAudio(sessionId, second, "segment8.m4s");
    var relocated = session.getHandle().orElseThrow();
    assertThat(relocated.attemptId()).isNotEqualTo(original.attemptId());
    assertThat(relocated.startSequenceNumber()).isEqualTo(8);
    // The file is readable before its upload event runs. Segment 9 supplies positive evidence
    // that this attempt covers 8, while the request below must still be able to recover 7.
    var storedAtEight = audioUpload(second, "segment8.m4s").get(30, TimeUnit.SECONDS);
    assertThat(storedAtEight.jobAttemptId()).isEqualTo(relocated.attemptId());
    assertThat(audioUpload(second, "segment9.m4s").get(30, TimeUnit.SECONDS).jobAttemptId())
        .isEqualTo(relocated.attemptId());
    assertThat(rig.passedOverAudioSegments().passedOver(sessionId, second, 8)).isTrue();
    assertThat(workerFixture.worker().processRunning(relocated.attemptId())).isTrue();

    var preceding = requestAudio(sessionId, second, "segment7.m4s");
    assertThat(storedAtEight.startSequenceNumber()).isEqualTo(8);
    var previous = session.getHandle().orElseThrow();
    assertThat(previous.attemptId()).isNotIn(original.attemptId(), relocated.attemptId());
    assertThat(previous.startSequenceNumber()).isEqualTo(7);
    assertThat(deliveredPackets(initialization, distant))
        .containsExactlyElementsOf(interval(mono, 48, 54));
    assertThat(deliveredPackets(initialization, preceding))
        .containsExactlyElementsOf(interval(mono, 42, 48));
  }

  private byte[] requestAudio(UUID sessionId, int streamIndex, String segment) throws Exception {
    try (var request =
        BoundedTask.start(
            () ->
                StoredSegments.bytes(
                    rig.coordinator().deliverAudioRendition(sessionId, streamIndex, segment)))) {
      return request.await(Duration.ofSeconds(30));
    }
  }

  private List<AudioPacket> deliveredPackets(byte[] initialization, byte[] segment)
      throws Exception {
    var media = Files.write(temporaryDirectory.resolve("rendition.mp4"), initialization);
    Files.write(media, segment, StandardOpenOption.APPEND);
    return workerFixture.worker().audioPackets(media, "a:0");
  }

  private static List<AudioPacket> interval(List<AudioPacket> source, int start, int end) {
    var packets =
        source.stream()
            .filter(packet -> packet.seconds() >= start && packet.seconds() < end)
            .toList();
    assertThat(packets).isNotEmpty();
    return packets;
  }

  @Test
  @DisplayName("Should keep each speaker distinct when ALAC encodes 6.1 as 6.1(back)")
  void shouldKeepEachSpeakerDistinctWhenAlacEncodes61As61Back() throws Exception {
    var source = generateAlacAndSurroundTracks();
    var probed = probe(source);
    var surround = probed.mediaProbe().audioStreams().get(1);
    assertThat(surround.audioProperties().orElseThrow().channelLayout()).contains("6.1");
    probeRepository.setDefaultOutcome(probed);
    var file = seedMediaFile(source);
    var declaration =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    aacEntryBuilder().build(),
                    audioEntryBuilder(AudioCodec.ALAC).maxChannels(8).build()))
            .build();

    var session =
        OutcomeTestSupport.accepted(
            streamingService.createSession(
                createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
                    .capabilityDeclaration(declaration)
                    .build()));

    var rendition = renditionsOf(session).renditions().get(1);
    assertThat(rendition.streamIndex()).isEqualTo(surround.index());
    assertThat(rendition.decision().mode()).isEqualTo(AudioMode.TRANSCODE);
    assertThat(rendition.decision().codec()).isEqualTo("alac");
    assertThat(rendition.decision().channelLayout()).contains(ChannelLayout.SIX_POINT_ONE_BACK);
    var segment = SegmentNames.storedAudioRenditionSegmentName(surround.index(), "segment0.m4s");
    await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> segmentStore.segmentExists(session.getSessionId(), segment));
    var sent =
        Files.write(
            temporaryDirectory.resolve("surround.mp4"),
            Fmp4Fixture.withInitializationSegmentBeside(
                segmentStore, session.getSessionId(), segment));
    var decoded = workerFixture.worker().decodedAudio(sent);

    assertThat(decoded.channelLayout()).isEqualTo("6.1(back)");
    var levels = decoded.channelLevels();
    assertThat(levels).hasSize(7);
    assertThat(levels.get(0)).as("FL").isCloseTo(-9.03, within(0.05));
    assertThat(levels.get(1)).as("FR").isCloseTo(-15.05, within(0.05));
    assertThat(levels.get(2)).as("FC").isCloseTo(-21.07, within(0.05));
    assertThat(levels.get(3)).as("LFE").isCloseTo(-27.09, within(0.05));
    assertThat(levels.get(4)).as("SL to BL").isCloseTo(-39.13, within(0.05));
    assertThat(levels.get(5)).as("SR to BR").isCloseTo(-45.15, within(0.05));
    assertThat(levels.get(6)).as("BC to BC").isCloseTo(-33.11, within(0.05));
  }

  // The copied default track selects ALAC for the FLAC rendition. In 6.1 order (FL FR FC LFE
  // BC SL SR), each sine halves the preceding amplitude, spacing their RMS levels 6 dB apart.
  private Path generateAlacAndSurroundTracks() throws Exception {
    var worker = workerFixture.worker();
    return worker.generateMedia(
        testVideo.resolveSibling("surround.mkv"),
        List.of(
            "-i",
            worker.containerPath(testVideo),
            "-f",
            "lavfi",
            "-i",
            "aevalsrc=sin(2*PI*240*t)/2|sin(2*PI*360*t)/4|sin(2*PI*480*t)/8"
                + "|sin(2*PI*60*t)/16|sin(2*PI*600*t)/32|sin(2*PI*720*t)/64"
                + "|sin(2*PI*840*t)/128:c=6.1:s=48000:d=10",
            "-map",
            "0:v",
            "-map",
            "0:a",
            "-map",
            "1:a",
            "-c:v",
            "copy",
            "-c:a:0",
            "alac",
            "-c:a:1",
            "flac"));
  }

  // A stereo audio track first and a mono audio track second, beside an H.264 picture that the
  // default declaration copies.
  private Path generateStereoThenMonoAudioTracks(int seconds) throws Exception {
    return workerFixture
        .worker()
        .generateMedia(
            testVideo.getParent().resolve("stereo-then-mono.mp4"),
            List.of(
                "-f",
                "lavfi",
                "-i",
                "testsrc=size=320x180:rate=24:duration=" + seconds,
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:duration=" + seconds,
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=880:duration=" + seconds,
                "-map",
                "0:v",
                "-map",
                "1:a",
                "-map",
                "2:a",
                "-c:v",
                "libx264",
                "-pix_fmt",
                "yuv420p",
                "-g",
                "24",
                "-c:a",
                "aac",
                "-ac:a:0",
                "2",
                "-ac:a:1",
                "1"));
  }
}
