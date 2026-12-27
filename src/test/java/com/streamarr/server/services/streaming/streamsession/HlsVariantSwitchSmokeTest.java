package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.hevcEntryBuilder;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static com.streamarr.server.support.HlsPlaylistLines.streamUrlQuery;
import static com.streamarr.server.support.StreamPaths.resourceOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.streamarr.server.controllers.StreamController;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.ProbePriority;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.task.ProbeTaskRequest;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.CapturingKeyframePacketScanRequests;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeTransactionManager;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.BitrateScanRequesters;
import com.streamarr.server.fixtures.Fmp4Fixture;
import com.streamarr.server.fixtures.PlaybackSessionFixture;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.fixtures.WorkerContainerFixture;
import com.streamarr.server.fixtures.WorkerContainerFixture.NumberedPicture;
import com.streamarr.server.fixtures.WorkerContainerFixture.ProbedPackets;
import com.streamarr.server.properties.RemoteTranscodeProperties;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.properties.SubtitleProperties;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.library.ProbeExecution;
import com.streamarr.server.services.probe.PersistedProbeReader;
import com.streamarr.server.services.probe.PlaybackProbeClaims;
import com.streamarr.server.services.streaming.PlaybackAuthorityDecision;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.directplay.DirectPlayMetrics;
import com.streamarr.server.services.streaming.directplay.DirectPlaySourceService;
import com.streamarr.server.services.streaming.events.JobAttemptCompletedEvent;
import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.local.InMemoryStreamSessionRegistry;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.remote.probe.RemoteFfprobeService;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.services.streaming.subtitle.SubtitleLayerFiles;
import com.streamarr.server.services.streaming.subtitle.SubtitleSegments;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import com.streamarr.server.support.HlsPlaylistLines;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Plays an encoded lower variant and the copy beside it as a client does, through the stream
 * endpoints and the pinned worker image. All cases share one worker and the read sources. Each case
 * starts its own stream session, so a switch starts a job attempt at the requested segment.
 */
@Tag("SmokeTest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("HLS Copied and Encoded Variant Switch Smoke Tests")
class HlsVariantSwitchSmokeTest {

  private static final int SEGMENT_SECONDS = 6;
  private static final int FRAMES_PER_SECOND = 24;
  // ffprobe reads the Matroska source's timestamps in whole milliseconds, and the served MP4's in
  // its track's timescale.
  private static final Offset<Double> MATROSKA_ROUNDING = within(0.001);
  private static final String TOKEN = "smoke-token";
  private static final Duration RESPONSE_BOUND = Duration.ofSeconds(90);
  private static final String VIDEO = "video";
  private static final String AUDIO = "audio";

  private static final Pattern VIDEO_RANGE = Pattern.compile("VIDEO-RANGE=([A-Z]+)");

  // What ffprobe reads of a frame's range and bit depth: its pixel format, its colour description
  // and, for HDR10, its mastering display and content light level.
  private static final List<String> RANGE_SIGNALLING =
      List.of(
          "pix_fmt",
          "color_range",
          "color_space",
          "color_primaries",
          "color_transfer",
          "red_x",
          "red_y",
          "green_x",
          "green_y",
          "blue_x",
          "blue_y",
          "white_point_x",
          "white_point_y",
          "min_luminance",
          "max_luminance",
          "max_content",
          "max_average");

  // Noise keeps the copy's bitrate above the 360p variant's, so Auto lists that variant. A 360p
  // encode loses the noise and keeps the bars that show each frame number. The last AAC frame ends
  // after the last picture does.
  private static final List<String> NOISY_480P_PICTURE_AND_TONE =
      List.of(
          "-f",
          "lavfi",
          "-i",
          "testsrc2=size=854x480:duration=23:rate=24,noise=alls=40:allf=t,"
              + WorkerContainerFixture.frameNumberBars(),
          "-f",
          "lavfi",
          "-i",
          "sine=frequency=440:duration=23");

  private static final List<String> AAC_IN_MATROSKA =
      List.of("-c:a", "aac", "-shortest", "-f", "matroska");

  // The 6 s slot [12 s, 18 s) holds no keyframe and joins the segment before it (ADR 0037, segment
  // list), so the copy's three segments last 10, 10 and 3 s. The stream describes its colours as
  // BT.709, as the worker's 8-bit SDR encode does.
  private static final List<String> H264_AT_3_MBPS_WITH_KEYFRAMES_TEN_SECONDS_APART =
      List.of(
          "-c:v",
          "libx264",
          "-preset",
          "veryfast",
          "-pix_fmt",
          "yuv420p",
          "-b:v",
          "3M",
          "-g",
          "1000",
          "-keyint_min",
          "1000",
          "-sc_threshold",
          "0",
          "-force_key_frames",
          "0,10,20",
          "-x264-params",
          "colorprim=bt709:transfer=bt709:colormatrix=bt709");

  // 10-bit PQ H.265 with a mastering display and a content light level, as an HDR10 source carries
  // them. A closed GOP of 240 frames puts the keyframes at the same 0, 10 and 20 s.
  private static final String HDR10_X265_PARAMETERS =
      "keyint=240:min-keyint=240:scenecut=0:open-gop=0:log-level=error"
          + ":colorprim=bt2020:colormatrix=bt2020nc:transfer=smpte2084"
          + ":master-display=G(8500,39850)B(6550,2300)R(35400,14600)"
          + "WP(15635,16450)L(10000000,50)"
          + ":max-cll=1000,400";

  // libx264's default B-frames give the copy a reorder delay, as the worker's own encode has.
  private static final SwitchedSource SDR_WITH_B_FRAMES =
      sdrSource("sdr-with-b-frames.mkv", List.of());

  // Without B-frames the copy has no reorder delay and the worker's encode has one, so the two
  // variants agree only when each places its frames by presentation time.
  private static final SwitchedSource SDR_WITHOUT_B_FRAMES =
      sdrSource("sdr-without-b-frames.mkv", List.of("-bf", "0"));

  private static final SwitchedSource HDR10_WITH_B_FRAMES =
      hdr10Source("hdr10-with-b-frames.mkv", HDR10_X265_PARAMETERS);

  private static final SwitchedSource HDR10_WITHOUT_B_FRAMES =
      hdr10Source("hdr10-without-b-frames.mkv", HDR10_X265_PARAMETERS + ":bframes=0");

  private static final List<Variant> FROM_THE_COPY =
      List.of(Variant.COPIED, Variant.ENCODED, Variant.COPIED);

  private static final List<Variant> FROM_THE_ENCODED_VARIANT =
      List.of(Variant.ENCODED, Variant.COPIED, Variant.ENCODED);

  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final FakeMediaFileContainerInfoRepository probeOutcomes =
      new FakeMediaFileContainerInfoRepository();
  private final AuthenticatedIdentity viewer =
      StreamSessionFixture.identityFor(
          StreamSessionFixture.defaultPlaybackAuthorityBuilder().build());
  private final Map<SwitchedSource, ReadMedia> sources = new HashMap<>();
  // The stream session that the next requests play. Its playback token names it.
  private volatile StreamSession playing;
  private volatile ProducerLifecycleService producerLifecycle;
  private WorkerStreamingSmokeFixture workerFixture;
  private RemoteTranscodeExecutor transcodeExecutor;
  private LocalSegmentStore segmentStore;
  private StreamSessionService streamingService;
  private PlaybackSessionService playbackSessions;
  private MockMvc streamEndpoints;
  private Path sourceRoot;
  private Path playedDirectory;
  private Path subtitleDirectory;

  @BeforeAll
  void startTheWorkerAndProbeEachSource(@TempDir Path classDirectory) throws Exception {
    sourceRoot = Files.createDirectory(classDirectory.resolve("media"));
    playedDirectory = Files.createDirectory(classDirectory.resolve("played"));
    subtitleDirectory = Files.createDirectory(classDirectory.resolve("subtitles"));
    segmentStore = new LocalSegmentStore(Files.createDirectory(classDirectory.resolve("segments")));
    workerFixture =
        WorkerStreamingSmokeFixture.builder()
            .sourceRoot(sourceRoot)
            .segmentStore(segmentStore)
            .eventPublisher(this::onWorkerEvent)
            .build();
    workerFixture.start();
    var workerSessions = workerFixture.workerSessions();
    var namespaceId = workerFixture.sourceNamespaceId();
    transcodeExecutor = new RemoteTranscodeExecutor(workerSessions, namespaceId, sourceRoot);
    var probes = new RemoteFfprobeService(workerSessions, namespaceId, sourceRoot);
    for (var switched :
        List.of(
            SDR_WITH_B_FRAMES, SDR_WITHOUT_B_FRAMES, HDR10_WITH_B_FRAMES, HDR10_WITHOUT_B_FRAMES)) {
      var source =
          workerFixture
              .worker()
              .generateMedia(
                  sourceRoot.resolve(switched.fileName()), switched.generatorArguments());
      storeProbeOutcome(source, probes);
      sources.put(switched, read(source));
    }
  }

  @BeforeEach
  void startTheStreamingService() {
    var workerSessions = workerFixture.workerSessions();
    var properties =
        StreamingProperties.builder()
            .targetSegmentDuration(Duration.ofSeconds(SEGMENT_SECONDS))
            .sessionTimeout(Duration.ofSeconds(60))
            .producerStallThreshold(Duration.ofSeconds(10))
            .build();
    var sessionRegistry = new InMemoryStreamSessionRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(sessionRegistry)
            .heldRequests(workerSessions.heldSegmentRequests())
            .sessionMutex(new MutexFactory<>())
            .build();
    producerLifecycle = rig.lifecycle();
    workerFixture.creditUploadsTo(rig.mediaSegmentPublications());
    streamingService =
        streamSessionServiceBuilder()
            .meterRegistry(new SimpleMeterRegistry())
            .mediaFileRepository(mediaFiles)
            .connectedWorkers(transcodeExecutor)
            .segmentStore(segmentStore)
            .playbackProbeService(playbackProbeServiceBuilder(probeOutcomes).build())
            .transcodeDecisionService(
                new TranscodeDecisionService(properties, new SimpleMeterRegistry()))
            .qualityLadderService(new QualityLadderService())
            .properties(properties)
            .authorityGate((_, _) -> PlaybackAuthorityDecision.ALLOWED)
            .runtimeRegistry(sessionRegistry)
            .producerLifecycle(producerLifecycle)
            .deliveryCoordinator(rig.coordinator())
            .unservedSegments(rig.unservedSegments())
            .build();
    playbackSessions = PlaybackSessionFixture.playbackServiceBuilder(streamingService).build();
    var directPlayMetrics = new DirectPlayMetrics(new SimpleMeterRegistry());
    var subtitleDocuments =
        new SubtitleDocumentStore(
            new SubtitleProperties(subtitleDirectory.toString(), Duration.ofHours(1)),
            new FakeServerSettingsRepository());
    streamEndpoints =
        MockMvcBuilders.standaloneSetup(
                new StreamController(
                    streamingService,
                    new HlsPlaylistService(properties, UploadBudgetFixture.OFF),
                    rig.coordinator(),
                    new FakeAuthorizationService(this::playbackIdentity, TOKEN),
                    new DirectPlaySourceService(
                        new RemoteTranscodeProperties(
                            workerFixture.sourceNamespaceId(), sourceRoot.toString()),
                        directPlayMetrics,
                        rig.lifecycle()),
                    directPlayMetrics,
                    new SubtitleSegments(subtitleDocuments, properties),
                    new SubtitleLayerFiles(subtitleDocuments),
                    (id, _, _) -> streamingService.findSession(id).isPresent()))
            .build();
  }

  // The application's listeners restart a job attempt's stall clock when its worker reports
  // progress, and settle a stream copy that ran short when its job attempt completes.
  private void onWorkerEvent(Object event) {
    var lifecycle = producerLifecycle;
    if (lifecycle == null) {
      return;
    }

    switch (event) {
      case JobAttemptProgressedEvent progressed ->
          new JobAttemptProgressListener(lifecycle).onJobAttemptProgressed(progressed);
      case JobAttemptCompletedEvent completed ->
          new ShortCopyListener(lifecycle, _ -> {}).onJobAttemptCompleted(completed);
      default -> {
        // These tests need no other listener.
      }
    }
  }

  @AfterEach
  void endTheStreamSessions() {
    if (streamingService == null) {
      return;
    }

    streamingService
        .getAllSessions()
        .forEach(session -> streamingService.endStreamSession(session.getRegistration()));
  }

  @AfterAll
  void stopTheWorker() {
    if (workerFixture != null) {
      workerFixture.close();
    }
  }

  // RFC 8216 §6.2.4: matching content has matching timestamps, so that a client can switch between
  // variants. The player changes variant at both boundaries of the merged segment [10 s, 20 s). The
  // server never pads a copy at its end.
  @ParameterizedTest(name = "{0}")
  @MethodSource("everySource")
  @DisplayName(
      "Should present every source frame and audio packet once when a player switches from the"
          + " copy to an encoded variant and back at each boundary of a merged segment list")
  void shouldPresentEverySourceFrameAndAudioPacketOnceWhenAPlayerSwitchesAndEndsOnTheCopy(
      SwitchedSource switched) throws Exception {
    var playback = playSwitching(switched, FROM_THE_COPY);
    var sourceFrames = sourceFrames(playback.source());
    var presented = presentedPictures(playback.played());

    assertSwitchedSegmentsPlayAsTheSource(playback);
    assertThat(presented)
        .extracting(PresentedPicture::frame)
        .as(
            "the video frames that the player presents across its switches at 10 and 20 s: every"
                + " source frame once, and none after the copy's last")
        .containsExactlyElementsOf(sourceFrames);
    assertThat(presented)
        .as("the source picture that the player presents at each of those frames: its own")
        .containsExactlyElementsOf(eachShowingItsOwnNumber(sourceFrames));
    assertEverySourceAudioPacketPlaysOnce(playback);
  }

  static Stream<Named<SwitchedSource>> everySource() {
    return Stream.of(
        Named.of("an SDR H.264 source with B-frames", SDR_WITH_B_FRAMES),
        Named.of("an SDR H.264 source without B-frames", SDR_WITHOUT_B_FRAMES),
        Named.of("an HDR10 H.265 source with B-frames", HDR10_WITH_B_FRAMES),
        Named.of("an HDR10 H.265 source without B-frames", HDR10_WITHOUT_B_FRAMES));
  }

  // ADR 0037, early ends: the encode that the player's last switch starts at 20 s repeats the
  // source's last picture at the output frame rate up to the advertised end.
  @ParameterizedTest(name = "{0}")
  @MethodSource("sourcesWithBFrames")
  @DisplayName(
      "Should present every source frame once and then hold the last picture to the advertised"
          + " end when a player switches from an encoded variant to the copy and back")
  void shouldPresentEverySourceFrameOnceThenHoldTheLastPictureWhenAPlayerEndsOnTheEncodedVariant(
      SwitchedSource switched) throws Exception {
    var playback = playSwitching(switched, FROM_THE_ENCODED_VARIANT);
    var sourceFrames = sourceFrames(playback.source());
    var heldFrames = framesFrom(sourceFrames.size(), playback.advertisedEnd());
    var presented = presentedPictures(playback.played());

    // The noise differs in every source picture. A held frame repeats a picture through a lossy
    // encode, so it changes a little: 0.01 where two source pictures differed by at least 4.7 in
    // 8-bit H.264, and 0.30 against 21.6 in 10-bit H.265.
    var lastPictureChanges =
        workerFixture.worker().lumaChangeFromPreviousFrame(playback.played().getLast().path());
    var firstHeld = lastPictureChanges.size() - heldFrames.size();
    var smallestSourceChange = Collections.min(lastPictureChanges.subList(1, firstHeld));

    assertSwitchedSegmentsPlayAsTheSource(playback);
    assertThat(heldFrames)
        .as("the source's last picture ends before the advertised end, so an encode holds it")
        .isNotEmpty();
    assertThat(presented)
        .extracting(PresentedPicture::frame)
        .as(
            "the video frames that the player presents across its switches at 10 and 20 s: every"
                + " source frame once, then the frames that the encoded last segment holds")
        .containsExactlyElementsOf(concat(sourceFrames, heldFrames));
    assertThat(presented)
        .as(
            "the source picture that the player presents at each of those frames: its own, then"
                + " the last source picture at each held frame")
        .containsExactlyElementsOf(
            concat(
                eachShowingItsOwnNumber(sourceFrames),
                eachShowing(heldFrames, sourceFrames.getLast())));
    assertThat(lastPictureChanges.subList(firstHeld, lastPictureChanges.size()))
        .as(
            "each held frame repeats the picture before it, where the smallest change between two"
                + " source pictures of that segment is %s",
            smallestSourceChange)
        .isNotEmpty()
        .allSatisfy(change -> assertThat(change).isLessThan(smallestSourceChange / 4));
    assertEverySourceAudioPacketPlaysOnce(playback);
  }

  // A source without B-frames adds nothing here. The player that starts on its copy already crosses
  // from a copy without a reorder delay to the encode and back.
  static Stream<Named<SwitchedSource>> sourcesWithBFrames() {
    return Stream.of(
        Named.of("an SDR H.264 source with B-frames", SDR_WITH_B_FRAMES),
        Named.of("an HDR10 H.265 source with B-frames", HDR10_WITH_B_FRAMES));
  }

  // What holds whichever variant the player ends on. Both variants stay in the copy's codec family,
  // range and bit depth (ADR 0086). The audio is checked after the frames, because a failure there
  // names the frame numbers that a switch lost or repeated.
  private static void assertSwitchedSegmentsPlayAsTheSource(SwitchingPlayback playback) {
    var source = playback.source();
    var copied = playback.playlists().get(Variant.COPIED);
    var encoded = playback.playlists().get(Variant.ENCODED);
    var played = playback.played();

    assertThat(picturesOnTimeline(source, 0).toList())
        .as("the frame number that each source picture shows at its presentation time: its own")
        .containsExactlyElementsOf(eachShowingItsOwnNumber(sourceFrames(source)));
    assertThat(
            playback
                .session()
                .decisionOf(StreamSession.defaultVariant())
                .transcodeMode()
                .copiesVideo())
        .as("the first-listed variant copies the video")
        .isTrue();
    assertThat(playback.multivariant().variantUris())
        .as("the multivariant playlist lists the copy first and one encoded variant below it")
        .containsExactly(
            "stream.m3u8?" + streamUrlQuery(playback.session(), TOKEN),
            "360p/stream.m3u8?" + streamUrlQuery(playback.session(), TOKEN));
    assertThat(playback.multivariant().videoRanges())
        .as("both variants announce the source's range, so a player treats them as one ladder")
        .containsExactly(playback.switched().videoRange(), playback.switched().videoRange());
    assertThat(playback.session().decisionOf("360p").transcodeMode().copiesVideo())
        .as("the 360p variant encodes the video")
        .isFalse();
    assertThat(copied.listing().segments())
        .extracting(ListedSegment::seconds)
        .as("the copy's segments open at the keyframes 10 s apart")
        .startsWith(10.0, 10.0)
        .hasSameSizeAs(played);
    assertThat(encoded.listing())
        .as("the encoded variant's playlist lists the copy's segments")
        .isEqualTo(copied.listing());
    assertThat(playback.playedFrom(Variant.COPIED))
        .flatExtracting(ReadMedia::pictures)
        .as("the segments played from the copy decode to the source's own pictures")
        .isSubsetOf(source.pictures());
    assertThat(playback.playedFrom(Variant.ENCODED))
        .flatExtracting(ReadMedia::pictures)
        .as("the segments played from the 360p variant decode to none of the source's pictures")
        .isNotEmpty()
        .doesNotContainAnyElementsOf(source.pictures());
    assertThat(played)
        .extracting(ReadMedia::videoCodecs)
        .as("each played segment is in the copy's codec family")
        .containsOnly(source.videoCodecs());
    assertThat(played)
        .extracting(ReadMedia::rangeSignalling)
        .as("each played segment signals the source's range and bit depth")
        .containsOnly(source.rangeSignalling());
    assertThat(played)
        .extracting(ReadMedia::decodedFrameCount)
        .as("each played segment decodes every frame it holds alone, so it opens on a keyframe")
        .containsExactlyElementsOf(played.stream().map(ReadMedia::heldFrameCount).toList());
  }

  // The job attempt of each variant writes the audio rendition beside its video, so a switch also
  // changes the job attempt that the player's audio comes from (ADR 0043). Matroska places the AAC
  // encoder's priming packet before zero, and a rendition starts at media time zero.
  private static void assertEverySourceAudioPacketPlaysOnce(SwitchingPlayback playback) {
    var source = playback.source().packets().fromMediaTimeZero();
    var played = playback.playedAudio();

    assertThat(playback.audio().listing())
        .as("the audio rendition's playlist lists the copy's segments")
        .isEqualTo(playback.playlists().get(Variant.COPIED).listing());
    assertThat(played)
        .flatExtracting(packets -> packets.dataHashesOf(AUDIO))
        .as("the audio packets that the player plays across its switches at 10 and 20 s")
        .containsExactlyElementsOf(source.dataHashesOf(AUDIO));
    assertThat(
            played.stream()
                .flatMap(packets -> packets.presentationTimesOf(AUDIO).stream())
                .toList())
        .as("when each of those audio packets presents")
        .zipSatisfy(
            source.presentationTimesOf(AUDIO),
            (served, inSource) -> assertThat(served).isCloseTo(inSource, MATROSKA_ROUNDING));
  }

  // Plays segment N of the variant that the player takes for it and segment N of the audio
  // rendition, then reads every played segment.
  private SwitchingPlayback playSwitching(
      SwitchedSource switched, List<Variant> variantOfEachSegment) throws Exception {
    var source = sources.get(switched);
    var session = startAutoPlayback(source.path(), switched.declaration());
    var multivariant = multivariantPlaylist();
    var playlists =
        Map.of(
            Variant.COPIED,
            mediaPlaylist(multivariant.variantUris().getFirst()),
            Variant.ENCODED,
            mediaPlaylist(multivariant.variantUris().getLast()));
    var audio = mediaPlaylist(multivariant.defaultAudioUri());
    var videoFiles = new ArrayList<Path>();
    var audioFiles = new ArrayList<Path>();
    for (var index = 0; index < variantOfEachSegment.size(); index++) {
      videoFiles.add(playable(playlists.get(variantOfEachSegment.get(index)), index));
      audioFiles.add(playable(audio, index));
    }

    var played = new ArrayList<ReadMedia>();
    for (var file : videoFiles) {
      played.add(read(file));
    }

    var playedAudio = new ArrayList<ProbedPackets>();
    for (var file : audioFiles) {
      playedAudio.add(workerFixture.worker().probedPackets(file));
    }

    return SwitchingPlayback.builder()
        .switched(switched)
        .source(source)
        .session(session)
        .multivariant(multivariant)
        .playlists(playlists)
        .variantOfEachSegment(variantOfEachSegment)
        .played(List.copyOf(played))
        .audio(audio)
        .playedAudio(List.copyOf(playedAudio))
        .build();
  }

  // An H.264 player in 8-bit SDR: Auto copies the source and encodes the 360p variant in H.264.
  private static SwitchedSource sdrSource(String fileName, List<String> encoderArguments) {
    var arguments = new ArrayList<>(NOISY_480P_PICTURE_AND_TONE);
    arguments.addAll(H264_AT_3_MBPS_WITH_KEYFRAMES_TEN_SECONDS_APART);
    arguments.addAll(encoderArguments);
    arguments.addAll(AAC_IN_MATROSKA);
    return SwitchedSource.builder()
        .fileName(fileName)
        .generatorArguments(List.copyOf(arguments))
        .declaration(defaultDeclarationBuilder().build())
        .videoRange("SDR")
        .build();
  }

  // A player of H.264 in 8-bit SDR and of H.265 and AV1 up to 10 bits in SDR, PQ and HLG: Auto
  // copies the source and encodes the 360p variant in the copy's range and bit depth. The codec
  // preference puts AV1 before H.265, so only the copy's codec family makes that variant H.265.
  private static SwitchedSource hdr10Source(String fileName, String x265Parameters) {
    var arguments = new ArrayList<>(NOISY_480P_PICTURE_AND_TONE);
    arguments.addAll(
        List.of(
            "-c:v",
            "libx265",
            "-preset",
            "ultrafast",
            "-pix_fmt",
            "yuv420p10le",
            "-b:v",
            "3M",
            "-x265-params",
            x265Parameters,
            "-tag:v",
            "hvc1"));
    arguments.addAll(AAC_IN_MATROSKA);
    var everyRange = List.of(CompatibleBase.SDR, CompatibleBase.PQ, CompatibleBase.HLG);
    return SwitchedSource.builder()
        .fileName(fileName)
        .generatorArguments(List.copyOf(arguments))
        .declaration(
            defaultDeclarationBuilder()
                .video(
                    List.of(
                        h264EntryBuilder().build(),
                        hevcEntryBuilder().compatibleBases(everyRange).build(),
                        av1EntryBuilder().compatibleBases(everyRange).build()))
                .build())
        .videoRange("PQ")
        .build();
  }

  // Runs the probe task of the source with the worker, as a library scan requests it.
  private void storeProbeOutcome(Path source, RemoteFfprobeService probes) throws Exception {
    var file =
        mediaFiles.save(
            MediaFile.builder()
                .libraryId(UUID.randomUUID())
                .filepathUri(FilepathCodec.encode(source))
                .filename(source.getFileName().toString())
                .status(MediaFileStatus.MATCHED)
                .size(Files.size(source))
                .build());
    ProbeExecution.builder()
        .mediaFiles(mediaFiles)
        .reader(new PersistedProbeReader(probeOutcomes))
        .producer(probes)
        .fileSystem(FileSystems.getDefault())
        .outcomes(probeOutcomes)
        .packetScans(new CapturingKeyframePacketScanRequests())
        .bitrateScans(BitrateScanRequesters.none())
        .eventPublisher(new CapturingEventPublisher())
        .transactionManager(new FakeTransactionManager())
        .playbackProbeClaims(new PlaybackProbeClaims(System::nanoTime, new SimpleMeterRegistry()))
        .build()
        .execute(
            ProbeTaskRequest.builder()
                .mediaFileId(file.getId())
                .libraryId(file.getLibraryId())
                .filepathUri(file.getFilepathUri())
                .snapshot(
                    SourceFileSnapshot.of(Files.readAttributes(source, BasicFileAttributes.class)))
                .probeVersion(ProbeVersion.CURRENT)
                .build(),
            ProbePriority.BACKGROUND);
  }

  // Starts playback in Auto as the client's mutation does. The playback token that the client then
  // sends to the stream endpoints names the stream session of the format attempt.
  private StreamSession startAutoPlayback(Path source, ClientCapabilityDeclaration declaration) {
    var file = mediaFiles.findFirstByFilepathUri(FilepathCodec.encode(source)).orElseThrow();
    var playback =
        PlaybackSessionFixture.acceptedPlayback(
            playbackSessions.start(
                PlaybackSessionFixture.startPlaybackBuilder()
                    .mediaFileId(file.getId())
                    .identity(viewer)
                    .capabilityDeclaration(declaration)
                    .build()));

    assertThat(playback.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    var session = ((PlaybackFormatAttempt.Ready) playback.currentFormatAttempt()).session();
    playing = session;
    return session;
  }

  private AuthenticatedIdentity playbackIdentity() {
    return AuthenticatedIdentityFixture.defaultIdentityBuilder()
        .accountId(viewer.accountId())
        .authSessionId(viewer.authSessionId())
        .householdId(viewer.householdId())
        .contextHouseholdId(viewer.contextHouseholdId())
        .profileId(viewer.profileId())
        .streamSessionId(playing.getStreamSessionId())
        .build();
  }

  private MultivariantPlaylist multivariantPlaylist() throws Exception {
    var response = responseTo(streamUri("multivariant.m3u8?t=" + TOKEN));

    assertThat(response.getStatus()).isEqualTo(HttpStatus.OK.value());
    return MultivariantPlaylist.parse(response.getContentAsString());
  }

  private MediaPlaylist mediaPlaylist(String playlistUri) throws Exception {
    var uri = streamUri(playlistUri);
    var response = responseTo(uri);

    assertThat(response.getStatus()).as("the status of %s", uri).isEqualTo(HttpStatus.OK.value());
    return MediaPlaylist.parse(uri, response.getContentAsString());
  }

  private URI streamUri(String relativeUri) {
    return URI.create(resourceOf(playing.getStreamSessionId(), relativeUri));
  }

  // The playlist's initialization segment and one of its media segments, requested by the URIs
  // that the playlist lists, as one file that a player reads.
  private Path playable(MediaPlaylist playlist, int segmentIndex) throws Exception {
    var media = new ByteArrayOutputStream();
    media.writeBytes(bodyOf(playlist.resolve(playlist.initializationUri())));
    media.writeBytes(bodyOf(playlist.resolve(playlist.segmentUris().get(segmentIndex))));
    return Files.write(
        Files.createTempFile(playedDirectory, "served", ".mp4"), media.toByteArray());
  }

  private byte[] bodyOf(URI uri) throws Exception {
    var response = responseTo(uri);

    assertThat(response.getStatus()).as("the status of %s", uri).isEqualTo(HttpStatus.OK.value());
    return response.getContentAsByteArray();
  }

  // A segment request waits for its segment, so each response is bounded.
  private MockHttpServletResponse responseTo(URI uri) throws Exception {
    return CompletableFuture.supplyAsync(
            () -> {
              try {
                return streamEndpoints.perform(get(uri)).andReturn().getResponse();
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            })
        .get(RESPONSE_BOUND.toSeconds(), TimeUnit.SECONDS);
  }

  // What a player decodes from one file, read once with the worker image's FFmpeg. Pictures are
  // compared and not video packets, because the worker's Annex B filter changes a copied H.265
  // keyframe's bytes. The noise makes every picture differ.
  private ReadMedia read(Path media) throws Exception {
    var worker = workerFixture.worker();
    var firstFrame = worker.firstVideoFrame(media);
    return ReadMedia.builder()
        .path(media)
        .pictures(worker.decodedVideoFrameHashes(media))
        .numberedPictures(worker.decodedNumberedPictures(media))
        .packets(worker.probedPackets(media))
        .rangeSignalling(
            RANGE_SIGNALLING.stream()
                .filter(firstFrame::containsKey)
                .collect(Collectors.toMap(field -> field, firstFrame::get)))
        .build();
  }

  // ffprobe reports a fragmented MP4's timestamps later by its reorder delay, which differs between
  // the copy and the encode. So the first sample's time comes from the boxes, less the edit that a
  // player applies (ISO/IEC 14496-12 8.6.6), and ffprobe gives each picture's distance from it.
  private static List<PresentedPicture> presentedPictures(List<ReadMedia> media) throws Exception {
    var presented = new ArrayList<PresentedPicture>();
    for (var file : media) {
      var bytes = Files.readAllBytes(file.path());
      var firstSample =
          Fmp4Fixture.firstVideoPresentationTime(bytes) - Fmp4Fixture.videoEditMediaTime(bytes);
      var firstPacket = file.packets().presentationTimesOf(VIDEO).getFirst();
      picturesOnTimeline(file, firstSample - firstPacket).forEach(presented::add);
    }

    return presented;
  }

  // A player presents each picture at the picture's own presentation time, in whatever order the
  // decoder outputs the pictures. A picture with a wrong time therefore shows at another frame.
  private static Stream<PresentedPicture> picturesOnTimeline(ReadMedia file, double shift) {
    return file.numberedPictures().stream()
        .map(picture ->
            new PresentedPicture(
                frameNumber(picture.presentationSeconds() + shift), picture.frameNumber()))
        .sorted(Comparator.comparingLong(PresentedPicture::frame));
  }

  private static List<PresentedPicture> eachShowingItsOwnNumber(List<Long> frames) {
    return frames.stream().map(frame -> new PresentedPicture(frame, frame)).toList();
  }

  private static List<PresentedPicture> eachShowing(List<Long> frames, long picture) {
    return frames.stream().map(frame -> new PresentedPicture(frame, picture)).toList();
  }

  // Matroska stores each frame's presentation time itself, so ffprobe reads it unchanged.
  private static List<Long> sourceFrames(ReadMedia source) {
    return source.packets().presentationTimesOf(VIDEO).stream()
        .map(HlsVariantSwitchSmokeTest::frameNumber)
        .sorted()
        .toList();
  }

  private static long frameNumber(double seconds) {
    return Math.round(seconds * FRAMES_PER_SECOND);
  }

  // ADR 0037, early ends: an encode repeats its last picture at the output frame rate, and no held
  // frame starts at or after the advertised end.
  private static List<Long> framesFrom(long firstFrame, double advertisedEnd) {
    return Stream.iterate(firstFrame, frame -> frame + 1)
        .takeWhile(frame -> (double) frame / FRAMES_PER_SECOND < advertisedEnd)
        .toList();
  }

  private static <T> List<T> concat(List<T> first, List<T> second) {
    return Stream.concat(first.stream(), second.stream()).toList();
  }

  private enum Variant {
    COPIED,
    ENCODED
  }

  // One frame of the 24 fps timeline and the number of the source picture that it shows.
  private record PresentedPicture(long frame, long picture) {}

  @Builder
  private record ReadMedia(
      Path path,
      List<String> pictures,
      List<NumberedPicture> numberedPictures,
      ProbedPackets packets,
      Map<String, String> rangeSignalling) {

    List<String> videoCodecs() {
      return packets.codecsOf(VIDEO);
    }

    // FFmpeg's hashes leave out a picture whose time comes before the previous picture's time.
    // The numbered pictures keep that picture, so the assertion on each frame's picture names the
    // misplaced picture.
    long decodedFrameCount() {
      return numberedPictures.size();
    }

    long heldFrameCount() {
      return packets.presentationTimesOf(VIDEO).size();
    }
  }

  // One player's playback of a source: the playlists that it read, what it decodes from each video
  // segment that it played, and the packets of each audio segment.
  @Builder
  private record SwitchingPlayback(
      SwitchedSource switched,
      ReadMedia source,
      StreamSession session,
      MultivariantPlaylist multivariant,
      Map<Variant, MediaPlaylist> playlists,
      List<Variant> variantOfEachSegment,
      List<ReadMedia> played,
      MediaPlaylist audio,
      List<ProbedPackets> playedAudio) {

    List<ReadMedia> playedFrom(Variant variant) {
      return IntStream.range(0, played.size())
          .filter(index -> variantOfEachSegment.get(index) == variant)
          .mapToObj(played::get)
          .toList();
    }

    double advertisedEnd() {
      return playlists.get(Variant.COPIED).listing().end();
    }
  }

  private record ListedSegment(double seconds, boolean afterDiscontinuity) {}

  // What lets a client take segment N from either variant (RFC 8216 §6.2.4). Equal media sequence
  // numbers and segment durations make segment N hold the same media in both.
  @Builder
  private record Listing(
      int targetDuration,
      Optional<String> playlistType,
      int mediaSequence,
      int discontinuitySequence,
      List<ListedSegment> segments) {

    // The advertised end, where the last listed segment ends.
    double end() {
      return segments.stream().mapToDouble(ListedSegment::seconds).sum();
    }
  }

  // A source, the player's declaration, and the range that every variant then announces.
  @Builder
  private record SwitchedSource(
      String fileName,
      List<String> generatorArguments,
      ClientCapabilityDeclaration declaration,
      String videoRange) {}

  // Each variant's URI and VIDEO-RANGE in the playlist's order, and the default audio rendition's
  // URI. A variant without a VIDEO-RANGE is SDR (draft-pantos-hls-rfc8216bis §4.4.6.2).
  private record MultivariantPlaylist(
      List<String> variantUris, List<String> videoRanges, String defaultAudioUri) {

    static MultivariantPlaylist parse(String playlist) {
      var variantUris = playlist.lines().filter(line -> !line.startsWith("#")).toList();
      var videoRanges =
          playlist
              .lines()
              .filter(line -> line.startsWith("#EXT-X-STREAM-INF:"))
              .map(line ->
                  VIDEO_RANGE.matcher(line).results().map(found -> found.group(1)).findFirst())
              .map(range -> range.orElse("SDR"))
              .toList();
      var defaultAudioUri =
          HlsPlaylistLines.audioRenditionLines(playlist).stream()
              .map(HlsPlaylistLines::attributesOf)
              .filter(attributes -> "YES".equals(attributes.get("DEFAULT")))
              .map(attributes -> attributes.get("URI").replace("\"", ""))
              .findFirst()
              .orElseThrow();
      return new MultivariantPlaylist(variantUris, videoRanges, defaultAudioUri);
    }
  }

  // What a client reads from a media playlist (RFC 8216 §4.1 and §4.3).
  @Builder
  private record MediaPlaylist(
      URI uri, String initializationUri, List<String> segmentUris, Listing listing) {

    private static final String TARGET_DURATION = "#EXT-X-TARGETDURATION:";
    private static final String PLAYLIST_TYPE = "#EXT-X-PLAYLIST-TYPE:";
    private static final String MEDIA_SEQUENCE = "#EXT-X-MEDIA-SEQUENCE:";
    private static final String DISCONTINUITY_SEQUENCE = "#EXT-X-DISCONTINUITY-SEQUENCE:";
    private static final String DISCONTINUITY = "#EXT-X-DISCONTINUITY";
    private static final String MAP_URI = "#EXT-X-MAP:URI=\"";
    private static final String EXTINF = "#EXTINF:";

    static MediaPlaylist parse(URI uri, String playlist) {
      var lines = playlist.lines().toList();
      var segments = new ArrayList<ListedSegment>();
      var segmentUris = new ArrayList<String>();
      var afterDiscontinuity = false;
      for (var index = 0; index < lines.size() - 1; index++) {
        var line = lines.get(index);
        if (line.equals(DISCONTINUITY)) {
          afterDiscontinuity = true;
        }

        if (line.startsWith(EXTINF)) {
          var seconds = Double.parseDouble(line.substring(EXTINF.length(), line.indexOf(',')));
          segments.add(new ListedSegment(seconds, afterDiscontinuity));
          segmentUris.add(lines.get(index + 1));
          afterDiscontinuity = false;
        }
      }

      // RFC 8216 §4.3.3.2 and §4.3.3.3: a playlist without the tag has the sequence number 0.
      return MediaPlaylist.builder()
          .uri(uri)
          .initializationUri(valueAfter(lines, MAP_URI).orElseThrow().replace("\"", ""))
          .segmentUris(List.copyOf(segmentUris))
          .listing(
              Listing.builder()
                  .targetDuration(
                      valueAfter(lines, TARGET_DURATION).map(Integer::parseInt).orElseThrow())
                  .playlistType(valueAfter(lines, PLAYLIST_TYPE))
                  .mediaSequence(valueAfter(lines, MEDIA_SEQUENCE).map(Integer::parseInt).orElse(0))
                  .discontinuitySequence(
                      valueAfter(lines, DISCONTINUITY_SEQUENCE).map(Integer::parseInt).orElse(0))
                  .segments(List.copyOf(segments))
                  .build())
          .build();
    }

    private static Optional<String> valueAfter(List<String> lines, String prefix) {
      return lines.stream()
          .filter(line -> line.startsWith(prefix))
          .map(line -> line.substring(prefix.length()))
          .findFirst();
    }

    // RFC 8216 §4.1: a relative URI resolves against the URI of the playlist that contains it.
    URI resolve(String listedUri) {
      return uri.resolve(listedUri);
    }
  }
}
