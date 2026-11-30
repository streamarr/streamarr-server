package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.declarationBuilderFor;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.hevcEntryBuilder;
import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.SyntheticHdrSource.CONTENT_LIGHT_LEVEL;
import static com.streamarr.server.fixtures.SyntheticHdrSource.MASTERING_DISPLAY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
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
import com.streamarr.server.fixtures.ConformanceClient;
import com.streamarr.server.fixtures.DolbyVisionConfigurationBox;
import com.streamarr.server.fixtures.Fmp4Fixture;
import com.streamarr.server.fixtures.Fmp4Fixture.SeiMessage;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.SyntheticAv1Source;
import com.streamarr.server.fixtures.SyntheticAvcSource;
import com.streamarr.server.fixtures.SyntheticBitstreams;
import com.streamarr.server.fixtures.SyntheticHdrSource;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.streaming.conformance.ProbeFacts;
import com.streamarr.server.services.streaming.local.InMemoryStreamSessionRegistry;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.remote.RemoteFfprobeService;
import com.streamarr.server.services.streaming.remote.RemoteTranscodeExecutor;
import com.streamarr.server.support.OutcomeTestSupport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntFunction;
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
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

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
  private static final String HDR10_PLUS_SIDE_DATA = "HDR Dynamic Metadata SMPTE2094-40 (HDR10+)";
  private static final String DOLBY_VISION_SIDE_DATA = "Dolby Vision Metadata";
  // ITU-T H.265 table 7-1: the parameter sets that a dvh1 entry's hvcC must hold.
  private static final int VPS_TYPE = 32;
  private static final int SPS_TYPE = 33;
  private static final int PPS_TYPE = 34;
  private static final List<Integer> PARAMETER_SET_TYPES = List.of(VPS_TYPE, SPS_TYPE, PPS_TYPE);
  // ITU-T H.265 table 7-1: the prefix and suffix SEI NAL unit types.
  private static final Set<Integer> SEI_TYPES = Set.of(39, 40);
  // Dolby Vision's NAL unit type for an RPU in H.264.
  private static final int H264_RPU_TYPE = 28;
  // RFC 6381 3.3: an avc1 codec parameter that opens with profile_idc 100, the High profile.
  private static final String H264_HIGH_CODEC_PREFIX = "avc1.64";
  // AV1 6.2.2: the OBU types.
  private static final int OBU_FRAME = 6;
  // A temporal unit that shows a frame already decoded holds only a frame header.
  private static final int OBU_FRAME_HEADER = 3;
  // libx265 writes one slice for each 128x72 picture.
  private static final int SOURCE_FRAMES =
      SyntheticHdrSource.SOURCE_SECONDS * SyntheticHdrSource.FRAME_RATE;
  private static final Duration DELIVERY_LIMIT = Duration.ofSeconds(60);

  private FakeMediaFileRepository mediaFileRepository;
  private FakeMediaFileContainerInfoRepository probeRepository;
  private ProbeOutcome.Success storedProbe;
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
    var synthetic =
        SyntheticHdrSource.hevcSourceBuilder()
            .name(copy.name())
            .compatibleBase(copy.base())
            .dolbyVisionRecord(copy.sourceRecord())
            .rpuHeader(copy.rpuHeader())
            .build();
    var source = synthetic.writtenBy(workerFixture.worker(), sourceRoot);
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

    assertStoredProbeMatchesRow(copy.row());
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
    assertThat(deliveredRpus(session, RPU_TYPE))
        .as("each delivered picture's RPU, as the source wrote it behind that picture")
        .containsExactlyElementsOf(eachPicturesOwnRpu(synthetic::rpuHexOf));
    assertEachSampleHoldsItsOwnPicture(session, synthetic);
  }

  // streamarr/streamarr-server#399 and #501: a profile 8.2 copy keeps its RPUs under the SDR base's
  // sample entry, whatever the client declares, and its playlist entry announces only the base.
  @Test
  @DisplayName(
      "Should deliver each picture's own RPU under hvc1 and announce only the SDR base when the"
          + " copied source is profile 8.2")
  void shouldDeliverEachPicturesOwnRpuUnderHvc1WhenTheCopiedSourceIsProfile82() throws Exception {
    var synthetic =
        SyntheticHdrSource.hevcSourceBuilder()
            .name("profile-8.2")
            .compatibleBase(CompatibleBase.SDR)
            .dolbyVisionRecord(Optional.of(profile8Record(2, 0)))
            .build();
    var source = synthetic.writtenBy(workerFixture.worker(), sourceRoot);
    var session = sessionFor(source, hevcEntryBuilder().build());

    assertStoredProbeMatchesRow("Profile 8.2");
    assertThat(plannedCopy(session).bitstreamRewrites()).isEmpty();
    var initialization = deliveredInitializationSegment(session);
    assertThat(Fmp4Fixture.videoSampleEntryType(initialization)).isEqualTo("hvc1");
    assertThat(Fmp4Fixture.dolbyVisionRecords(initialization))
        .as(
            "the delivered records: ADR 0013 accepts that the pinned build drops the record from"
                + " every 10-bit profile 8.2 copy")
        .isEmpty();
    var streamInf = streamInf(session);
    assertThat(attribute(streamInf, "CODECS"))
        .contains(Fmp4Fixture.hevcCodecString(initialization));
    assertThat(attribute(streamInf, "SUPPLEMENTAL-CODECS")).isEmpty();
    assertThat(attribute(streamInf, "VIDEO-RANGE")).contains("SDR");
    assertThat(deliveredSampleUnits(session))
        .as("each delivered sample's NAL units, as the source's access unit holds them")
        .hasSize(SOURCE_FRAMES)
        .containsExactlyElementsOf(synthetic.accessUnitsHex(sourceRoot));
  }

  static Stream<DolbyVisionCopy> dolbyVisionCopies() {
    return Stream.of(
        DolbyVisionCopy.builder()
            .name("profile-8.1")
            .row("Profile 8 with compatibility 6")
            .base(CompatibleBase.PQ)
            .profile(DolbyVisionProfile.PROFILE_8_1)
            // An Ultra HD Blu-ray profile 8 record names compatibility 6; an MPEG-TS muxer's
            // reserved bits read as compression 3.
            .sourceRecord(Optional.of(profile8Record(6, 3)))
            .rpuHeader(Optional.empty())
            .normalizedRecord(profile8Record(1, 0))
            .build(),
        DolbyVisionCopy.builder()
            .name("profile-8.4")
            .row("Profile 8.4")
            .base(CompatibleBase.HLG)
            .profile(DolbyVisionProfile.PROFILE_8_4)
            .sourceRecord(Optional.of(profile8Record(4, 3)))
            .rpuHeader(Optional.empty())
            .normalizedRecord(profile8Record(4, 0))
            .build(),
        // Without a record, the probe names the profile from the first RPU header and the server
        // takes the level from Dolby's table, so the copy writes the whole record.
        DolbyVisionCopy.builder()
            .name("profile-8.1-without-a-record")
            .row("Profile 8.1 without a record")
            .base(CompatibleBase.PQ)
            .profile(DolbyVisionProfile.PROFILE_8_1)
            .sourceRecord(Optional.empty())
            .rpuHeader(Optional.of(SyntheticHdrSource.RpuHeader.PROFILE_8_1))
            .normalizedRecord(profile8Record(1, 0))
            .build());
  }

  // streamarr/streamarr-server#399: a source without a record copies with Dolby Vision stripped
  // for a client that declares only the base, as one with a record does.
  @Test
  @DisplayName(
      "Should deliver no NAL unit of type 62 or 63 and no Dolby Vision record when the client"
          + " declares the base of a profile 8.1 source without a record")
  void shouldDeliverNoRpuOrRecordWhenTheClientDeclaresTheBaseOfAProfile81SourceWithoutARecord()
      throws Exception {
    var synthetic =
        SyntheticHdrSource.hevcSourceBuilder()
            .name("profile-8.1-without-a-record-stripped")
            .compatibleBase(CompatibleBase.PQ)
            .rpuHeader(Optional.of(SyntheticHdrSource.RpuHeader.PROFILE_8_1))
            .enhancementLayerUnits(true)
            .build();
    var source = synthetic.writtenBy(workerFixture.worker(), sourceRoot);
    var session = sessionFor(source, hevcEntryBuilder().compatibleBases(hdrBases()).build());

    assertStoredProbeMatchesRow("Profile 8.1 without a record");
    assertThat(plannedCopy(session).bitstreamRewrites())
        .containsExactly(BitstreamRewrite.STRIP_DOLBY_VISION);
    assertThat(Fmp4Fixture.dolbyVisionRecords(deliveredInitializationSegment(session))).isEmpty();
    assertThat(deliveredSamples(session)).hasSize(SOURCE_FRAMES);
    assertEachSampleHoldsItsOwnPicture(session, synthetic);
    assertThat(IntStream.range(0, mediaSegmentCount(session)).boxed())
        .allSatisfy(segment -> assertWithoutDolbyVisionUnits(session, segment));
  }

  // streamarr/streamarr-server#399 and ADR 0036: a dual-track profile 6 or profile 7 source plays
  // the PQ picture of its base layer track, so its copy delivers that track without a record. The
  // enhancement layer track carries the RPUs and no colour description, so a copy of the wrong
  // track would show in the range, the colr box or the samples.
  @ParameterizedTest(name = "profile {0}")
  @ValueSource(ints = {6, 7})
  @DisplayName(
      "Should deliver the base layer track without a Dolby Vision record or RPU when the client"
          + " declares the PQ base of a dual-track source")
  void
      shouldDeliverTheBaseLayerTrackWithoutARecordOrRpuWhenTheClientDeclaresThePqBaseOfADualTrackSource(
          int profile) throws Exception {
    var source = dualTrackSource(profile);
    var session = sessionFor(source, hevcEntryBuilder().compatibleBases(hdrBases()).build());

    assertStoredProbeMatchesRow(profile == 7 ? "Dual-track profile 7" : "Profile 6");
    assertThat(plannedCopy(session).bitstreamRewrites())
        .containsExactly(BitstreamRewrite.STRIP_DOLBY_VISION);
    var initialization = deliveredInitializationSegment(session);
    assertThat(Fmp4Fixture.dolbyVisionRecords(initialization)).isEmpty();
    assertThat(Fmp4Fixture.colourDescription(initialization).transfer())
        .as("the colr box's transfer characteristics, which only the base layer track names")
        .isEqualTo(transferCharacteristicsOf(VideoRange.PQ));
    assertThat(attribute(streamInf(session), "VIDEO-RANGE")).contains("PQ");
    assertThat(deliveredSamples(session)).hasSize(SOURCE_FRAMES);
    assertEachSampleHoldsItsOwnPicture(
        session, layerTrack(profile, DolbyVisionConfigurationBox.Layers.BASE_LAYER));
    assertThat(IntStream.range(0, mediaSegmentCount(session)).boxed())
        .allSatisfy(segment -> assertWithoutDolbyVisionUnits(session, segment));
  }

  // The base layer track first, as a dual-track source stores it, then the enhancement layer
  // track, each with its own record.
  private Path dualTrackSource(int profile) throws Exception {
    var worker = workerFixture.worker();
    var base =
        layerTrack(profile, DolbyVisionConfigurationBox.Layers.BASE_LAYER)
            .writtenBy(worker, sourceRoot);
    var enhancement =
        layerTrack(profile, DolbyVisionConfigurationBox.Layers.RPU_AND_ENHANCEMENT_LAYER)
            .writtenBy(worker, sourceRoot);
    var muxed =
        worker.generateMedia(
            sourceRoot.resolve("profile-%d-dual-track-muxed.mp4".formatted(profile)),
            List.of(
                "-i",
                worker.containerPath(base),
                "-i",
                worker.containerPath(enhancement),
                "-map",
                "0:v",
                "-map",
                "1:v",
                "-c",
                "copy",
                "-f",
                "mp4"));
    return Files.write(
        sourceRoot.resolve("profile-%d-dual-track.mp4".formatted(profile)),
        SyntheticBitstreams.withSampleEntryChildren(
            Files.readAllBytes(muxed),
            "hvc1",
            List.of(
                dualTrackRecord(profile, DolbyVisionConfigurationBox.Layers.BASE_LAYER).box(),
                dualTrackRecord(
                        profile, DolbyVisionConfigurationBox.Layers.RPU_AND_ENHANCEMENT_LAYER)
                    .box())));
  }

  // A base layer track carries the PQ picture and no RPU; an enhancement layer track carries the
  // RPUs and no colour description. The record of each goes into the muxed track.
  private static SyntheticHdrSource layerTrack(
      int profile, DolbyVisionConfigurationBox.Layers layers) {
    var base =
        layers.rpuPresent()
            ? SyntheticHdrSource.hevcSourceBuilder()
                .compatibleBase(CompatibleBase.NONE)
                .rpuHeader(Optional.of(SyntheticHdrSource.RpuHeader.PROFILE_8_1))
            : SyntheticHdrSource.hevcSourceBuilder().compatibleBase(CompatibleBase.PQ);
    return base.name(
            "profile-%d-%s-track"
                .formatted(profile, layers.name().toLowerCase(Locale.ROOT).replace('_', '-')))
        .build();
  }

  private static DolbyVisionConfigurationBox dualTrackRecord(
      int profile, DolbyVisionConfigurationBox.Layers layers) {
    return DolbyVisionConfigurationBox.builder()
        .profile(profile)
        .level(DOLBY_VISION_LEVEL)
        .compatibilityId(profile == 7 ? 6 : 1)
        .compression(0)
        .layers(layers)
        .build();
  }

  // streamarr/streamarr-server#399 and ADR 0013: profile 5 has no compatible base, so its copy
  // carries a dvh1 sample entry with the parameter sets and a profile 5 record, which an hev1
  // source with its parameter sets in its samples, or a source without a record, does not hold,
  // and keeps each RPU with its own picture.
  @ParameterizedTest(name = "{0}")
  @MethodSource("profile5Copies")
  @DisplayName(
      "Should deliver each picture's own RPU under dvh1 with its parameter sets and the profile 5"
          + " record that CODECS names when the client declares profile 5")
  void shouldDeliverEachPicturesOwnRpuUnderDvh1WhenTheClientDeclaresProfile5(Profile5Copy copy)
      throws Exception {
    var synthetic =
        SyntheticHdrSource.hevcSourceBuilder()
            .name(copy.name())
            .compatibleBase(CompatibleBase.NONE)
            .sampleEntry(copy.sampleEntry())
            .inBandParameterSets(copy.inBandParameterSets())
            .dolbyVisionRecord(copy.sourceRecord())
            .rpuHeader(copy.rpuHeader())
            .build();
    var source = synthetic.writtenBy(workerFixture.worker(), sourceRoot);
    assertThat(Fmp4Fixture.hvccArrays(Files.readAllBytes(source)))
        .as("the source's %s parameter set arrays", copy.sampleEntry())
        .filteredOn(array -> PARAMETER_SET_TYPES.contains(array.nalUnitType()))
        .extracting(Fmp4Fixture.HvccArray::complete)
        .containsOnly(!copy.inBandParameterSets());
    var session =
        sessionFor(
            source,
            hevcEntryBuilder()
                .compatibleBases(hdrBases())
                .dolbyVisionProfiles(
                    List.of(
                        DolbyVisionProfileCapability.builder()
                            .profile(DolbyVisionProfile.PROFILE_5)
                            .maxLevel(DOLBY_VISION_LEVEL)
                            .build()))
                .build());

    assertStoredProbeMatchesRow(copy.row());
    assertThat(plannedCopy(session).dolbyVisionOutput())
        .contains(new DolbyVisionOutput(DolbyVisionProfile.PROFILE_5, DOLBY_VISION_LEVEL));
    var initialization = deliveredInitializationSegment(session);
    assertThat(Fmp4Fixture.videoSampleEntryType(initialization)).isEqualTo("dvh1");
    // ISO/IEC 14496-15 8.4.1.1.1: a dvh1 entry, as an hvc1 entry, holds every parameter set in
    // complete arrays. The mp4 muxer writes an hev1 entry's arrays incomplete, so complete arrays
    // show the worker's own dvh1 entry rather than a renamed hev1 one. This check does not read
    // whether the samples also carry parameter sets. Each array must hold the sets of its own type
    // that libx265 wrote, which the hev1 source carries in its samples alone.
    var sourceSets = synthetic.parameterSetsHex(sourceRoot);
    assertThat(Fmp4Fixture.hvccArrays(initialization))
        .as(
            "the parameter set arrays of the dvh1 entry's hvcC, each with the source's sets of its type")
        .filteredOn(array -> PARAMETER_SET_TYPES.contains(array.nalUnitType()))
        .extracting(
            Fmp4Fixture.HvccArray::nalUnitType,
            Fmp4Fixture.HvccArray::complete,
            array ->
                array.unitsHex().stream()
                    .map(HdrStreamCopySmokeTest::withoutTrailingZeroBytes)
                    .toList())
        .containsExactlyInAnyOrderElementsOf(
            PARAMETER_SET_TYPES.stream()
                .map(
                    type ->
                        tuple(
                            type,
                            true,
                            sourceSets.stream().filter(set -> nalUnitTypeOf(set) == type).toList()))
                .toList());
    assertThat(Fmp4Fixture.dolbyVisionRecords(initialization))
        .containsExactly(
            DolbyVisionConfigurationBox.builder()
                .profile(5)
                .level(DOLBY_VISION_LEVEL)
                .compatibilityId(0)
                .compression(0)
                .build());
    assertThat(attribute(streamInf(session), "CODECS"))
        .contains("dvh1.05.%02d".formatted(DOLBY_VISION_LEVEL));
    assertThat(deliveredSamples(session))
        .as("each source frame's sample: its picture, then its RPU as the last NAL unit")
        .hasSize(SOURCE_FRAMES)
        .allSatisfy(
            types -> {
              assertThat(types).filteredOn(type -> type < FIRST_NON_PICTURE_TYPE).hasSize(1);
              assertThat(types).containsOnlyOnce(RPU_TYPE).endsWith(RPU_TYPE);
            });
    assertThat(deliveredRpus(session, RPU_TYPE))
        .as("each delivered picture's RPU, as the source wrote it behind that picture")
        .containsExactlyElementsOf(eachPicturesOwnRpu(synthetic::rpuHexOf));
    assertEachSampleHoldsItsOwnPicture(session, synthetic);
  }

  static Stream<Profile5Copy> profile5Copies() {
    return Stream.of(
        Profile5Copy.builder()
            .name("profile-5")
            .row("Profile 5")
            .sampleEntry("hvc1")
            .sourceRecord(
                Optional.of(
                    DolbyVisionConfigurationBox.builder()
                        .profile(5)
                        .level(DOLBY_VISION_LEVEL)
                        .compatibilityId(0)
                        .compression(0)
                        .build()))
            .rpuHeader(Optional.empty())
            .build(),
        Profile5Copy.builder()
            .name("hev1-profile-5-without-a-record")
            .row("hev1 profile 5 without a record")
            .sampleEntry("hev1")
            .inBandParameterSets(true)
            .sourceRecord(Optional.empty())
            .rpuHeader(Optional.of(SyntheticHdrSource.RpuHeader.PROFILE_5))
            .build());
  }

  // streamarr/streamarr-server#399 and #501: a profile 9 copy keeps its RPUs under avc1, whatever
  // the client declares, and its playlist entry announces only the SDR base.
  @Test
  @DisplayName(
      "Should deliver each picture's own RPU under avc1 and announce only the SDR base when the"
          + " copied source is profile 9")
  void shouldDeliverEachPicturesOwnRpuUnderAvc1WhenTheCopiedSourceIsProfile9() throws Exception {
    var synthetic =
        SyntheticAvcSource.avcSourceBuilder()
            .name("profile-9")
            .dolbyVisionRecord(
                DolbyVisionConfigurationBox.builder()
                    .profile(9)
                    .level(DOLBY_VISION_LEVEL)
                    .compatibilityId(2)
                    .compression(0)
                    .build())
            .build();
    var source = synthetic.writtenBy(workerFixture.worker(), sourceRoot);
    assertThat(Fmp4Fixture.avcCodecString(Files.readAllBytes(source)))
        .as("the source's avcC, whose profile_idc 100 names the High base that profile 9 takes")
        .startsWith(H264_HIGH_CODEC_PREFIX);
    var session = sessionFor(source, h264EntryBuilder().build());

    assertStoredProbeMatchesRow("Profile 9");
    assertThat(plannedCopy(session).bitstreamRewrites()).isEmpty();
    var initialization = deliveredInitializationSegment(session);
    assertThat(Fmp4Fixture.videoSampleEntryType(initialization)).isEqualTo("avc1");
    assertThat(Fmp4Fixture.avcCodecString(initialization))
        .as("the delivered avcC's profile")
        .startsWith(H264_HIGH_CODEC_PREFIX);
    var streamInf = streamInf(session);
    assertThat(attribute(streamInf, "CODECS")).contains(Fmp4Fixture.avcCodecString(initialization));
    assertThat(attribute(streamInf, "SUPPLEMENTAL-CODECS")).isEmpty();
    assertThat(attribute(streamInf, "VIDEO-RANGE")).contains("SDR");
    assertThat(deliveredSampleUnits(session))
        .as("each delivered sample's NAL units, as the source's access unit holds them")
        .hasSize(SOURCE_FRAMES)
        .containsExactlyElementsOf(synthetic.accessUnitsHex(sourceRoot));
    assertThat(deliveredRpus(session, H264_RPU_TYPE))
        .as("each delivered picture's RPU, as the source wrote it behind that picture")
        .containsExactlyElementsOf(eachPicturesOwnRpu(SyntheticAvcSource::rpuHexOf));
  }

  // streamarr/streamarr-server#399 and ADR 0013: an AV1 profile 10.1 or 10.4 copy for a client that
  // declares the profile keeps each temporal unit's RPU with its own frame.
  @ParameterizedTest(name = "{0}")
  @MethodSource("hdrBasesToToneMap")
  @DisplayName(
      "Should deliver each temporal unit's own RPU metadata OBU under av01 when the client declares"
          + " the AV1 source's profile 10")
  void shouldDeliverEachTemporalUnitsOwnRpuUnderAv01WhenTheClientDeclaresTheProfile10(
      CompatibleBase base) throws Exception {
    var profile =
        base == CompatibleBase.PQ
            ? DolbyVisionProfile.PROFILE_10_1
            : DolbyVisionProfile.PROFILE_10_4;
    var synthetic = av1Profile10SourceBuilder(av1Profile10SourceName(base), base).build();
    var source = synthetic.writtenBy(workerFixture.worker(), sourceRoot);
    var session =
        sessionFor(
            source,
            av1EntryBuilder()
                .compatibleBases(hdrBases())
                .dolbyVisionProfiles(
                    List.of(
                        DolbyVisionProfileCapability.builder()
                            .profile(profile)
                            .maxLevel(DOLBY_VISION_LEVEL)
                            .build()))
                .build());

    assertStoredProbeMatchesRow(av1RowOf(base));
    assertThat(plannedCopy(session).bitstreamRewrites())
        .containsExactly(BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD);
    assertThat(plannedCopy(session).dolbyVisionOutput())
        .contains(new DolbyVisionOutput(profile, DOLBY_VISION_LEVEL));
    var initialization = deliveredInitializationSegment(session);
    assertThat(Fmp4Fixture.videoSampleEntryType(initialization)).isEqualTo("av01");
    var records = Fmp4Fixture.dolbyVisionRecords(initialization);
    assertThat(records)
        .containsExactly(
            DolbyVisionConfigurationBox.builder()
                .profile(10)
                .level(DOLBY_VISION_LEVEL)
                .compatibilityId(compatibilityIdOf(base))
                .compression(0)
                .build());
    var streamInf = streamInf(session);
    assertThat(attribute(streamInf, "CODECS")).contains(Fmp4Fixture.av1CodecString(initialization));
    assertThat(attribute(streamInf, "SUPPLEMENTAL-CODECS"))
        .contains(supplementalCodecsOf(records.getFirst()));
    assertThat(attribute(streamInf, "VIDEO-RANGE")).contains(base.name());
    var sourceUnits = synthetic.temporalUnitObus(sourceRoot);
    assertThat(sourceUnits)
        .as("each source temporal unit's own numbered RPU, in front of its first frame")
        .map(HdrStreamCopySmokeTest::t35PayloadsInFrontOfTheFirstFrame)
        .containsExactlyElementsOf(
            IntStream.range(0, SOURCE_FRAMES)
                .mapToObj(unit -> List.of(SyntheticAv1Source.rpuPayloadOf(unit)))
                .toList());
    assertThat(deliveredObus(session))
        .as("each delivered temporal unit's OBUs, as the source's temporal unit holds them")
        .containsExactlyElementsOf(sourceUnits);
  }

  // streamarr/streamarr-server#399 and ADR 0013: an AV1 profile 10.1 or 10.4 source copies with
  // Dolby Vision stripped for a client that declares only the base: no RPU metadata OBU and no
  // record.
  @ParameterizedTest(name = "{0}")
  @MethodSource("hdrBasesToToneMap")
  @DisplayName(
      "Should deliver no Dolby Vision metadata OBU and no record when the client declares the base"
          + " of an AV1 profile 10 source but not its profile")
  void shouldDeliverNoDolbyVisionMetadataObuOrRecordWhenTheClientDeclaresOnlyTheAv1Base(
      CompatibleBase base) throws Exception {
    var synthetic = av1Profile10SourceBuilder(av1Profile10SourceName(base), base).build();
    var source = synthetic.writtenBy(workerFixture.worker(), sourceRoot);
    var session = sessionFor(source, av1EntryBuilder().compatibleBases(hdrBases()).build());

    assertStoredProbeMatchesRow(av1RowOf(base));
    assertThat(plannedCopy(session).bitstreamRewrites())
        .containsExactly(BitstreamRewrite.STRIP_DOLBY_VISION);
    var initialization = deliveredInitializationSegment(session);
    assertThat(Fmp4Fixture.videoSampleEntryType(initialization)).isEqualTo("av01");
    assertThat(Fmp4Fixture.dolbyVisionRecords(initialization)).isEmpty();
    assertThat(attribute(streamInf(session), "VIDEO-RANGE")).contains(base.name());
    assertThat(deliveredObus(session))
        .as(
            "each delivered temporal unit's OBUs, as the source's temporal unit holds them less its RPU")
        .containsExactlyElementsOf(
            synthetic.temporalUnitObus(sourceRoot).stream()
                .map(obus -> obus.stream().filter(obu -> !isT35Metadata(obu)).toList())
                .toList());
  }

  // streamarr/streamarr-server#399 and ADR 0013: an encode writes neither Dolby Vision nor
  // HDR10+, in any range and with either encoder, whatever the source carries.
  @ParameterizedTest(name = "{0}")
  @MethodSource("dolbyVisionEncodes")
  @DisplayName(
      "Should deliver no RPU, type 63 unit, HDR10+ message or Dolby Vision record under the planned"
          + " sample entry and colr when the server encodes a Dolby Vision source")
  void shouldDeliverNoDolbyVisionOrHdr10PlusWhenTheServerEncodesADolbyVisionSource(
      DolbyVisionEncode encode) throws Exception {
    var source = writtenEncodeSource(encode);
    var sourceFrames = workerFixture.worker().decodedVideoFrames(source);
    assertThat(sourceFrames)
        .as("the source's decoded frames, whose Dolby Vision metadata the encode must not keep")
        .contains("side_data_type=" + DOLBY_VISION_SIDE_DATA);
    if (encode.source().hdr10Plus()) {
      assertThat(sourceFrames)
          .as("the source's decoded frames, whose HDR10+ the encode must not keep")
          .contains("side_data_type=" + HDR10_PLUS_SIDE_DATA);
    }

    var session = sessionFor(source, encode.client(), VideoFormatConstraint.ENCODE_ONLY);

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(session.getTranscodeDecision().videoRange()).isEqualTo(encode.range());
    var delivered = firstEncodedSegment(session);
    var initialization = delivered.initialization();
    assertThat(Fmp4Fixture.videoSampleEntryType(initialization)).isEqualTo(encode.sampleEntry());
    assertThat(Fmp4Fixture.colourDescription(initialization).transfer())
        .as("the colr box's transfer characteristics")
        .isEqualTo(transferCharacteristicsOf(encode.range()));
    assertThat(Fmp4Fixture.dolbyVisionRecords(initialization)).isEmpty();
    if (encode.sampleEntry().equals("av01")) {
      var temporalUnits = Fmp4Fixture.sampleObus(initialization, delivered.playable());
      assertThat(temporalUnits)
          .as("each delivered temporal unit's OBUs")
          .isNotEmpty()
          .allSatisfy(
              obus ->
                  assertThat(obus)
                      .anyMatch(HdrStreamCopySmokeTest::isFrame)
                      .noneMatch(HdrStreamCopySmokeTest::isT35Metadata));
      assertEachSampleDecodesToAFrame(session, delivered, temporalUnits.size());
      return;
    }

    var samples = Fmp4Fixture.sampleNalUnitTypes(initialization, delivered.playable());
    assertThat(samples)
        .as("each delivered picture's NAL unit types")
        .isNotEmpty()
        .allSatisfy(
            types ->
                assertThat(types)
                    .anyMatch(type -> type < FIRST_NON_PICTURE_TYPE)
                    .doesNotContain(RPU_TYPE, ENHANCEMENT_LAYER_TYPE));
    assertEachSampleDecodesToAFrame(session, delivered, samples.size());
    assertThat(Fmp4Fixture.sampleSeiMessages(initialization, delivered.playable()))
        .as("each delivered picture's SEI messages")
        .isNotEmpty()
        .allSatisfy(
            messages -> assertThat(messages).noneMatch(HdrStreamCopySmokeTest::isHdr10Plus));
    assertThat(
            Stream.concat(
                    Fmp4Fixture.hvccSeiMessages(initialization).stream(),
                    Fmp4Fixture.hvccSuffixSeiMessages(initialization).stream())
                .flatMap(List::stream))
        .as("the messages of the delivered hvcC's prefix and suffix SEI units")
        .noneMatch(HdrStreamCopySmokeTest::isHdr10Plus);
  }

  // The HEVC sources carry RPUs, type 63 units, a record and an HDR10+ message in each picture; the
  // AV1 sources carry an RPU metadata OBU in each temporal unit and a record.
  static Stream<DolbyVisionEncode> dolbyVisionEncodes() {
    return Stream.of(
        DolbyVisionEncode.builder()
            .source(EncodeSource.HEVC_PROFILE_8_1)
            .client(hevcEntryOf(CompatibleBase.PQ))
            .range(VideoRange.PQ)
            .build(),
        DolbyVisionEncode.builder()
            .source(EncodeSource.HEVC_PROFILE_8_1)
            .client(av1EntryOf(CompatibleBase.PQ))
            .range(VideoRange.PQ)
            .build(),
        DolbyVisionEncode.builder()
            .source(EncodeSource.HEVC_PROFILE_8_4)
            .client(hevcEntryOf(CompatibleBase.HLG))
            .range(VideoRange.HLG)
            .build(),
        DolbyVisionEncode.builder()
            .source(EncodeSource.HEVC_PROFILE_8_4)
            .client(av1EntryOf(CompatibleBase.HLG))
            .range(VideoRange.HLG)
            .build(),
        DolbyVisionEncode.builder()
            .source(EncodeSource.HEVC_PROFILE_8_2)
            .client(hevcEntryOf(CompatibleBase.SDR))
            .range(VideoRange.SDR)
            .build(),
        DolbyVisionEncode.builder()
            .source(EncodeSource.HEVC_PROFILE_8_2)
            .client(av1EntryOf(CompatibleBase.SDR))
            .range(VideoRange.SDR)
            .build(),
        DolbyVisionEncode.builder()
            .source(EncodeSource.HEVC_PROFILE_5)
            .client(hevcEntryOf(CompatibleBase.PQ))
            .range(VideoRange.PQ)
            .build(),
        DolbyVisionEncode.builder()
            .source(EncodeSource.HEVC_PROFILE_5)
            .client(av1EntryOf(CompatibleBase.PQ))
            .range(VideoRange.PQ)
            .build(),
        DolbyVisionEncode.builder()
            .source(EncodeSource.AV1_PROFILE_10_1)
            .client(hevcEntryOf(CompatibleBase.PQ))
            .range(VideoRange.PQ)
            .build(),
        DolbyVisionEncode.builder()
            .source(EncodeSource.AV1_PROFILE_10_4)
            .client(hevcEntryOf(CompatibleBase.HLG))
            .range(VideoRange.HLG)
            .build(),
        DolbyVisionEncode.builder()
            .source(EncodeSource.AV1_PROFILE_10_0)
            .client(hevcEntryOf(CompatibleBase.PQ))
            .range(VideoRange.PQ)
            .build(),
        DolbyVisionEncode.builder()
            .source(EncodeSource.AV1_PROFILE_10_0)
            .client(av1EntryOf(CompatibleBase.PQ))
            .range(VideoRange.PQ)
            .build());
  }

  @Test
  @DisplayName(
      "Should deliver no NAL unit of type 62 or 63 and no Dolby Vision record from the start or"
          + " after a seek when the client declares the base but not the Dolby Vision profile")
  void shouldDeliverNoRpuEnhancementLayerUnitOrRecordWhenTheClientDeclaresOnlyTheBase()
      throws Exception {
    var synthetic =
        SyntheticHdrSource.hevcSourceBuilder()
            .name("profile-8.1-with-enhancement-layer-units")
            .compatibleBase(CompatibleBase.PQ)
            .dolbyVisionRecord(Optional.of(profile8Record(1, 0)))
            .enhancementLayerUnits(true)
            .build();
    var source = synthetic.writtenBy(workerFixture.worker(), sourceRoot);
    var session = sessionFor(source, hevcEntryBuilder().compatibleBases(hdrBases()).build());

    assertStoredProbeMatchesRow("Profile 8.1");
    assertThat(plannedCopy(session).bitstreamRewrites())
        .containsExactly(BitstreamRewrite.STRIP_DOLBY_VISION);
    var fromStart = deliveredInitializationSegment(session);
    var streamInf = streamInf(session);
    assertThat(attribute(streamInf, "CODECS")).contains(Fmp4Fixture.hevcCodecString(fromStart));
    assertThat(attribute(streamInf, "SUPPLEMENTAL-CODECS")).isEmpty();
    assertThat(attribute(streamInf, "VIDEO-RANGE")).contains("PQ");
    assertThat(Fmp4Fixture.dolbyVisionRecords(fromStart)).isEmpty();
    assertThat(deliveredSamples(session)).hasSize(SOURCE_FRAMES);
    assertEachSampleHoldsItsOwnPicture(session, synthetic);
    assertThat(IntStream.range(0, mediaSegmentCount(session)).boxed())
        .allSatisfy(segment -> assertWithoutDolbyVisionUnits(session, segment));

    var replacement = replacementInitializationSegment(session);

    assertThat(Fmp4Fixture.dolbyVisionRecords(replacement)).isEmpty();
    assertWithoutDolbyVisionUnits(session, REPLACED_SEGMENT);
  }

  // streamarr/streamarr-server#501: a record whose compatibility identifier claims a PQ base on a
  // stream that signals BT.709 disagrees with the transfer, so no client receives a copy or Dolby
  // Vision: each receives the SDR encode that interprets the signaled transfer.
  @ParameterizedTest(name = "{0}")
  @EnumSource(ConformanceClient.class)
  @DisplayName(
      "Should deliver an SDR encode without a copy or Dolby Vision when the record's compatibility"
          + " claims a PQ base but the stream signals BT.709")
  void shouldDeliverAnSdrEncodeWhenTheRecordsCompatibilityClaimsPqButTheStreamSignalsBt709(
      ConformanceClient client) throws Exception {
    var source =
        SyntheticHdrSource.hevcSourceBuilder()
            .name("profile-8-compatibility-1-on-bt709")
            .compatibleBase(CompatibleBase.SDR)
            .dolbyVisionRecord(Optional.of(profile8Record(1, 0)))
            .build()
            .writtenBy(workerFixture.worker(), sourceRoot);
    var session = sessionFor(source, client.declaration(), VideoFormatConstraint.COPY_OR_ENCODE);

    assertStoredProbeMatchesRow("Compatibility that disagrees with the transfer");
    var decision = session.getTranscodeDecision();
    assertThat(decision.transcodeMode().copiesVideo()).as("whether the server copies").isFalse();
    assertThat(decision.videoRange()).isEqualTo(VideoRange.SDR);
    assertThat(streamInfs(session))
        .as("the variants of the multivariant playlist")
        .isNotEmpty()
        .allSatisfy(
            streamInf -> {
              assertThat(attribute(streamInf, "VIDEO-RANGE")).isEmpty();
              assertThat(attribute(streamInf, "SUPPLEMENTAL-CODECS")).isEmpty();
            });
    var initialization = firstEncodedSegment(session).initialization();
    assertThat(Fmp4Fixture.colourDescription(initialization).transfer())
        .as("the colr box's transfer characteristics")
        .isEqualTo(transferCharacteristicsOf(VideoRange.SDR));
    assertThat(Fmp4Fixture.dolbyVisionRecords(initialization)).isEmpty();
  }

  // streamarr/streamarr-server#399: a copy that keeps Dolby Vision strips HDR10+ by default, and
  // keeps each RPU with its own picture.
  @Test
  @DisplayName(
      "Should deliver no HDR10+ message and each picture's RPU last in its sample when the client"
          + " declares the profile 8.1 source's Dolby Vision but not HDR10+")
  void shouldDeliverNoHdr10PlusMessageAndEachRpuWhenTheClientDeclaresTheDolbyVisionButNotHdr10Plus()
      throws Exception {
    var synthetic = profile81WithHdr10Plus().build();
    var source = synthetic.writtenBy(workerFixture.worker(), sourceRoot);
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

    assertStoredProbeMatchesRow("Profile 8.1 with HDR10+");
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
    assertThat(deliveredRpus(session, RPU_TYPE))
        .as("each delivered picture's RPU, as the source wrote it behind that picture")
        .containsExactlyElementsOf(eachPicturesOwnRpu(synthetic::rpuHexOf));
    assertEachSampleHoldsItsOwnPicture(session, synthetic);
  }

  // streamarr/streamarr-server#399: a copy that strips Dolby Vision keeps HDR10+ for a client that
  // declares HDR10+, and carries no RPU, no NAL unit of type 63 and no record.
  @Test
  @DisplayName(
      "Should deliver each picture's HDR10+ message without an RPU, a type 63 unit or a Dolby"
          + " Vision record when the client declares PQ and HDR10+ but no Dolby Vision profile")
  void shouldDeliverEachHdr10PlusMessageWithoutDolbyVisionWhenTheClientDeclaresPqAndHdr10Plus()
      throws Exception {
    var synthetic = profile81WithHdr10PlusAndEnhancementLayerUnits().build();
    var source = synthetic.writtenBy(workerFixture.worker(), sourceRoot);
    var session =
        sessionFor(source, hevcEntryBuilder().compatibleBases(hdrBases()).hdr10Plus(true).build());

    assertStoredProbeMatchesRow("Profile 8.1 with HDR10+");
    assertThat(plannedCopy(session).bitstreamRewrites())
        .containsExactly(BitstreamRewrite.STRIP_DOLBY_VISION);
    assertThat(Fmp4Fixture.dolbyVisionRecords(deliveredInitializationSegment(session))).isEmpty();
    var sourceMessages =
        synthetic.accessUnitsHex(sourceRoot).stream()
            .map(HdrStreamCopySmokeTest::hdr10PlusMessagesOf)
            .toList();
    assertThat(sourceMessages)
        .as("each source picture's HDR10+ messages, which differ from picture to picture")
        .hasSize(SOURCE_FRAMES)
        .doesNotHaveDuplicates()
        .allSatisfy(messages -> assertThat(messages).hasSize(1));
    assertThat(deliveredSeiMessages(session))
        .as("each delivered picture's HDR10+ messages, whole, as the source wrote them for it")
        .map(messages -> messages.stream().filter(HdrStreamCopySmokeTest::isHdr10Plus).toList())
        .containsExactlyElementsOf(sourceMessages);
    assertThat(deliveredSamples(session))
        .as("each delivered picture's NAL unit types")
        .allSatisfy(types -> assertThat(types).doesNotContain(RPU_TYPE, ENHANCEMENT_LAYER_TYPE));
    assertEachSampleHoldsItsOwnPicture(session, synthetic);
  }

  // streamarr/streamarr-server#399: a client that declares only the base and no HDR10+ receives the
  // copy with both stripped.
  @Test
  @DisplayName(
      "Should deliver no HDR10+ message, RPU, type 63 unit or Dolby Vision record when the client"
          + " declares PQ but neither HDR10+ nor a Dolby Vision profile")
  void shouldDeliverNoHdr10PlusMessageOrDolbyVisionWhenTheClientDeclaresOnlyPq() throws Exception {
    var synthetic = profile81WithHdr10PlusAndEnhancementLayerUnits().build();
    var source = synthetic.writtenBy(workerFixture.worker(), sourceRoot);
    var session = sessionFor(source, hevcEntryBuilder().compatibleBases(hdrBases()).build());

    assertStoredProbeMatchesRow("Profile 8.1 with HDR10+");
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
    assertEachSampleHoldsItsOwnPicture(session, synthetic);
  }

  // A copy rewrites no slice, so each delivered sample holds the VCL NAL units (ITU-T H.265 table
  // 7-1, types 0 to 31) of the source's access unit for that picture.
  private void assertEachSampleHoldsItsOwnPicture(
      StreamSession session, SyntheticHdrSource synthetic) throws IOException {
    assertThat(deliveredSampleUnits(session))
        .as("each delivered sample's slices, as the source's access unit holds them")
        .map(HdrStreamCopySmokeTest::slicesOf)
        .containsExactlyElementsOf(
            synthetic.accessUnitsHex(sourceRoot).stream()
                .map(HdrStreamCopySmokeTest::slicesOf)
                .toList());
  }

  private static List<String> slicesOf(List<String> unitsHex) {
    return unitsHex.stream().filter(unit -> nalUnitTypeOf(unit) < FIRST_NON_PICTURE_TYPE).toList();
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

  private static List<SeiMessage> hdr10PlusMessagesOf(List<String> accessUnitHex) {
    return accessUnitHex.stream()
        .filter(unit -> SEI_TYPES.contains(nalUnitTypeOf(unit)))
        .flatMap(unit -> Fmp4Fixture.seiMessagesOfUnit(unit).stream())
        .filter(HdrStreamCopySmokeTest::isHdr10Plus)
        .toList();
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
    var frames = decodedFrames(session, delivered);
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

  // ffprobe's description of each frame that the delivered segment decodes to, one pix_fmt line
  // for each frame.
  private List<String> decodedFrames(StreamSession session, EncodedSegment delivered)
      throws Exception {
    var media = sourceRoot.resolve("delivered-" + session.getSessionId() + ".mp4");
    Files.write(media, delivered.playable());
    return workerFixture.worker().decodedVideoFrames(media);
  }

  // A sample's types or OBUs can name a picture that holds nothing, so each sample must also
  // decode to a frame.
  private void assertEachSampleDecodesToAFrame(
      StreamSession session, EncodedSegment delivered, int samples) throws Exception {
    assertThat(decodedFrames(session, delivered))
        .as("the decoded frames of the delivered segment, one for each sample")
        .filteredOn(line -> line.startsWith("pix_fmt="))
        .hasSize(samples);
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
      String row,
      CompatibleBase base,
      DolbyVisionProfile profile,
      Optional<DolbyVisionConfigurationBox> sourceRecord,
      Optional<SyntheticHdrSource.RpuHeader> rpuHeader,
      DolbyVisionConfigurationBox normalizedRecord) {

    @Override
    public String toString() {
      return sourceRecord
          .map(
              box ->
                  "%s on a %s base from compatibility %d and compression %d"
                      .formatted(name, base, box.compatibilityId(), box.compression()))
          .orElse("%s on a %s base".formatted(name, base));
    }
  }

  /** A profile 5 copy case: the source's sample entry and its record or RPU header. */
  @Builder
  record Profile5Copy(
      String name,
      String row,
      String sampleEntry,
      boolean inBandParameterSets,
      Optional<DolbyVisionConfigurationBox> sourceRecord,
      Optional<SyntheticHdrSource.RpuHeader> rpuHeader) {

    @Override
    public String toString() {
      return name;
    }
  }

  /** The Dolby Vision sources that an encode case reads, and whether each carries HDR10+. */
  enum EncodeSource {
    HEVC_PROFILE_8_1(true),
    HEVC_PROFILE_8_2(true),
    HEVC_PROFILE_8_4(true),
    HEVC_PROFILE_5(false),
    AV1_PROFILE_10_0(false),
    AV1_PROFILE_10_1(false),
    AV1_PROFILE_10_4(false);

    private final boolean hdr10Plus;

    EncodeSource(boolean hdr10Plus) {
      this.hdr10Plus = hdr10Plus;
    }

    boolean hdr10Plus() {
      return hdr10Plus;
    }
  }

  /** An encode case: its source, the client's one video entry, and the planned range. */
  @Builder
  record DolbyVisionEncode(EncodeSource source, VideoCapabilityEntry client, VideoRange range) {

    String sampleEntry() {
      return client.codecFamily() == ProbedCodecFamily.AV1 ? "av01" : "hvc1";
    }

    @Override
    public String toString() {
      return "%s to %s in %s".formatted(source, client.codecFamily(), range);
    }
  }

  // A client that declares the base codec in the range, and no Dolby Vision profile.
  private static VideoCapabilityEntry hevcEntryOf(CompatibleBase base) {
    return hevcEntryBuilder().compatibleBases(basesUpTo(base)).build();
  }

  private static VideoCapabilityEntry av1EntryOf(CompatibleBase base) {
    return av1EntryBuilder().compatibleBases(basesUpTo(base)).build();
  }

  private static List<CompatibleBase> basesUpTo(CompatibleBase base) {
    return base == CompatibleBase.SDR
        ? List.of(CompatibleBase.SDR)
        : List.of(CompatibleBase.SDR, base);
  }

  // Each case writes its own files, so no case reads a source that another case's job still reads.
  private Path writtenEncodeSource(DolbyVisionEncode encode) throws Exception {
    var name = "encode-" + encode.toString().toLowerCase(Locale.ROOT).replace(' ', '-');
    return switch (encode.source()) {
      case HEVC_PROFILE_8_1 -> hevcEncodeSource(name, CompatibleBase.PQ, profile8Record(1, 0));
      case HEVC_PROFILE_8_2 -> hevcEncodeSource(name, CompatibleBase.SDR, profile8Record(2, 0));
      case HEVC_PROFILE_8_4 -> hevcEncodeSource(name, CompatibleBase.HLG, profile8Record(4, 0));
      case HEVC_PROFILE_5 ->
          SyntheticHdrSource.hevcSourceBuilder()
              .name(name)
              .compatibleBase(CompatibleBase.NONE)
              .dolbyVisionRecord(
                  Optional.of(
                      DolbyVisionConfigurationBox.builder()
                          .profile(5)
                          .level(DOLBY_VISION_LEVEL)
                          .compatibilityId(0)
                          .compression(0)
                          .build()))
              .rpuHeader(Optional.of(SyntheticHdrSource.RpuHeader.PROFILE_5))
              .decodableRpus(true)
              .build()
              .writtenBy(workerFixture.worker(), sourceRoot);
      case AV1_PROFILE_10_0 -> decodableAv1Profile10Source(name, CompatibleBase.NONE);
      case AV1_PROFILE_10_1 -> decodableAv1Profile10Source(name, CompatibleBase.PQ);
      case AV1_PROFILE_10_4 -> decodableAv1Profile10Source(name, CompatibleBase.HLG);
    };
  }

  private Path hevcEncodeSource(String name, CompatibleBase base, DolbyVisionConfigurationBox box)
      throws Exception {
    return SyntheticHdrSource.hevcSourceBuilder()
        .name(name)
        .compatibleBase(base)
        .staticHdrMetadata(base == CompatibleBase.PQ)
        .dolbyVisionRecord(Optional.of(box))
        .rpuHeader(Optional.of(SyntheticHdrSource.RpuHeader.PROFILE_8_1))
        .decodableRpus(true)
        .enhancementLayerUnits(true)
        .hdr10PlusMessages(true)
        .build()
        .writtenBy(workerFixture.worker(), sourceRoot);
  }

  private static String av1Profile10SourceName(CompatibleBase base) {
    return "av1-profile-10-" + base.name().toLowerCase(Locale.ROOT);
  }

  private Path decodableAv1Profile10Source(String name, CompatibleBase base) throws Exception {
    return av1Profile10SourceBuilder(name, base)
        .decodableRpus(true)
        .build()
        .writtenBy(workerFixture.worker(), sourceRoot);
  }

  private static SyntheticAv1Source.SyntheticAv1SourceBuilder av1Profile10SourceBuilder(
      String name, CompatibleBase base) {
    return SyntheticAv1Source.av1SourceBuilder()
        .name(name)
        .compatibleBase(base)
        .dolbyVisionRecord(
            DolbyVisionConfigurationBox.builder()
                .profile(10)
                .level(DOLBY_VISION_LEVEL)
                .compatibilityId(compatibilityIdOf(base))
                .compression(0)
                .build());
  }

  private static String av1RowOf(CompatibleBase base) {
    return base == CompatibleBase.PQ ? "Profile 10.1" : "Profile 10.4";
  }

  // Dolby's compatibility identifiers: 0 for no base, 1 for PQ and 4 for HLG.
  private static int compatibilityIdOf(CompatibleBase base) {
    return switch (base) {
      case PQ -> 1;
      case HLG -> 4;
      case NONE, SDR, UNSPECIFIED -> 0;
    };
  }

  // ITU-T H.273: BT.709 is 1, PQ 16 and HLG 18.
  private static int transferCharacteristicsOf(VideoRange range) {
    return switch (range) {
      case SDR -> 1;
      case PQ -> 16;
      case HLG -> 18;
    };
  }

  private static int nalUnitTypeOf(String unitHex) {
    return (HexFormat.fromHexDigits(unitHex, 0, 2) >> 1) & 0x3F;
  }

  // ITU-T H.265 7.4.2: a NAL unit's last byte is never 0x00. The source is muxed from libx265's
  // raw stream, whose parameter sets each precede a 4-byte start code, and FFmpeg's raw HEVC
  // demuxer keeps that start code's first zero byte, so the source's own hvcC already ends its PPS
  // with one and the copy passes it through. The comparison drops trailing zero bytes: it accepts
  // zero bytes appended to a set, but not a set that loses or changes any of its own bytes.
  private static String withoutTrailingZeroBytes(String unitHex) {
    var end = unitHex.length();
    while (end >= 2 && unitHex.startsWith("00", end - 2)) {
      end -= 2;
    }

    return unitHex.substring(0, end);
  }

  // The T.35 payloads in front of the temporal unit's first frame or frame header OBU, and a
  // marked entry for each one behind it, so a temporal unit without a frame or with an RPU behind
  // its frame reads differently from one that leads with its RPU.
  private static List<String> t35PayloadsInFrontOfTheFirstFrame(List<Fmp4Fixture.Obu> obus) {
    var firstFrame =
        IntStream.range(0, obus.size()).filter(index -> isFrame(obus.get(index))).findFirst();
    if (firstFrame.isEmpty()) {
      return List.of("a temporal unit without a frame");
    }

    var inFront =
        obus.subList(0, firstFrame.getAsInt()).stream()
            .filter(HdrStreamCopySmokeTest::isT35Metadata)
            .map(Fmp4Fixture.Obu::payloadHex);
    var behind =
        obus.subList(firstFrame.getAsInt(), obus.size()).stream()
            .filter(HdrStreamCopySmokeTest::isT35Metadata)
            .map(obu -> "behind the first frame: " + obu.payloadHex());
    return Stream.concat(inFront, behind).toList();
  }

  private static boolean isFrame(Fmp4Fixture.Obu obu) {
    return obu.type() == OBU_FRAME || obu.type() == OBU_FRAME_HEADER;
  }

  // A metadata OBU of type ITU-T T.35 with country code 0xB5, the United States, which Dolby
  // Vision's RPUs and HDR10+ messages both carry.
  private static final int T35_UNITED_STATES = 0xB5;

  private static boolean isT35Metadata(Fmp4Fixture.Obu obu) {
    return obu.t35CountryCode().equals(OptionalInt.of(T35_UNITED_STATES));
  }

  private List<List<Fmp4Fixture.Obu>> deliveredObus(StreamSession session) {
    var sessionId = session.getSessionId();
    var initialization = deliveredInitializationSegment(session);
    return IntStream.range(0, mediaSegmentCount(session))
        .boxed()
        .flatMap(
            segment ->
                Fmp4Fixture.sampleObus(
                    initialization,
                    StoredSegments.bytes(
                        segmentStore, sessionId, SegmentNames.mediaSegmentName(segment)))
                    .stream())
        .toList();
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
    return sessionFor(source, declaring(hevcEntry), constraint);
  }

  private StreamSession sessionFor(
      Path source, ClientCapabilityDeclaration declaration, VideoFormatConstraint constraint)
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
                .capabilityDeclaration(declaration)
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
  // The conformance row's hand-built source must hold the Dolby Vision facts that a probe stores
  // for the constructed media behind the row's sample checks.
  private void assertStoredProbeMatchesRow(String row) {
    assertThat(ProbeFacts.of(storedProbe.mediaProbe()))
        .as("the stored probe facts of the constructed source behind the row %s", row)
        .isEqualTo(ProbeFacts.ofRow(row));
  }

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
    storedProbe = (ProbeOutcome.Success) outcome;
    probeRepository.setDefaultOutcome(storedProbe);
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

  // Each delivered RPU whole, its NAL unit header included, so an RPU that moves to another
  // picture, repeats or changes differs from the source's RPU for that picture.
  private List<List<String>> deliveredRpus(StreamSession session, int rpuType) {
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
                    rpuType)
                    .stream())
        .toList();
  }

  private List<List<String>> deliveredSampleUnits(StreamSession session) {
    var sessionId = session.getSessionId();
    var initialization = deliveredInitializationSegment(session);
    return IntStream.range(0, mediaSegmentCount(session))
        .boxed()
        .flatMap(
            segment ->
                Fmp4Fixture.sampleNalUnitsHex(
                    initialization,
                    StoredSegments.bytes(
                        segmentStore, sessionId, SegmentNames.mediaSegmentName(segment)))
                    .stream())
        .toList();
  }

  // libx265 and libx264 write no B-frames here, so decode order is picture order and the copy
  // keeps it.
  private static List<List<String>> eachPicturesOwnRpu(IntFunction<String> rpuOfPicture) {
    var rpus =
        IntStream.range(0, SOURCE_FRAMES)
            .mapToObj(picture -> List.of(rpuOfPicture.apply(picture)))
            .toList();
    assertThat(rpus)
        .as("the source's RPUs, which differ from picture to picture")
        .doesNotHaveDuplicates();
    return rpus;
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
    var sampleEntry = delivered.profile() == 10 ? "dav1" : "dvh1";
    return "%s.%02d.%02d/%s".formatted(sampleEntry, delivered.profile(), delivered.level(), brand);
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
