package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.declarationBuilderFor;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.hevcEntryBuilder;
import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.SyntheticHdrSource.CONTENT_LIGHT_LEVEL;
import static com.streamarr.server.fixtures.SyntheticHdrSource.MASTERING_DISPLAY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.ContentLightLevel;
import com.streamarr.server.domain.streaming.DolbyVisionOutput;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.DolbyVisionProfileCapability;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.MasteringDisplayColorVolume;
import com.streamarr.server.domain.streaming.PlannedVideoOutput;
import com.streamarr.server.domain.streaming.ProbeExecutionRequest;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.ProbePriority;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.VideoCapabilityEntry;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fixtures.DolbyVisionConfigurationBox;
import com.streamarr.server.fixtures.Fmp4Fixture;
import com.streamarr.server.fixtures.Fmp4Fixture.SeiMessage;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.SyntheticHdrSource;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.streaming.local.InMemoryStreamSessionRegistry;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.remote.RemoteFfprobeService;
import com.streamarr.server.services.streaming.remote.RemoteTranscodeExecutor;
import com.streamarr.server.support.OutcomeTestSupport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Real-worker proof that an HDR copy delivers what its decision and playlist describe (ADR 0013,
 * ADR 0036). Each test probes a synthetic libx265 source through the pinned worker image, starts a
 * stream session for a client that declares HDR, and reads back the initialization and media
 * segments that the worker's copy delivered.
 */
@Tag("SmokeTest")
@DisplayName("HDR Stream Copy Smoke Tests")
class HdrStreamCopySmokeTest {

  private static final int SEGMENT_SECONDS = 6;
  private static final int REPLACED_SEGMENT = 1;
  // ITU-T H.265 D.2.28 and D.2.35.
  private static final int MASTERING_DISPLAY_PAYLOAD = 137;
  private static final int CONTENT_LIGHT_LEVEL_PAYLOAD = 144;
  private static final int FIRST_NON_PICTURE_TYPE = 32;
  private static final int RPU_TYPE = 62;
  private static final int ENHANCEMENT_LAYER_TYPE = 63;
  private static final int DOLBY_VISION_LEVEL = 1;
  // ITU-T H.265 D.2.6, and the HDR10+ message's ITU-T T.35 country code 0xB5, provider code
  // 0x003C, provider-oriented code 0x0001 and application identifier 4.
  private static final int USER_DATA_REGISTERED_ITU_T_T35 = 4;
  private static final String HDR10_PLUS_IDENTIFIER = "B5003C000104";
  // libx265 writes one slice for each 128x72 picture.
  private static final int SOURCE_FRAMES =
      SyntheticHdrSource.SOURCE_SECONDS * SyntheticHdrSource.FRAME_RATE;
  private static final Duration DELIVERY_LIMIT = Duration.ofSeconds(60);

  private FakeMediaFileRepository mediaFileRepository;
  private FakeMediaFileContainerInfoRepository probeRepository;
  private LocalSegmentStore segmentStore;
  private HlsStreamingService streamingService;
  private HlsPlaylistService playlistService;
  private SegmentDeliveryCoordinator coordinator;
  private RemoteFfprobeService probes;
  private RemoteTranscodeExecutor transcodeExecutor;
  private WorkerStreamingSmokeFixture workerFixture;
  private Path sourceRoot;
  private Path segmentFolder;
  @TempDir private Path temporaryDirectory;

  @BeforeEach
  void setUp() throws Exception {
    sourceRoot = Files.createDirectory(temporaryDirectory.resolve("media"));
    segmentFolder = Files.createDirectory(temporaryDirectory.resolve("segments"));
    segmentStore = new LocalSegmentStore(segmentFolder);
    workerFixture =
        WorkerStreamingSmokeFixture.builder()
            .sourceRoot(sourceRoot)
            .segmentStore(segmentStore)
            .build();
    workerFixture.start();
    probes =
        new RemoteFfprobeService(
            workerFixture.workerSessions(), workerFixture.sourceNamespaceId(), sourceRoot);
    transcodeExecutor =
        new RemoteTranscodeExecutor(
            workerFixture.workerSessions(), workerFixture.sourceNamespaceId(), sourceRoot);
    var properties =
        StreamingProperties.builder()
            .maxConcurrentTranscodes(3)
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
            .heldRequests(workerFixture.workerSessions().heldSegmentRequests())
            .build();
    workerFixture.creditUploadsTo(rig.lifecycle());
    coordinator = rig.coordinator();
    mediaFileRepository = new FakeMediaFileRepository();
    probeRepository = new FakeMediaFileContainerInfoRepository();
    streamingService =
        HlsStreamingService.builder()
            .meterRegistry(new SimpleMeterRegistry())
            .mediaFileRepository(mediaFileRepository)
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .playbackProbeService(playbackProbeServiceBuilder(probeRepository).build())
            .transcodeDecisionService(
                new TranscodeDecisionService(properties, new SimpleMeterRegistry()))
            .qualityLadderService(new QualityLadderService())
            .properties(properties)
            .authorityGate((_, _) -> true)
            .runtimeRegistry(sessionRegistry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(coordinator)
            .unservedSegments(rig.unservedSegments())
            .languagePreferences(noLanguagePreferences())
            .build();
    playlistService = new HlsPlaylistService(properties);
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

  @Test
  @DisplayName(
      "Should write the probed mastering display and content light level each as its own SEI"
          + " message into the hvcC when the server copies an HDR10 source")
  void shouldWriteTheProbedStaticHdrMetadataIntoTheHvccWhenTheServerCopiesAnHdr10Source()
      throws Exception {
    var session = sessionFor(hdr10Source(), hevcEntryBuilder().compatibleBases(hdrBases()).build());

    assertThat(plannedCopy(session))
        .satisfies(
            copy -> {
              assertThat(copy.masteringDisplay()).contains(MASTERING_DISPLAY);
              assertThat(copy.contentLightLevel()).contains(CONTENT_LIGHT_LEVEL);
            });
    assertThat(Fmp4Fixture.hvccSeiMessages(deliveredInitializationSegment(session)))
        .containsExactly(
            List.of(
                new SeiMessage(
                    MASTERING_DISPLAY_PAYLOAD, masteringDisplayPayload(MASTERING_DISPLAY))),
            List.of(
                new SeiMessage(
                    CONTENT_LIGHT_LEVEL_PAYLOAD, contentLightLevelPayload(CONTENT_LIGHT_LEVEL))));
  }

  // ADR 0037: every job attempt of a variant writes the same initialization segment. Each keyframe
  // carries its own number in an SEI message in its sample, so a record built from an attempt's
  // first sample would differ between attempts. An MPEG-TS source, which also keeps its parameter
  // sets in its samples, copies only once the probe stores its start time correction (ADR 0037,
  // segment list), so the source is an MP4 file.
  @Test
  @DisplayName(
      "Should deliver the same initialization segment from a replacement attempt that starts at a"
          + " later keyframe when the server copies an HDR10 source whose keyframes differ")
  void shouldDeliverTheSameInitializationSegmentFromAReplacementAttemptWhenItCopiesHdr10()
      throws Exception {
    var source =
        SyntheticHdrSource.hevcSourceBuilder()
            .name("hdr10-numbered-keyframes")
            .compatibleBase(CompatibleBase.PQ)
            .staticHdrMetadata(true)
            .numberedKeyframeMessages(true)
            .build()
            .writtenBy(workerFixture.worker(), sourceRoot);
    var session = sessionFor(source, hevcEntryBuilder().compatibleBases(hdrBases()).build());
    var fromStart = deliveredInitializationSegment(session);

    var replacement = replacementInitializationSegment(session);

    assertThat(Fmp4Fixture.hvccSeiMessages(fromStart))
        .as("the probed static HDR messages of the record")
        .hasSize(2);
    assertThat(replacement).isEqualTo(fromStart);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("dolbyVisionCopies")
  @DisplayName(
      "Should announce the normalized Dolby Vision record and the sample entry that the copy"
          + " delivers when the client declares the source's profile")
  void shouldAnnounceTheNormalizedRecordAndSampleEntryThatTheCopyDeliversWhenTheClientDeclares(
      DolbyVisionCopy copy) throws Exception {
    var source =
        SyntheticHdrSource.hevcSourceBuilder()
            .name(copy.name())
            .compatibleBase(copy.base())
            .dolbyVisionRecord(Optional.of(copy.sourceRecord()))
            .build()
            .writtenBy(workerFixture.worker(), sourceRoot);
    var session =
        sessionFor(
            source,
            hevcEntryBuilder()
                .compatibleBases(hdrBases())
                .dolbyVisionProfiles(
                    List.of(
                        DolbyVisionProfileCapability.builder()
                            .profile(copy.profile())
                            .maxLevel(DOLBY_VISION_LEVEL)
                            .build()))
                .build());

    assertThat(plannedCopy(session).bitstreamRewrites())
        .containsExactly(BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD);
    assertThat(plannedCopy(session).dolbyVisionOutput())
        .contains(new DolbyVisionOutput(copy.profile(), DOLBY_VISION_LEVEL));
    var initialization = deliveredInitializationSegment(session);
    var records = Fmp4Fixture.dolbyVisionRecords(initialization);
    assertThat(records).containsExactly(copy.normalizedRecord());
    var streamInf = streamInf(session);
    assertThat(attribute(streamInf, "CODECS"))
        .contains(Fmp4Fixture.hevcCodecString(initialization));
    assertThat(attribute(streamInf, "SUPPLEMENTAL-CODECS"))
        .contains(supplementalCodecsOf(records.getFirst()));
    assertThat(attribute(streamInf, "VIDEO-RANGE")).contains(copy.base().name());
    assertThat(deliveredSamples(session))
        .as("each source frame's sample: its picture, then its RPU as the last NAL unit")
        .hasSize(SOURCE_FRAMES)
        .allSatisfy(
            types -> {
              assertThat(types).filteredOn(type -> type < FIRST_NON_PICTURE_TYPE).hasSize(1);
              assertThat(types).containsOnlyOnce(RPU_TYPE).endsWith(RPU_TYPE);
            });
    assertThat(deliveredRpuNumbers(session))
        .as("each delivered picture's RPU, numbered by the source picture that it describes")
        .containsExactlyElementsOf(eachPicturesOwnRpuNumber());
  }

  // streamarr/streamarr-server#399 and #501: a profile 8.2 copy keeps its RPUs under the SDR base's
  // sample entry, whatever the client declares, and its playlist entry announces only the base.
  @Test
  @DisplayName(
      "Should deliver each picture's own RPU under hvc1 and announce only the SDR base when the"
          + " copied source is profile 8.2")
  void shouldDeliverEachPicturesOwnRpuUnderHvc1WhenTheCopiedSourceIsProfile82() throws Exception {
    var source =
        SyntheticHdrSource.hevcSourceBuilder()
            .name("profile-8.2")
            .compatibleBase(CompatibleBase.SDR)
            .dolbyVisionRecord(Optional.of(profile8Record(2, 0)))
            .build()
            .writtenBy(workerFixture.worker(), sourceRoot);
    var session = sessionFor(source, hevcEntryBuilder().build());

    assertThat(plannedCopy(session).bitstreamRewrites()).isEmpty();
    var initialization = deliveredInitializationSegment(session);
    assertThat(Fmp4Fixture.videoSampleEntryType(initialization)).isEqualTo("hvc1");
    var streamInf = streamInf(session);
    assertThat(attribute(streamInf, "CODECS"))
        .contains(Fmp4Fixture.hevcCodecString(initialization));
    assertThat(attribute(streamInf, "SUPPLEMENTAL-CODECS")).isEmpty();
    assertThat(attribute(streamInf, "VIDEO-RANGE")).contains("SDR");
    assertThat(deliveredRpuNumbers(session))
        .as("each delivered picture's RPU, numbered by the source picture that it describes")
        .containsExactlyElementsOf(eachPicturesOwnRpuNumber());
  }

  static Stream<DolbyVisionCopy> dolbyVisionCopies() {
    return Stream.of(
        DolbyVisionCopy.builder()
            .name("profile-8.1")
            .base(CompatibleBase.PQ)
            .profile(DolbyVisionProfile.PROFILE_8_1)
            // An Ultra HD Blu-ray profile 8 record names compatibility 6; an MPEG-TS muxer's
            // reserved bits read as compression 3.
            .sourceRecord(profile8Record(6, 3))
            .normalizedRecord(profile8Record(1, 0))
            .build(),
        DolbyVisionCopy.builder()
            .name("profile-8.4")
            .base(CompatibleBase.HLG)
            .profile(DolbyVisionProfile.PROFILE_8_4)
            .sourceRecord(profile8Record(4, 3))
            .normalizedRecord(profile8Record(4, 0))
            .build());
  }

  @Test
  @DisplayName(
      "Should deliver no NAL unit of type 62 or 63 and no Dolby Vision record from the start or"
          + " after a seek when the client declares the base but not the Dolby Vision profile")
  void shouldDeliverNoRpuEnhancementLayerUnitOrRecordWhenTheClientDeclaresOnlyTheBase()
      throws Exception {
    var source =
        SyntheticHdrSource.hevcSourceBuilder()
            .name("profile-8.1-with-enhancement-layer-units")
            .compatibleBase(CompatibleBase.PQ)
            .dolbyVisionRecord(Optional.of(profile8Record(1, 0)))
            .enhancementLayerUnits(true)
            .build()
            .writtenBy(workerFixture.worker(), sourceRoot);
    var session = sessionFor(source, hevcEntryBuilder().compatibleBases(hdrBases()).build());

    assertThat(plannedCopy(session).bitstreamRewrites())
        .containsExactly(BitstreamRewrite.STRIP_DOLBY_VISION);
    var fromStart = deliveredInitializationSegment(session);
    var streamInf = streamInf(session);
    assertThat(attribute(streamInf, "CODECS")).contains(Fmp4Fixture.hevcCodecString(fromStart));
    assertThat(attribute(streamInf, "SUPPLEMENTAL-CODECS")).isEmpty();
    assertThat(attribute(streamInf, "VIDEO-RANGE")).contains("PQ");
    assertThat(Fmp4Fixture.dolbyVisionRecords(fromStart)).isEmpty();
    assertThat(IntStream.range(0, mediaSegmentCount(session)).boxed())
        .allSatisfy(segment -> assertWithoutDolbyVisionUnits(session, segment));

    var replacement = replacementInitializationSegment(session);

    assertThat(Fmp4Fixture.dolbyVisionRecords(replacement)).isEmpty();
    assertWithoutDolbyVisionUnits(session, REPLACED_SEGMENT);
  }

  // streamarr/streamarr-server#399: a copy that keeps Dolby Vision strips HDR10+ by default, and
  // keeps each RPU with its own picture.
  @Test
  @DisplayName(
      "Should deliver no HDR10+ message and each picture's RPU last in its sample when the client"
          + " declares the profile 8.1 source's Dolby Vision but not HDR10+")
  void shouldDeliverNoHdr10PlusMessageAndEachRpuWhenTheClientDeclaresTheDolbyVisionButNotHdr10Plus()
      throws Exception {
    var source = profile81WithHdr10Plus().build().writtenBy(workerFixture.worker(), sourceRoot);
    var session =
        sessionFor(
            source,
            hevcEntryBuilder()
                .compatibleBases(hdrBases())
                .dolbyVisionProfiles(
                    List.of(
                        DolbyVisionProfileCapability.builder()
                            .profile(DolbyVisionProfile.PROFILE_8_1)
                            .maxLevel(DOLBY_VISION_LEVEL)
                            .build()))
                .build());

    assertThat(plannedCopy(session).bitstreamRewrites())
        .containsExactlyInAnyOrder(
            BitstreamRewrite.STRIP_HDR10_PLUS, BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD);
    assertThat(deliveredSeiMessages(session))
        .as("each delivered picture's SEI messages")
        .hasSize(SOURCE_FRAMES)
        .allSatisfy(
            messages -> assertThat(messages).noneMatch(HdrStreamCopySmokeTest::isHdr10Plus));
    assertThat(deliveredSamples(session))
        .as("each delivered picture's NAL unit types")
        .allSatisfy(types -> assertThat(types).containsOnlyOnce(RPU_TYPE).endsWith(RPU_TYPE));
    assertThat(deliveredRpuNumbers(session))
        .as("each delivered picture's RPU, numbered by the source picture that it describes")
        .containsExactlyElementsOf(eachPicturesOwnRpuNumber());
  }

  // streamarr/streamarr-server#399: a copy that strips Dolby Vision keeps HDR10+ for a client that
  // declares HDR10+, and carries no RPU, no NAL unit of type 63 and no record.
  @Test
  @DisplayName(
      "Should deliver each picture's HDR10+ message without an RPU, a type 63 unit or a Dolby"
          + " Vision record when the client declares PQ and HDR10+ but no Dolby Vision profile")
  void shouldDeliverEachHdr10PlusMessageWithoutDolbyVisionWhenTheClientDeclaresPqAndHdr10Plus()
      throws Exception {
    var source =
        profile81WithHdr10PlusAndEnhancementLayerUnits()
            .build()
            .writtenBy(workerFixture.worker(), sourceRoot);
    var session =
        sessionFor(source, hevcEntryBuilder().compatibleBases(hdrBases()).hdr10Plus(true).build());

    assertThat(plannedCopy(session).bitstreamRewrites())
        .containsExactly(BitstreamRewrite.STRIP_DOLBY_VISION);
    assertThat(Fmp4Fixture.dolbyVisionRecords(deliveredInitializationSegment(session))).isEmpty();
    assertThat(deliveredSeiMessages(session))
        .as("each delivered picture's SEI messages")
        .hasSize(SOURCE_FRAMES)
        .allSatisfy(
            messages ->
                assertThat(messages).filteredOn(HdrStreamCopySmokeTest::isHdr10Plus).hasSize(1));
    assertThat(deliveredSamples(session))
        .as("each delivered picture's NAL unit types")
        .allSatisfy(types -> assertThat(types).doesNotContain(RPU_TYPE, ENHANCEMENT_LAYER_TYPE));
  }

  // streamarr/streamarr-server#399: a client that declares only the base and no HDR10+ receives the
  // copy with both stripped.
  @Test
  @DisplayName(
      "Should deliver no HDR10+ message, RPU, type 63 unit or Dolby Vision record when the client"
          + " declares PQ but neither HDR10+ nor a Dolby Vision profile")
  void shouldDeliverNoHdr10PlusMessageOrDolbyVisionWhenTheClientDeclaresOnlyPq() throws Exception {
    var source =
        profile81WithHdr10PlusAndEnhancementLayerUnits()
            .build()
            .writtenBy(workerFixture.worker(), sourceRoot);
    var session = sessionFor(source, hevcEntryBuilder().compatibleBases(hdrBases()).build());

    assertThat(plannedCopy(session).bitstreamRewrites())
        .containsExactlyInAnyOrder(
            BitstreamRewrite.STRIP_DOLBY_VISION, BitstreamRewrite.STRIP_HDR10_PLUS);
    assertThat(Fmp4Fixture.dolbyVisionRecords(deliveredInitializationSegment(session))).isEmpty();
    assertThat(deliveredSeiMessages(session))
        .as("each delivered picture's SEI messages")
        .hasSize(SOURCE_FRAMES)
        .allSatisfy(
            messages -> assertThat(messages).noneMatch(HdrStreamCopySmokeTest::isHdr10Plus));
    assertThat(deliveredSamples(session))
        .as("each delivered picture's NAL unit types")
        .allSatisfy(types -> assertThat(types).doesNotContain(RPU_TYPE, ENHANCEMENT_LAYER_TYPE));
  }

  private static SyntheticHdrSource.SyntheticHdrSourceBuilder
      profile81WithHdr10PlusAndEnhancementLayerUnits() {
    return profile81WithHdr10Plus()
        .name("profile-8.1-with-hdr10-plus-and-enhancement-layer-units")
        .enhancementLayerUnits(true);
  }

  // A profile 8.1 source with a synthetic RPU and an HDR10+ message for each picture.
  private static SyntheticHdrSource.SyntheticHdrSourceBuilder profile81WithHdr10Plus() {
    return SyntheticHdrSource.hevcSourceBuilder()
        .name("profile-8.1-with-hdr10-plus")
        .compatibleBase(CompatibleBase.PQ)
        .dolbyVisionRecord(Optional.of(profile8Record(1, 0)))
        .hdr10PlusMessages(true);
  }

  private static boolean isHdr10Plus(SeiMessage message) {
    return message.payloadType() == USER_DATA_REGISTERED_ITU_T_T35
        && message.payloadHex().startsWith(HDR10_PLUS_IDENTIFIER);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("hdrBasesToToneMap")
  @DisplayName(
      "Should describe the encode as SDR in the decision, the playlist and the delivered output"
          + " when an HDR format attempt is replaced by an encode")
  void shouldDescribeTheEncodeAsSdrInTheDecisionPlaylistAndOutputWhenAnHdrCopyIsReplaced(
      CompatibleBase base) throws Exception {
    var source =
        SyntheticHdrSource.hevcSourceBuilder()
            .name("tone-mapped-" + base.name().toLowerCase(Locale.ROOT))
            .compatibleBase(base)
            .staticHdrMetadata(base == CompatibleBase.PQ)
            .build()
            .writtenBy(workerFixture.worker(), sourceRoot);
    assertThat(workerFixture.worker().decodedVideoFrames(source))
        .as("the source's own decoded frames, whose HDR the encode must not keep")
        .contains("pix_fmt=yuv420p10le", "color_transfer=" + transferOf(base))
        .containsAll(hdrSideDataOf(base));

    var session =
        sessionFor(
            source,
            hevcEntryBuilder().maxBitDepth(8).compatibleBases(hdrBases()).build(),
            VideoFormatConstraint.ENCODE_ONLY);

    var decision = session.getTranscodeDecision();
    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.videoRange()).isEqualTo(VideoRange.SDR);
    assertThat(decision.plannedVideoOutput())
        .isInstanceOfSatisfying(
            PlannedVideoOutput.Encode.class,
            encode ->
                assertThat(encode.dynamicRange().compatibleBase()).isEqualTo(CompatibleBase.SDR));
    var streamInfs = streamInfs(session);
    assertThat(streamInfs)
        .isNotEmpty()
        .allSatisfy(
            streamInf -> {
              assertThat(attribute(streamInf, "VIDEO-RANGE")).isEmpty();
              assertThat(attribute(streamInf, "SUPPLEMENTAL-CODECS")).isEmpty();
            });
    var delivered = firstEncodedSegment(session);
    assertThat(attribute(streamInfs.getFirst(), "CODECS"))
        .hasValueSatisfying(
            codecs -> assertThat(codecs).startsWith(codecStringOf(delivered.initialization())));
    var media = sourceRoot.resolve("delivered-" + session.getSessionId() + ".mp4");
    Files.write(media, delivered.playable());
    var frames = workerFixture.worker().decodedVideoFrames(media);
    assertThat(frames)
        .as("the decoded frames of the delivered segment")
        .contains("pix_fmt=yuv420p");
    assertThat(frames)
        .filteredOn(line -> line.startsWith("color_") || line.startsWith("pix_fmt="))
        .containsOnly(
            "pix_fmt=yuv420p",
            "color_space=bt709",
            "color_transfer=bt709",
            "color_primaries=bt709");
    assertThat(frames).doesNotContainAnyElementsOf(hdrSideDataOf(CompatibleBase.PQ));
  }

  // The side data that FFmpeg's decoder attaches for HDR10 static metadata; a PQ source carries
  // both, and an HLG source neither.
  private static List<String> hdrSideDataOf(CompatibleBase base) {
    if (base != CompatibleBase.PQ) {
      return List.of();
    }

    return List.of(
        "side_data_type=Mastering display metadata", "side_data_type=Content light level metadata");
  }

  static Stream<CompatibleBase> hdrBasesToToneMap() {
    return Stream.of(CompatibleBase.PQ, CompatibleBase.HLG);
  }

  // ffprobe's names for the PQ and HLG transfers (ITU-T H.273 values 16 and 18).
  private static String transferOf(CompatibleBase base) {
    return switch (base) {
      case PQ -> "smpte2084";
      case HLG -> "arib-std-b67";
      case SDR, NONE, UNSPECIFIED -> throw new AssertionError("Not an HDR base: " + base);
    };
  }

  /** The first-listed variant's initialization segment, and it followed by its first segment. */
  private record EncodedSegment(byte[] initialization, byte[] playable) {}

  // Only the first-listed variant starts, so the test waits for whichever variant delivers.
  private EncodedSegment firstEncodedSegment(StreamSession session) {
    var sessionId = session.getSessionId();
    var labels = session.getVariants().stream().map(QualityVariant::label).toList();
    var first = SegmentNames.mediaSegmentName(0);
    await("the encode's first media segment")
        .atMost(DELIVERY_LIMIT)
        .until(
            () ->
                labels.stream()
                    .anyMatch(
                        label ->
                            segmentStore.segmentExists(
                                sessionId, SegmentNames.storedSegmentName(label, first))));
    var label =
        labels.stream()
            .filter(
                candidate ->
                    segmentStore.segmentExists(
                        sessionId, SegmentNames.storedSegmentName(candidate, first)))
            .findFirst()
            .orElseThrow();
    var initialization =
        StoredSegments.bytes(
            segmentStore,
            sessionId,
            SegmentNames.storedSegmentName(label, SegmentNames.INITIALIZATION_SEGMENT_NAME));
    var playable = new ByteArrayOutputStream();
    playable.writeBytes(initialization);
    playable.writeBytes(
        StoredSegments.bytes(
            segmentStore, sessionId, SegmentNames.storedSegmentName(label, first)));
    return new EncodedSegment(initialization, playable.toByteArray());
  }

  private static String codecStringOf(byte[] initialization) {
    return switch (Fmp4Fixture.videoSampleEntryType(initialization)) {
      case "avc1", "avc3" -> Fmp4Fixture.avcCodecString(initialization);
      case "hvc1", "hev1" -> Fmp4Fixture.hevcCodecString(initialization);
      default -> throw new AssertionError("An encode writes H.264 or HEVC");
    };
  }

  /** A Dolby Vision copy case: the source's record and the record that the copy must deliver. */
  @Builder
  record DolbyVisionCopy(
      String name,
      CompatibleBase base,
      DolbyVisionProfile profile,
      DolbyVisionConfigurationBox sourceRecord,
      DolbyVisionConfigurationBox normalizedRecord) {

    @Override
    public String toString() {
      return "%s on a %s base from compatibility %d and compression %d"
          .formatted(name, base, sourceRecord.compatibilityId(), sourceRecord.compression());
    }
  }

  private static DolbyVisionConfigurationBox profile8Record(int compatibilityId, int compression) {
    return DolbyVisionConfigurationBox.builder()
        .profile(8)
        .level(DOLBY_VISION_LEVEL)
        .compatibilityId(compatibilityId)
        .compression(compression)
        .build();
  }

  private Path hdr10Source() throws Exception {
    return SyntheticHdrSource.hevcSourceBuilder()
        .name("hdr10")
        .compatibleBase(CompatibleBase.PQ)
        .staticHdrMetadata(true)
        .build()
        .writtenBy(workerFixture.worker(), sourceRoot);
  }

  private static List<CompatibleBase> hdrBases() {
    return List.of(CompatibleBase.SDR, CompatibleBase.PQ, CompatibleBase.HLG);
  }

  private StreamSession sessionFor(Path source, VideoCapabilityEntry hevcEntry) throws Exception {
    return sessionFor(source, hevcEntry, VideoFormatConstraint.COPY_OR_ENCODE);
  }

  private StreamSession sessionFor(
      Path source, VideoCapabilityEntry hevcEntry, VideoFormatConstraint constraint)
      throws Exception {
    storeProbe(source);
    var file =
        mediaFileRepository.save(
            MediaFile.builder()
                .filepathUri(FilepathCodec.encode(source))
                .filename(source.getFileName().toString())
                .status(MediaFileStatus.MATCHED)
                .size(Files.size(source))
                .build());
    return OutcomeTestSupport.accepted(
        streamingService.createSession(
            createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
                .capabilityDeclaration(declaring(hevcEntry))
                .videoFormatConstraint(constraint)
                .build()));
  }

  private static ClientCapabilityDeclaration declaring(VideoCapabilityEntry hevcEntry) {
    return declarationBuilderFor(ProbedCodecFamily.H264)
        .video(List.of(h264EntryBuilder().build(), hevcEntry))
        .build();
  }

  // An MPEG-TS source has no index, so the probe asks for a packet scan of its keyframes. The scan
  // is a new attempt, so it carries a new attempt ID, as the worker contract requires.
  private void storeProbe(Path source) {
    var requestBuilder =
        ProbeExecutionRequest.builder()
            .sourcePath(source)
            .probeVersion(ProbeVersion.CURRENT)
            .priority(ProbePriority.BACKGROUND);
    var outcome = probes.probe(requestBuilder.attemptId(UUID.randomUUID()).build());
    if (outcome instanceof ProbeOutcome.Success success
        && success.keyframes() instanceof KeyframeKnowledge.PacketScanRequired) {
      outcome = probes.scanKeyframePackets(requestBuilder.attemptId(UUID.randomUUID()).build());
    }

    assertThat(outcome).isInstanceOf(ProbeOutcome.Success.class);
    probeRepository.setDefaultOutcome((ProbeOutcome.Success) outcome);
  }

  private static PlannedVideoOutput.StreamCopy plannedCopy(StreamSession session) {
    var planned = session.getTranscodeDecision().plannedVideoOutput();
    assertThat(planned).isInstanceOf(PlannedVideoOutput.StreamCopy.class);
    return (PlannedVideoOutput.StreamCopy) planned;
  }

  // The initialization segment once the copy has delivered every media segment.
  private byte[] deliveredInitializationSegment(StreamSession session) {
    var sessionId = session.getSessionId();
    var lastSegment = SegmentNames.mediaSegmentName(mediaSegmentCount(session) - 1);
    await("the copy's last media segment, " + lastSegment)
        .atMost(DELIVERY_LIMIT)
        .until(() -> segmentStore.segmentExists(sessionId, lastSegment));
    return StoredSegments.bytes(segmentStore, sessionId, SegmentNames.INITIALIZATION_SEGMENT_NAME);
  }

  // Stops the finished attempt, drops its initialization segment and the replaced media segment,
  // and requests that segment, so a replacement attempt seeks to the keyframe that opens it.
  private byte[] replacementInitializationSegment(StreamSession session) throws Exception {
    var sessionId = session.getSessionId();
    workerFixture.worker().killProducer(session.getHandle().orElseThrow().attemptId());
    await()
        .atMost(Duration.ofSeconds(10))
        .until(() -> !transcodeExecutor.isRunning(sessionId, StreamSession.defaultVariant()));
    var sessionFolder = segmentFolder.resolve(sessionId.toString());
    Files.delete(sessionFolder.resolve(SegmentNames.INITIALIZATION_SEGMENT_NAME));
    Files.delete(sessionFolder.resolve(SegmentNames.mediaSegmentName(REPLACED_SEGMENT)));

    var delivery =
        coordinator.deliver(
            sessionId,
            StreamSession.defaultVariant(),
            SegmentNames.mediaSegmentName(REPLACED_SEGMENT));

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    await("the replacement attempt's initialization segment")
        .atMost(DELIVERY_LIMIT)
        .until(
            () -> segmentStore.segmentExists(sessionId, SegmentNames.INITIALIZATION_SEGMENT_NAME));
    return StoredSegments.bytes(segmentStore, sessionId, SegmentNames.INITIALIZATION_SEGMENT_NAME);
  }

  private void assertWithoutDolbyVisionUnits(StreamSession session, int segment) {
    assertThat(segmentSamples(session, segment))
        .as("the NAL unit types of each sample of media segment %d", segment)
        .isNotEmpty()
        .allSatisfy(
            types ->
                assertThat(types)
                    .anyMatch(type -> type < FIRST_NON_PICTURE_TYPE)
                    .doesNotContain(RPU_TYPE, ENHANCEMENT_LAYER_TYPE));
  }

  private List<List<Integer>> deliveredSamples(StreamSession session) {
    return IntStream.range(0, mediaSegmentCount(session))
        .boxed()
        .flatMap(segment -> segmentSamples(session, segment).stream())
        .toList();
  }

  // Each delivered picture's SEI messages, once the copy has delivered every media segment.
  private List<List<SeiMessage>> deliveredSeiMessages(StreamSession session) {
    var sessionId = session.getSessionId();
    var initialization = deliveredInitializationSegment(session);
    return IntStream.range(0, mediaSegmentCount(session))
        .boxed()
        .flatMap(
            segment ->
                Fmp4Fixture.sampleSeiMessages(
                    initialization,
                    StoredSegments.bytes(
                        segmentStore, sessionId, SegmentNames.mediaSegmentName(segment)))
                    .stream())
        .toList();
  }

  // SyntheticHdrSource numbers each RPU in its fifth byte with its picture's place in decode order,
  // modulo 256, so an RPU moved to another picture or repeated shows as a wrong number.
  private List<List<Integer>> deliveredRpuNumbers(StreamSession session) {
    var sessionId = session.getSessionId();
    var initialization = deliveredInitializationSegment(session);
    return IntStream.range(0, mediaSegmentCount(session))
        .boxed()
        .flatMap(
            segment ->
                Fmp4Fixture.sampleNalUnitsOfType(
                    initialization,
                    StoredSegments.bytes(
                        segmentStore, sessionId, SegmentNames.mediaSegmentName(segment)),
                    RPU_TYPE)
                    .stream())
        .map(rpus -> rpus.stream().map(rpu -> Integer.parseInt(rpu.substring(8, 10), 16)).toList())
        .toList();
  }

  // libx265 writes no B-frames here, so decode order is picture order and the copy keeps it.
  private static List<List<Integer>> eachPicturesOwnRpuNumber() {
    return IntStream.range(0, SOURCE_FRAMES).mapToObj(picture -> List.of(picture % 256)).toList();
  }

  private List<List<Integer>> segmentSamples(StreamSession session, int segment) {
    var sessionId = session.getSessionId();
    return Fmp4Fixture.sampleNalUnitTypes(
        StoredSegments.bytes(segmentStore, sessionId, SegmentNames.INITIALIZATION_SEGMENT_NAME),
        StoredSegments.bytes(segmentStore, sessionId, SegmentNames.mediaSegmentName(segment)));
  }

  private int mediaSegmentCount(StreamSession session) {
    return (int)
        playlistService
            .generateMediaPlaylist(session, StreamSession.defaultVariant(), "smoke-token")
            .lines()
            .filter(line -> line.startsWith("#EXTINF:"))
            .count();
  }

  private String streamInf(StreamSession session) {
    var streamInfs = streamInfs(session);
    assertThat(streamInfs).as("the copy's one variant").hasSize(1);
    return streamInfs.getFirst();
  }

  private List<String> streamInfs(StreamSession session) {
    return playlistService
        .generateMultivariantPlaylist(session, "smoke-token")
        .lines()
        .filter(line -> line.startsWith("#EXT-X-STREAM-INF:"))
        .toList();
  }

  private static Optional<String> attribute(String streamInf, String name) {
    var matcher = Pattern.compile("[:,]" + name + "=(\"[^\"]*\"|[^,]*)").matcher(streamInf);
    if (!matcher.find()) {
      return Optional.empty();
    }

    return Optional.of(matcher.group(1).replace("\"", ""));
  }

  // The playlist's Dolby Vision codec of the delivered record: the dvh1 sample entry, its profile
  // and level, and the brand of its compatible base, db1p for PQ and db4h for HLG (ADR 0013).
  private static String supplementalCodecsOf(DolbyVisionConfigurationBox delivered) {
    var brand =
        switch (delivered.compatibilityId()) {
          case 1 -> "db1p";
          case 4 -> "db4h";
          default -> throw new AssertionError("No brand names compatibility " + delivered);
        };
    return "dvh1.%02d.%02d/%s".formatted(delivered.profile(), delivered.level(), brand);
  }

  // ITU-T H.265 D.2.28: the green, blue and red primaries, the white point, then the maximum and
  // minimum luminances.
  private static String masteringDisplayPayload(MasteringDisplayColorVolume display) {
    var payload = ByteBuffer.allocate(24);
    for (var coordinates :
        List.of(display.green(), display.blue(), display.red(), display.whitePoint())) {
      payload.putShort((short) coordinates.x()).putShort((short) coordinates.y());
    }

    payload.putInt((int) display.maxLuminance()).putInt((int) display.minLuminance());
    return HexFormat.of().withUpperCase().formatHex(payload.array());
  }

  // ITU-T H.265 D.2.35: MaxCLL, then MaxFALL.
  private static String contentLightLevelPayload(ContentLightLevel level) {
    var payload =
        ByteBuffer.allocate(4)
            .putShort((short) level.maxContentLightLevel())
            .putShort((short) level.maxFrameAverageLightLevel());
    return HexFormat.of().withUpperCase().formatHex(payload.array());
  }
}
