package com.streamarr.server.services.streaming.decision;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.hevcEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.upToLevel;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.LearnedStreamEnd;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.CapabilityEntryDelivery;
import com.streamarr.server.domain.streaming.ChromaSubsampling;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.DolbyVisionConfiguration;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.DolbyVisionProfileCapability;
import com.streamarr.server.domain.streaming.DolbyVisionRpuPlacement;
import com.streamarr.server.domain.streaming.FieldOrder;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.FrameRateRule;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.VideoCapabilityEntry;
import com.streamarr.server.domain.streaming.VideoCapabilityEntryRefusal;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoCodecTier;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoStreamProperties;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.properties.StreamingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Transcode Decision Reason Tests")
class TranscodeDecisionReasonTest {

  private static final Set<String> EVERY_VIDEO_CODEC_FAMILY = Set.of("h264", "hevc", "av1");
  private static final KeyframeKnowledge KEYFRAMES_EVERY_TWO_SECONDS =
      ProbeFixture.keyframesEvery(Duration.ofSeconds(2), Duration.ofMinutes(10));

  private final TranscodeDecisionService service =
      new TranscodeDecisionService(
          StreamingProperties.builder().targetSegmentDuration(Duration.ofSeconds(6)).build(),
          new SimpleMeterRegistry());

  @Test
  @DisplayName(
      "Should give the codec profile as the reason when the client's entry does not accept the"
          + " source's codec profile")
  void
      shouldGiveTheCodecProfileAsTheReasonWhenTheClientsEntryDoesNotAcceptTheSourcesCodecProfile() {
    var mainOnly =
        client(
            h264EntryBuilder()
                .codecProfiles(List.of(upToLevel(VideoCodecProfile.H264_MAIN, 52)))
                .build());

    var decision = decide(Source.builder().build().probe(), mainOnly);

    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.reasons()).containsExactly(DecisionReason.VIDEO_CODEC_PROFILE_NOT_DECLARED);
  }

  @Test
  @DisplayName("Should give no reason when the client accepts a copy of the video and the audio")
  void shouldGiveNoReasonWhenTheClientAcceptsACopyOfTheVideoAndTheAudio() {
    var decision = decide(Source.builder().build().probe(), defaultDeclarationBuilder().build());

    assertThat(decision.transcodeMode().copiesVideo()).isTrue();
    assertThat(decision.reasons()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("highTierSources")
  @DisplayName(
      "Should copy a High tier source with no reason when an entry of its codec family accepts its"
          + " codec profile, level and other properties")
  void
      shouldCopyAHighTierSourceWithNoReasonWhenAnEntryOfItsCodecFamilyAcceptsItsCodecProfileLevelAndOtherProperties(
          Source.SourceBuilder source,
          VideoCodecProfile profile,
          ClientCapabilityDeclaration client) {
    var highTier =
        source
            .videoProperties(
                Optional.of(
                    VideoStreamProperties.builder()
                        .codecProfile(Optional.of(profile))
                        .codecLevel(OptionalInt.of(51))
                        .codecTier(Optional.of(VideoCodecTier.HIGH))
                        .firstFramesRead(true)
                        .build()))
            .build()
            .probe();

    var decision = decide(highTier, client);

    assertThat(decision.reasons()).isEmpty();
    assertThat(decision.transcodeMode().copiesVideo()).isTrue();
  }

  // hvc1.2.4.H153.90 and av01.0.13H.10 are each in the High tier at level 5.1.
  static Stream<Arguments> highTierSources() {
    return Stream.of(
        Arguments.of(
            Named.of(
                "an HEVC Main 10 source at level 5.1 to an HEVC entry",
                hevcMain10().codecString("hvc1.2.4.H153.90")),
            VideoCodecProfile.HEVC_MAIN_10,
            client(hevcEntryBuilder().build())),
        Arguments.of(
            Named.of(
                "an AV1 Main source at level 5.1 to an AV1 entry",
                Source.builder().codec("av1").codecString("av01.0.13H.10").bitDepth(10)),
            VideoCodecProfile.AV1_MAIN,
            client()));
  }

  @Test
  @DisplayName(
      "Should encode the video when a variable-rate stream's maximum frame rate exceeds the entry's"
          + " although its frame rate fits")
  void shouldEncodeTheVideoWhenAVariableRateStreamsMaximumFrameRateExceedsTheEntrysMaximum() {
    // The first 30 s run at 24 fps, and a later section at 60 fps.
    var source =
        Source.builder()
            .frameRateRule(VideoPlaybackFactsFixture.packetScanRule(24, new Fraction(24, 1)))
            .maximumFrameRate(new Fraction(60, 1))
            .build()
            .probe();

    var decision = decide(source, client(h264EntryBuilder().maxFrameRate(30).build()));

    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.reasons()).containsExactly(DecisionReason.VIDEO_FRAME_RATE_NOT_DECLARED);
  }

  @Test
  @DisplayName(
      "Should copy the video when a variable-rate stream's maximum frame rate is unknown and its"
          + " frame rate fits the entry")
  void shouldCopyTheVideoWhenAVariableRateStreamsMaximumFrameRateIsUnknownAndItsFrameRateFits() {
    var source =
        Source.builder()
            .frameRateRule(VideoPlaybackFactsFixture.packetScanRule(24, new Fraction(24, 1)))
            .build()
            .probe();

    var decision = decide(source, client(h264EntryBuilder().maxFrameRate(30).build()));

    assertThat(decision.transcodeMode().copiesVideo()).isTrue();
    assertThat(decision.reasons()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("refusedProperties")
  @DisplayName("Should name each property that the closest entry refuses when the video is encoded")
  void shouldNameEachPropertyThatTheClosestEntryRefusesWhenTheVideoIsEncoded(
      MediaProbe source, ClientCapabilityDeclaration client, List<DecisionReason> expected) {
    var decision = decide(source, client);

    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.reasons()).containsExactlyElementsOf(expected);
  }

  static Stream<Arguments> refusedProperties() {
    return Stream.of(
        Arguments.of(
            Named.of(
                "an HEVC source to a client that declares only H.264",
                hevcMain10().build().probe()),
            defaultDeclarationBuilder().build(),
            List.of(DecisionReason.VIDEO_CODEC_NOT_DECLARED)),
        Arguments.of(
            Named.of(
                "an H.264 source at level 4.0 to an entry up to level 3.1",
                Source.builder().build().probe()),
            client(
                h264EntryBuilder()
                    .codecProfiles(List.of(upToLevel(VideoCodecProfile.H264_HIGH, 31)))
                    .build()),
            List.of(DecisionReason.VIDEO_CODEC_LEVEL_NOT_DECLARED)),
        Arguments.of(
            Named.of("a 10-bit HEVC source to an 8-bit entry", hevcMain10().build().probe()),
            client(
                hevcEntryBuilder()
                    .maxBitDepth(8)
                    .codecProfiles(List.of(upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
                    .build()),
            List.of(DecisionReason.VIDEO_BIT_DEPTH_NOT_DECLARED)),
        Arguments.of(
            Named.of(
                "an HEVC source whose bit depth the probe did not report",
                hevcMain10().bitDepthUnreported(true).build().probe()),
            client(
                hevcEntryBuilder()
                    .codecProfiles(List.of(upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
                    .build()),
            List.of(DecisionReason.VIDEO_BIT_DEPTH_UNKNOWN)),
        Arguments.of(
            Named.of("a 1080p source to a 720p entry", Source.builder().build().probe()),
            client(h264EntryBuilder().maxWidth(1280).maxHeight(720).build()),
            List.of(DecisionReason.VIDEO_PICTURE_SIZE_NOT_DECLARED)),
        Arguments.of(
            Named.of("a 24 fps source to a 15 fps entry", Source.builder().build().probe()),
            client(h264EntryBuilder().maxFrameRate(15).build()),
            List.of(DecisionReason.VIDEO_FRAME_RATE_NOT_DECLARED)),
        Arguments.of(
            Named.of(
                "a PQ source to an SDR entry",
                hevcMain10().dynamicRange(range(CompatibleBase.PQ)).build().probe()),
            client(
                hevcEntryBuilder()
                    .codecProfiles(List.of(upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
                    .build()),
            List.of(DecisionReason.DYNAMIC_RANGE_NOT_DECLARED)),
        Arguments.of(
            Named.of(
                "an SDR source to a PQ-only entry",
                hevcMain10().dynamicRange(range(CompatibleBase.SDR)).build().probe()),
            client(
                hevcEntryBuilder()
                    .compatibleBases(List.of(CompatibleBase.PQ))
                    .codecProfiles(List.of(upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
                    .build()),
            List.of(DecisionReason.DYNAMIC_RANGE_NOT_DECLARED)),
        Arguments.of(
            Named.of(
                "a Dolby Vision 8.1 source to an SDR entry",
                hevcMain10().dynamicRange(profile81()).build().probe()),
            client(
                hevcEntryBuilder()
                    .codecProfiles(List.of(upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
                    .build()),
            List.of(
                DecisionReason.DOLBY_VISION_NOT_DECLARED,
                DecisionReason.DYNAMIC_RANGE_NOT_DECLARED)),
        Arguments.of(
            Named.of(
                "a Dolby Vision profile 5 source to a client that declares only profile 8.1",
                hevcMain10()
                    .dynamicRange(VideoPlaybackFactsFixture.dolbyVisionProfile5())
                    .build()
                    .probe()),
            everyRangeClient(),
            List.of(DecisionReason.DOLBY_VISION_NOT_DECLARED)),
        Arguments.of(
            Named.of(
                "a Dolby Vision profile 5 source whose level neither the record nor the level table"
                    + " gives, to a client that declares profile 5",
                hevcMain10().dynamicRange(profile5WithoutALevel()).build().probe()),
            client(
                hevcEntryBuilder()
                    .compatibleBases(List.of())
                    .codecProfiles(List.of(upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
                    .dolbyVisionProfiles(
                        List.of(
                            DolbyVisionProfileCapability.builder()
                                .profile(DolbyVisionProfile.PROFILE_5)
                                .maxLevel(13)
                                .build()))
                    .build()),
            List.of(DecisionReason.DOLBY_VISION_PROFILE_OR_LEVEL_UNKNOWN)),
        Arguments.of(
            Named.of(
                "a source that one entry refuses for two properties and another for one",
                Source.builder().build().probe()),
            client(
                h264EntryBuilder().maxWidth(1280).maxHeight(720).maxFrameRate(15).build(),
                h264EntryBuilder().maxFrameRate(15).build()),
            List.of(DecisionReason.VIDEO_FRAME_RATE_NOT_DECLARED)));
  }

  // #396: media info shows why the server encoded the stream, entry by entry, because ADR 0049
  // accepts an output only when one entry accepts all of it.
  @ParameterizedTest(name = "{0}")
  @MethodSource("refusalsOfEachEntry")
  @DisplayName(
      "Should list what each HLS entry of the source's codec family refuses when the video is"
          + " encoded")
  void shouldListWhatEachHlsEntryOfTheSourcesCodecFamilyRefusesWhenTheVideoIsEncoded(
      MediaProbe source,
      ClientCapabilityDeclaration client,
      List<DecisionReason> reasons,
      List<VideoCapabilityEntryRefusal> expected) {
    var decision = decide(source, client);

    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.reasons()).containsExactlyElementsOf(reasons);
    assertThat(decision.videoCapabilityEntryRefusals()).containsExactlyElementsOf(expected);
  }

  static Stream<Arguments> refusalsOfEachEntry() {
    var level31 = List.of(upToLevel(VideoCodecProfile.H264_HIGH, 31));
    return Stream.of(
        Arguments.of(
            Named.of(
                "an H.264 source at level 4.0 to two entries below it, one also below its picture",
                Source.builder().build().probe()),
            client(
                h264EntryBuilder().codecProfiles(level31).maxWidth(1280).maxHeight(720).build(),
                h264EntryBuilder().codecProfiles(level31).build()),
            List.of(DecisionReason.VIDEO_CODEC_LEVEL_NOT_DECLARED),
            List.of(
                hls(
                    0,
                    DecisionReason.VIDEO_CODEC_LEVEL_NOT_DECLARED,
                    DecisionReason.VIDEO_PICTURE_SIZE_NOT_DECLARED),
                hls(1, DecisionReason.VIDEO_CODEC_LEVEL_NOT_DECLARED))),
        Arguments.of(
            Named.of(
                "an HEVC source whose codec profile the probe could not name",
                hevcMain10()
                    .videoProperties(
                        Optional.of(
                            VideoStreamProperties.builder()
                                .codecProfile(Optional.empty())
                                .firstFramesRead(true)
                                .build()))
                    .build()
                    .probe()),
            client(
                hevcEntryBuilder()
                    .codecProfiles(List.of(upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
                    .build()),
            List.of(DecisionReason.VIDEO_CODEC_PROFILE_UNKNOWN),
            List.of(hls(0, DecisionReason.VIDEO_CODEC_PROFILE_UNKNOWN))),
        Arguments.of(
            Named.of(
                "an HEVC source to a client whose entries name only H.264 and AV1",
                hevcMain10().build().probe()),
            client(h264EntryBuilder().build()),
            List.of(DecisionReason.VIDEO_CODEC_NOT_DECLARED),
            List.of()),
        Arguments.of(
            Named.of(
                "Dolby Vision whose RPUs start their samples, which the entry accepts",
                hevcMain10().dynamicRange(rpusStartingTheirSamples()).build().probe()),
            everyRangeClient(),
            List.of(DecisionReason.DOLBY_VISION_RPU_STARTS_SAMPLE),
            List.of(hls(0))),
        Arguments.of(
            Named.of(
                "Dolby Vision whose RPUs start their samples, to a client without an HEVC entry",
                hevcMain10().dynamicRange(rpusStartingTheirSamples()).build().probe()),
            client(h264EntryBuilder().build()),
            List.of(
                DecisionReason.DOLBY_VISION_RPU_STARTS_SAMPLE,
                DecisionReason.VIDEO_CODEC_NOT_DECLARED),
            List.of()),
        Arguments.of(
            Named.of(
                "a 10-bit HEVC source beside an entry for direct play only",
                hevcMain10().build().probe()),
            client(
                hevcEntryBuilder()
                    .hls(false)
                    .codecProfiles(List.of(upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
                    .build(),
                hevcEntryBuilder()
                    .maxBitDepth(8)
                    .codecProfiles(List.of(upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
                    .build()),
            List.of(DecisionReason.VIDEO_BIT_DEPTH_NOT_DECLARED),
            List.of(hls(1, DecisionReason.VIDEO_BIT_DEPTH_NOT_DECLARED))));
  }

  // The best copy keeps Dolby Vision, so each entry's list says why the copy that plays strips it.
  @Test
  @DisplayName(
      "Should list what each HLS entry refuses of the Dolby Vision copy when the decision strips"
          + " the Dolby Vision")
  void shouldListWhatEachHlsEntryRefusesOfTheDolbyVisionCopyWhenTheDecisionStripsTheDolbyVision() {
    var source = hevcMain10().dynamicRange(profile81()).build().probe();
    var pqClient =
        client(
            hevcEntryBuilder()
                .compatibleBases(List.of(CompatibleBase.SDR, CompatibleBase.PQ))
                .codecProfiles(List.of(upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
                .build());

    var decision = decide(source, pqClient);

    assertThat(decision.videoBitstreamRewrites())
        .containsExactly(BitstreamRewrite.STRIP_DOLBY_VISION);
    assertThat(decision.videoCapabilityEntryRefusals())
        .containsExactly(hls(0, DecisionReason.DOLBY_VISION_NOT_DECLARED));
  }

  // #396: after direct play was refused, each entry of the source's codec family says what it
  // refused of direct play, an entry for direct play only included, before the HLS copy's entries.
  @Test
  @DisplayName(
      "Should list what each entry refused of direct play before the HLS entries when the file"
          + " plays over HLS because direct play was refused")
  void shouldListWhatEachEntryRefusedOfDirectPlayBeforeTheHlsEntriesWhenDirectPlayWasRefused() {
    var matroska = Source.builder().containerFormat("matroska,webm").build().probe();
    var client =
        client(
            h264EntryBuilder()
                .hls(false)
                .maxWidth(1280)
                .maxHeight(720)
                .directPlayContainers(List.of(SourceContainer.MATROSKA))
                .build(),
            h264EntryBuilder().build());
    var request =
        request(matroska, client)
            .directPlayRefusals(List.of(DecisionReason.DIRECT_PLAY_VIDEO_NOT_DECLARED))
            .build();

    var decision = decide(request);

    assertThat(decision.transcodeMode().copiesVideo()).isTrue();
    assertThat(decision.videoCapabilityEntryRefusals())
        .containsExactly(
            directPlay(0, DecisionReason.VIDEO_PICTURE_SIZE_NOT_DECLARED),
            directPlay(1, DecisionReason.DIRECT_PLAY_CONTAINER_NOT_DECLARED),
            hls(1));
  }

  @Test
  @DisplayName("Should list no direct-play refusal when the format attempt never tried direct play")
  void shouldListNoDirectPlayRefusalWhenTheFormatAttemptNeverTriedDirectPlay() {
    var matroska = Source.builder().containerFormat("matroska,webm").build().probe();

    var decision = decide(matroska, client(h264EntryBuilder().build()));

    assertThat(decision.videoCapabilityEntryRefusals()).containsExactly(hls(0));
  }

  private static VideoCapabilityEntryRefusal hls(int entryPosition, DecisionReason... reasons) {
    return new VideoCapabilityEntryRefusal(
        CapabilityEntryDelivery.HLS, entryPosition, List.of(reasons));
  }

  private static VideoCapabilityEntryRefusal directPlay(
      int entryPosition, DecisionReason... reasons) {
    return new VideoCapabilityEntryRefusal(
        CapabilityEntryDelivery.DIRECT_PLAY, entryPosition, List.of(reasons));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("copiesWithoutPartOfTheSource")
  @DisplayName(
      "Should name the dynamic-range information that the client does not declare when the copy"
          + " strips it")
  void shouldNameTheDynamicRangeInformationThatTheClientDoesNotDeclareWhenTheCopyStripsIt(
      VideoDynamicRange range, DecisionReason expected) {
    var source = hevcMain10().dynamicRange(range).build().probe();
    var pqClient =
        client(
            hevcEntryBuilder()
                .compatibleBases(List.of(CompatibleBase.SDR, CompatibleBase.PQ))
                .codecProfiles(List.of(upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
                .build());

    var decision = decide(source, pqClient);

    assertThat(decision.transcodeMode().copiesVideo()).isTrue();
    assertThat(decision.reasons()).containsExactly(expected);
  }

  static Stream<Arguments> copiesWithoutPartOfTheSource() {
    return Stream.of(
        Arguments.of(
            Named.of("Dolby Vision 8.1", profile81()), DecisionReason.DOLBY_VISION_NOT_DECLARED),
        Arguments.of(
            Named.of(
                "HDR10+",
                new VideoDynamicRange(
                    CompatibleBase.PQ, Presence.PRESENT, new DolbyVision.Absent())),
            DecisionReason.HDR10_PLUS_NOT_DECLARED));
  }

  @Test
  @DisplayName(
      "Should name only what the accepting entry refused when a later copy plan strips Dolby Vision")
  void shouldNameOnlyWhatTheAcceptingEntryRefusedWhenALaterCopyPlanStripsDolbyVision() {
    var source = hevcMain10().dynamicRange(profile81()).build().probe();
    var pqBases = List.of(CompatibleBase.SDR, CompatibleBase.PQ);
    var smallDolbyVision =
        hevcEntryBuilder()
            .maxWidth(1280)
            .maxHeight(720)
            .compatibleBases(pqBases)
            .codecProfiles(List.of(upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
            .dolbyVisionProfiles(List.of(profile81Capability()))
            .build();
    var fullSizePq =
        hevcEntryBuilder()
            .compatibleBases(pqBases)
            .codecProfiles(List.of(upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
            .build();

    var decision = decide(source, client(smallDolbyVision, fullSizePq));

    assertThat(decision.transcodeMode().copiesVideo()).isTrue();
    assertThat(decision.reasons()).containsExactly(DecisionReason.DOLBY_VISION_NOT_DECLARED);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("encodeOnlyDecisions")
  @DisplayName(
      "Should name why the copy was refused, and count no refusal, when the decision may only encode")
  void shouldNameWhyTheCopyWasRefusedAndCountNoRefusalWhenTheDecisionMayOnlyEncode(
      MediaProbe source, List<DecisionReason> expected) {
    var meters = new SimpleMeterRegistry();
    var encodeOnly =
        new TranscodeDecisionService(
                StreamingProperties.builder().targetSegmentDuration(Duration.ofSeconds(6)).build(),
                meters)
            .decide(
                request(source, defaultDeclarationBuilder().build())
                    .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY)
                    .build())
            .orElseThrow();

    assertThat(encodeOnly.transcodeMode().copiesVideo()).isFalse();
    assertThat(encodeOnly.reasons()).containsExactlyElementsOf(expected);
    assertThat(meters.find("streamarr.streaming.stream_copy_refusals").counter()).isNull();
  }

  static Stream<Arguments> encodeOnlyDecisions() {
    return Stream.of(
        Arguments.of(Named.of("a copyable source", Source.builder().build().probe()), List.of()),
        Arguments.of(
            Named.of("an HEVC source to an H.264 client", hevcMain10().build().probe()),
            List.of(DecisionReason.VIDEO_CODEC_NOT_DECLARED)),
        Arguments.of(
            Named.of(
                "a source whose keyframes open no segment",
                Source.builder().keyframes(ProbeFixture.keyframesBeforeTheStart()).build().probe()),
            List.of(DecisionReason.KEYFRAMES_TOO_SPARSE)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sourcesThatTheCopyRulesRefuse")
  @DisplayName("Should name the source property that rules out a copy when the video is encoded")
  void shouldNameTheSourcePropertyThatRulesOutACopyWhenTheVideoIsEncoded(
      MediaProbe source, DecisionReason expected) {
    var decision = decide(source, everyRangeClient());

    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.reasons()).containsExactly(expected);
  }

  static Stream<Arguments> sourcesThatTheCopyRulesRefuse() {
    return Stream.of(
        Arguments.of(
            Named.of(
                "an interlaced source",
                Source.builder()
                    .frameRateRule(
                        VideoPlaybackFactsFixture.interlacedRateRule(
                            new Fraction(25, 1), FieldOrder.TT))
                    .build()
                    .probe()),
            DecisionReason.SOURCE_INTERLACED),
        Arguments.of(
            Named.of(
                "Dolby Vision whose RPUs start their samples",
                hevcMain10().dynamicRange(rpusStartingTheirSamples()).build().probe()),
            DecisionReason.DOLBY_VISION_RPU_STARTS_SAMPLE),
        Arguments.of(
            Named.of(
                "a PQ source that probe version 4 described",
                hevcMain10()
                    .videoProperties(Optional.empty())
                    .dynamicRange(range(CompatibleBase.PQ))
                    .build()
                    .probe()),
            DecisionReason.VIDEO_PROPERTIES_NOT_PROBED),
        Arguments.of(
            Named.of("a 10-bit H.264 source", Source.builder().bitDepth(10).build().probe()),
            DecisionReason.H264_NOT_8_BIT_4_2_0),
        Arguments.of(
            Named.of(
                "an HEVC source whose codec string the probe did not report",
                hevcMain10().codecStringUnreported(true).build().probe()),
            DecisionReason.VIDEO_CODEC_STRING_UNKNOWN),
        Arguments.of(
            Named.of(
                "a source whose codec name the probe did not report",
                Source.builder().codecNameUnreported(true).build().probe()),
            DecisionReason.VIDEO_CODEC_UNKNOWN),
        Arguments.of(
            Named.of(
                "an H.264 source whose bit depth the probe did not report",
                Source.builder().bitDepthUnreported(true).build().probe()),
            DecisionReason.VIDEO_BIT_DEPTH_UNKNOWN),
        Arguments.of(
            Named.of(
                "an H.264 source whose chroma subsampling the probe did not report",
                Source.builder().chromaSubsampling(Optional.empty()).build().probe()),
            DecisionReason.VIDEO_CHROMA_SUBSAMPLING_UNKNOWN),
        Arguments.of(
            Named.of(
                "a 4:2:2 H.264 source",
                Source.builder()
                    .chromaSubsampling(Optional.of(ChromaSubsampling.CHROMA_422))
                    .build()
                    .probe()),
            DecisionReason.H264_NOT_8_BIT_4_2_0),
        Arguments.of(
            Named.of(
                "an HEVC source under the hev1 sample entry",
                hevcMain10().codecString("hev1.2.4.L120.90").build().probe()),
            DecisionReason.SAMPLE_ENTRY_NOT_COPYABLE),
        Arguments.of(
            Named.of(
                "a source whose codec profile the probe could not name",
                hevcMain10()
                    .videoProperties(
                        Optional.of(
                            VideoStreamProperties.builder()
                                .codecProfile(Optional.empty())
                                .firstFramesRead(true)
                                .build()))
                    .build()
                    .probe()),
            DecisionReason.VIDEO_CODEC_PROFILE_UNKNOWN),
        Arguments.of(
            Named.of(
                "a source whose keyframes the probe did not report",
                Source.builder().keyframes(new KeyframeKnowledge.NotReported()).build().probe()),
            DecisionReason.KEYFRAMES_UNKNOWN),
        Arguments.of(
            Named.of(
                "a source whose keyframes open no segment",
                Source.builder().keyframes(ProbeFixture.keyframesBeforeTheStart()).build().probe()),
            DecisionReason.KEYFRAMES_TOO_SPARSE));
  }

  @Test
  @DisplayName(
      "Should name the viewer's picture limit when a fixed quality is smaller than the source")
  void shouldNameTheViewersPictureLimitWhenAFixedQualityIsSmallerThanTheSource() {
    var decision =
        decide(
            request(Source.builder().build().probe(), defaultDeclarationBuilder().build())
                .viewerLimits(
                    ViewerLimits.of(
                        StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build()))
                .build());

    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.reasons()).containsExactly(DecisionReason.PICTURE_ABOVE_VIEWER_LIMIT);
  }

  @Test
  @DisplayName(
      "Should name the viewer's bitrate limit when no audio step brings a copy within the maximum")
  void shouldNameTheViewersBitrateLimitWhenNoAudioStepBringsACopyWithinTheMaximum() {
    var decision =
        decide(
            request(Source.builder().build().probe(), defaultDeclarationBuilder().build())
                .viewerLimits(ViewerLimits.builder().maxBitrate(OptionalLong.of(1_000_000)).build())
                .build());

    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.reasons()).containsExactly(DecisionReason.BITRATE_ABOVE_VIEWER_LIMIT);
  }

  @Test
  @DisplayName(
      "Should name both viewer limits when a fixed quality and the maximum bitrate both refuse a"
          + " copy")
  void shouldNameBothViewerLimitsWhenAFixedQualityAndTheMaximumBitrateBothRefuseACopy() {
    var limits =
        ViewerLimits.builder()
            .quality(VideoQuality.HIGH_720P)
            .maxBitrate(OptionalLong.of(1_000_000))
            .build();
    var decision =
        decide(
            request(Source.builder().build().probe(), defaultDeclarationBuilder().build())
                .viewerLimits(limits)
                .build());

    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.reasons())
        .containsExactly(
            DecisionReason.PICTURE_ABOVE_VIEWER_LIMIT, DecisionReason.BITRATE_ABOVE_VIEWER_LIMIT);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("dolbyVisionThatTheProbeLeavesUnknown")
  @DisplayName(
      "Should name the unknown Dolby Vision when a copy strips it for a client that declares it")
  void shouldNameTheUnknownDolbyVisionWhenACopyStripsItForAClientThatDeclaresIt(
      VideoDynamicRange range) {
    var decision = decide(hevcMain10().dynamicRange(range).build().probe(), everyRangeClient());

    assertThat(decision.transcodeMode().copiesVideo()).isTrue();
    assertThat(decision.videoBitstreamRewrites()).contains(BitstreamRewrite.STRIP_DOLBY_VISION);
    assertThat(decision.reasons())
        .containsExactly(DecisionReason.DOLBY_VISION_PROFILE_OR_LEVEL_UNKNOWN);
  }

  static Stream<Named<VideoDynamicRange>> dolbyVisionThatTheProbeLeavesUnknown() {
    var withoutLevel =
        DolbyVisionConfiguration.builder()
            .profile(OptionalInt.of(8))
            .baseLayerCompatibilityId(OptionalInt.of(1))
            .baseLayer(true)
            .rpu(true)
            .build();
    return Stream.of(
        Named.of(
            "profile 8.1 whose level neither the record nor the level table gives",
            new VideoDynamicRange(
                CompatibleBase.PQ,
                Presence.ABSENT,
                new DolbyVision.Present(Optional.of(withoutLevel), Presence.PRESENT))),
        Named.of(
            "Dolby Vision whose profile neither a record nor an RPU header names",
            new VideoDynamicRange(
                CompatibleBase.PQ,
                Presence.ABSENT,
                new DolbyVision.Present(Optional.empty(), Presence.UNSPECIFIED))));
  }

  @Test
  @DisplayName("Should name the undeclared codec beside the picture limit when both refuse a copy")
  void shouldNameTheUndeclaredCodecBesideThePictureLimitWhenBothRefuseACopy() {
    var decision =
        decide(
            request(hevcMain10().build().probe(), defaultDeclarationBuilder().build())
                .viewerLimits(
                    ViewerLimits.of(
                        StreamingOptions.builder().quality(VideoQuality.HIGH_720P).build()))
                .build());

    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.reasons())
        .containsExactly(
            DecisionReason.VIDEO_CODEC_NOT_DECLARED, DecisionReason.PICTURE_ABOVE_VIEWER_LIMIT);
  }

  @Test
  @DisplayName(
      "Should name the HDR10+ that a Dolby Vision copy strips when the client declares both")
  void shouldNameTheHdr10PlusThatADolbyVisionCopyStripsWhenTheClientDeclaresBoth() {
    var dolbyVision = profile81();
    var withHdr10Plus =
        new VideoDynamicRange(
            dolbyVision.compatibleBase(), Presence.PRESENT, dolbyVision.dolbyVision());
    var source = hevcMain10().dynamicRange(withHdr10Plus).build().probe();

    var decision = decide(source, everyRangeClient());

    assertThat(decision.transcodeMode().copiesVideo()).isTrue();
    assertThat(decision.videoBitstreamRewrites()).contains(BitstreamRewrite.STRIP_HDR10_PLUS);
    assertThat(decision.reasons())
        .containsExactly(DecisionReason.HDR10_PLUS_STRIPPED_BESIDE_DOLBY_VISION);
  }

  @Test
  @DisplayName("Should name the missing worker when no connected worker delivers the copy")
  void shouldNameTheMissingWorkerWhenNoConnectedWorkerDeliversTheCopy() {
    var source = hevcMain10().dynamicRange(profile81()).build().probe();
    var dolbyVisionClient = everyRangeClient();

    var decision =
        decide(
            request(source, dolbyVisionClient)
                .videoCopySupport(
                    List.of(
                        WorkerVideoCopySupport.builder()
                            .plannedOutput(false)
                            .bitstreamRewrites(Set.of())
                            .build()))
                .build());

    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.reasons()).containsExactly(DecisionReason.NO_WORKER_DELIVERS_COPY);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("encodedAudio")
  @DisplayName("Should name why the audio is encoded beside a copy of the video")
  void shouldNameWhyTheAudioIsEncodedBesideACopyOfTheVideo(
      MediaProbe source, ClientCapabilityDeclaration client, DecisionReason expected) {
    var decision = decide(source, client);

    assertThat(decision.transcodeMode().copiesVideo()).isTrue();
    assertThat(decision.reasons()).containsExactly(expected);
  }

  static Stream<Arguments> encodedAudio() {
    return Stream.of(
        Arguments.of(
            Named.of(
                "FLAC to a client that declares only AAC",
                Source.builder().audioCodec("flac").build().probe()),
            defaultDeclarationBuilder().build(),
            DecisionReason.AUDIO_CODEC_NOT_DECLARED),
        Arguments.of(
            Named.of(
                "5.1 AC-3 to a stereo AC-3 entry",
                Source.builder().audioCodec("ac3").audioChannels(6).build().probe()),
            defaultDeclarationBuilder()
                .audio(
                    List.of(
                        audioEntryBuilder(AudioCodec.AC3).build(),
                        audioEntryBuilder(AudioCodec.AAC).build()))
                .build(),
            DecisionReason.AUDIO_CHANNELS_NOT_DECLARED),
        Arguments.of(
            Named.of("AAC Main", Source.builder().audioCodecString("mp4a.40.1").build().probe()),
            defaultDeclarationBuilder().build(),
            DecisionReason.AUDIO_SOURCE_NOT_COPYABLE),
        Arguments.of(
            Named.of(
                "AAC whose probe stored no codec string",
                Source.builder().audioCodecStringUnreported(true).build().probe()),
            defaultDeclarationBuilder().build(),
            DecisionReason.AUDIO_CODEC_STRING_UNKNOWN));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("audioChannelCountsNotKnown")
  @DisplayName(
      "Should name an unknown channel count when the probe reports none and the entry accepts one"
          + " channel")
  void shouldNameAnUnknownChannelCountWhenTheProbeReportsNoneAndTheEntryAcceptsOneChannel(
      MediaProbe source) {
    var monoClient =
        defaultDeclarationBuilder()
            .audio(List.of(audioEntryBuilder(AudioCodec.AAC).maxChannels(1).build()))
            .build();

    var decision = decide(source, monoClient);

    assertThat(decision.audioDecision().mode()).isEqualTo(AudioMode.TRANSCODE);
    assertThat(decision.reasons()).containsExactly(DecisionReason.AUDIO_CHANNELS_UNKNOWN);
  }

  static Stream<Named<MediaProbe>> audioChannelCountsNotKnown() {
    return Stream.of(
        Named.of(
            "no channel count", Source.builder().audioChannelsUnreported(true).build().probe()),
        Named.of("a channel count of zero", Source.builder().audioChannels(0).build().probe()));
  }

  @Test
  @DisplayName(
      "Should name the viewer's bitrate limit for the audio when a lower audio step brings the copy"
          + " within the maximum")
  void
      shouldNameTheViewersBitrateLimitForTheAudioWhenALowerAudioStepBringsTheCopyWithinTheMaximum() {
    var source =
        Source.builder()
            .audioCodec("ac3")
            .audioChannels(6)
            .audioBitrate(640_000)
            .videoBitrate(4_000_000L)
            .build()
            .probe();
    var client =
        defaultDeclarationBuilder()
            .audio(
                List.of(
                    audioEntryBuilder(AudioCodec.AC3).maxChannels(6).build(),
                    audioEntryBuilder(AudioCodec.AAC).build()))
            .build();

    var decision =
        decide(
            request(source, client)
                .viewerLimits(ViewerLimits.builder().maxBitrate(OptionalLong.of(4_500_000)).build())
                .build());

    assertThat(decision.transcodeMode().copiesVideo()).isTrue();
    assertThat(decision.reasons()).containsExactly(DecisionReason.AUDIO_LOWERED_FOR_BITRATE_LIMIT);
  }

  @Test
  @DisplayName("Should name the lower audio step when an encode's ladder takes one")
  void shouldNameTheLowerAudioStepWhenAnEncodesLadderTakesOne() {
    var decision =
        decide(
            Source.builder().audioCodec("flac").build().probe(),
            defaultDeclarationBuilder().build());
    var lowerStep = decision.audioDecision().toBuilder().bitrate(64_000).build();

    var stepped = decision.withAudioDecision(lowerStep);

    assertThat(stepped.reasons())
        .containsExactly(
            DecisionReason.AUDIO_CODEC_NOT_DECLARED,
            DecisionReason.AUDIO_LOWERED_FOR_BITRATE_LIMIT);
    assertThat(decision.withAudioDecision(decision.audioDecision()).reasons())
        .containsExactly(DecisionReason.AUDIO_CODEC_NOT_DECLARED);
  }

  @Test
  @DisplayName(
      "Should name the direct-play refusals before the copy's reasons when the file plays over HLS")
  void shouldNameTheDirectPlayRefusalsBeforeTheCopysReasonsWhenTheFilePlaysOverHls() {
    var source = Source.builder().audioCodec("flac").build().probe();
    var request =
        request(source, defaultDeclarationBuilder().build())
            .directPlayRefusals(List.of(DecisionReason.DIRECT_PLAY_CONTAINER_NOT_DECLARED))
            .build();

    var decision = decide(request);

    assertThat(decision.transcodeMode().copiesVideo()).isTrue();
    assertThat(decision.reasons())
        .containsExactly(
            DecisionReason.DIRECT_PLAY_CONTAINER_NOT_DECLARED,
            DecisionReason.AUDIO_CODEC_NOT_DECLARED);
  }

  @Test
  @DisplayName(
      "Should name the upload budget after the direct-play refusals and before the audio's reason"
          + " when an encode takes the place of a copy over the budget")
  void shouldNameTheUploadBudgetBetweenTheDirectPlayRefusalsAndTheAudiosReason() {
    var source = Source.builder().audioCodec("flac").build().probe();
    var request =
        request(source, defaultDeclarationBuilder().build())
            .directPlayRefusals(List.of(DecisionReason.DIRECT_PLAY_CONTAINER_NOT_DECLARED))
            .copyRefusal(Optional.of(DecisionReason.BITRATE_ABOVE_UPLOAD_BUDGET))
            .build();

    var decision = decide(request);

    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.reasons())
        .containsExactly(
            DecisionReason.DIRECT_PLAY_CONTAINER_NOT_DECLARED,
            DecisionReason.BITRATE_ABOVE_UPLOAD_BUDGET,
            DecisionReason.AUDIO_CODEC_NOT_DECLARED);
  }

  @Test
  @DisplayName("Should name a reason once when direct play and the copy both refuse for it")
  void shouldNameAReasonOnceWhenDirectPlayAndTheCopyBothRefuseForIt() {
    var interlaced =
        Source.builder()
            .frameRateRule(
                VideoPlaybackFactsFixture.interlacedRateRule(new Fraction(25, 1), FieldOrder.TT))
            .build()
            .probe();
    var request =
        request(interlaced, everyRangeClient())
            .directPlayRefusals(
                List.of(
                    DecisionReason.SOURCE_INTERLACED,
                    DecisionReason.DIRECT_PLAY_CONTAINER_NOT_DECLARED))
            .build();

    var decision = decide(request);

    assertThat(decision.transcodeMode().copiesVideo()).isFalse();
    assertThat(decision.reasons())
        .containsExactly(
            DecisionReason.SOURCE_INTERLACED, DecisionReason.DIRECT_PLAY_CONTAINER_NOT_DECLARED);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("earlyEndingStreams")
  @DisplayName("Should choose stream operations when known stream ends differ")
  void shouldChooseStreamOperationsWhenKnownStreamEndsDiffer(
      Source source, boolean copiesVideo, AudioMode audio, List<DecisionReason> expected) {
    var decision = decide(source.probe(), defaultDeclarationBuilder().build());

    assertThat(decision.transcodeMode().copiesVideo()).isEqualTo(copiesVideo);
    assertThat(decision.audioDecision().mode()).isEqualTo(audio);
    assertThat(decision.reasons()).containsExactlyElementsOf(expected);
  }

  @Test
  @DisplayName("Should encode early-ending audio when only a job learned its end")
  void shouldEncodeEarlyEndingAudioWhenOnlyAJobLearnedItsEnd() {
    var source =
        Source.builder()
            .videoEnd(Duration.ofMinutes(10))
            .build()
            .probe()
            .withLearnedEndTimes(
                List.of(
                    LearnedStreamEnd.builder()
                        .mediaFileId(UUID.randomUUID())
                        .snapshot(new SourceFileSnapshot(1, Instant.EPOCH))
                        .streamIndex(2)
                        .endTime(Duration.ofSeconds(10))
                        .build()));

    var decision = decide(source, defaultDeclarationBuilder().build());

    assertThat(decision.audioDecision().mode()).isEqualTo(AudioMode.TRANSCODE);
    assertThat(decision.reasons()).containsExactly(DecisionReason.AUDIO_ENDS_EARLY);
  }

  // The source's container is 10 minutes long, cut into 6 s segments. Only its header states where
  // each stream ends, so the session's media ends at the container's duration.
  static Stream<Arguments> earlyEndingStreams() {
    var tenMinutes = Duration.ofMinutes(10);
    var oneSegmentEarlier = tenMinutes.minusSeconds(6);
    var justUnderOneSegmentEarlier = oneSegmentEarlier.plusMillis(1);
    return Stream.of(
        Arguments.of(
            Named.of(
                "audio that ends one segment before the video",
                Source.builder().videoEnd(tenMinutes).audioEnd(oneSegmentEarlier).build()),
            true,
            AudioMode.COPY,
            List.of()),
        Arguments.of(
            Named.of(
                "audio that ends just under one segment before the video",
                Source.builder().videoEnd(tenMinutes).audioEnd(justUnderOneSegmentEarlier).build()),
            true,
            AudioMode.COPY,
            List.of()),
        Arguments.of(
            Named.of(
                "video that ends one segment before the audio",
                Source.builder().videoEnd(oneSegmentEarlier).audioEnd(tenMinutes).build()),
            false,
            AudioMode.COPY,
            List.of(DecisionReason.VIDEO_ENDS_EARLY)),
        Arguments.of(
            Named.of(
                "video that ends just under one segment before the audio",
                Source.builder().videoEnd(justUnderOneSegmentEarlier).audioEnd(tenMinutes).build()),
            true,
            AudioMode.COPY,
            List.of()),
        Arguments.of(
            Named.of(
                "video and audio that end one segment before an audio track that the session does"
                    + " not play, which sets the container's duration",
                Source.builder()
                    .videoEnd(oneSegmentEarlier)
                    .audioEnd(oneSegmentEarlier)
                    .secondAudioEnd(tenMinutes)
                    .build()),
            false,
            AudioMode.COPY,
            List.of(DecisionReason.VIDEO_ENDS_EARLY)),
        Arguments.of(
            Named.of(
                "video and audio that end together one segment before the container's duration,"
                    + " which no stream's end reaches",
                Source.builder().videoEnd(oneSegmentEarlier).audioEnd(oneSegmentEarlier).build()),
            true,
            AudioMode.COPY,
            List.of()),
        Arguments.of(
            Named.of(
                "audio whose end the probe states long before the container's duration, beside"
                    + " video whose end it does not",
                Source.builder().audioEnd(Duration.ofSeconds(20)).build()),
            true,
            AudioMode.COPY,
            List.of()),
        Arguments.of(
            Named.of(
                "audio that ends early beside video that the client cannot copy",
                Source.builder()
                    .codec("hevc")
                    .codecString("hvc1.1.6.L120.90")
                    .videoProperties(Optional.of(properties(VideoCodecProfile.HEVC_MAIN)))
                    .videoEnd(tenMinutes)
                    .audioEnd(oneSegmentEarlier)
                    .build()),
            false,
            AudioMode.COPY,
            List.of(DecisionReason.VIDEO_CODEC_NOT_DECLARED)));
  }

  private TranscodeDecision decide(MediaProbe source, ClientCapabilityDeclaration client) {
    return decide(request(source, client).build());
  }

  private TranscodeDecision decide(TranscodeDecisionRequest request) {
    return service.decide(request).orElseThrow();
  }

  private static TranscodeDecisionRequest.TranscodeDecisionRequestBuilder request(
      MediaProbe source, ClientCapabilityDeclaration client) {
    return TranscodeDecisionRequest.builder()
        .source(source)
        .capabilityDeclaration(client)
        .encodableVideoCodecFamilies(EVERY_VIDEO_CODEC_FAMILY)
        .verifiedVideoCodecFamilies(EVERY_VIDEO_CODEC_FAMILY)
        .videoCopySupport(
            List.of(
                WorkerVideoCopySupport.builder()
                    .plannedOutput(true)
                    .bitstreamRewrites(Set.of(BitstreamRewrite.values()))
                    .build()));
  }

  // A 10-bit HEVC Main 10 source at level 4.0 under the hvc1 sample entry.
  private static Source.SourceBuilder hevcMain10() {
    return Source.builder()
        .codec("hevc")
        .codecString("hvc1.2.4.L120.90")
        .bitDepth(10)
        .videoProperties(Optional.of(properties(VideoCodecProfile.HEVC_MAIN_10)));
  }

  // The entries, and an AV1 entry for the encodes that they leave the client.
  private static ClientCapabilityDeclaration client(VideoCapabilityEntry... entries) {
    var video = new ArrayList<>(List.of(entries));
    video.add(av1EntryBuilder().build());
    return defaultDeclarationBuilder().video(video).build();
  }

  // HEVC and H.264 entries that declare every base, Dolby Vision 8.1 and HDR10+.
  private static ClientCapabilityDeclaration everyRangeClient() {
    var everyBase = List.of(CompatibleBase.SDR, CompatibleBase.PQ, CompatibleBase.HLG);
    return client(
        hevcEntryBuilder()
            .compatibleBases(everyBase)
            .codecProfiles(List.of(upToLevel(VideoCodecProfile.HEVC_MAIN_10, 51)))
            .dolbyVisionProfiles(List.of(profile81Capability()))
            .hdr10Plus(true)
            .build(),
        h264EntryBuilder().compatibleBases(everyBase).maxBitDepth(10).build());
  }

  private static DolbyVisionProfileCapability profile81Capability() {
    return DolbyVisionProfileCapability.builder()
        .profile(DolbyVisionProfile.PROFILE_8_1)
        .maxLevel(13)
        .build();
  }

  private static VideoStreamProperties properties(VideoCodecProfile profile) {
    return VideoStreamProperties.builder()
        .codecProfile(Optional.of(profile))
        .codecLevel(OptionalInt.of(40))
        .codecTier(Optional.of(VideoCodecTier.MAIN))
        .firstFramesRead(true)
        .build();
  }

  private static VideoDynamicRange range(CompatibleBase base) {
    return VideoPlaybackFactsFixture.rangeWithoutEnhancement(base);
  }

  // Profile 5 without a compatible base, whose record names no level.
  private static VideoDynamicRange profile5WithoutALevel() {
    return new VideoDynamicRange(
        CompatibleBase.NONE,
        Presence.ABSENT,
        new DolbyVision.Present(
            Optional.of(
                DolbyVisionConfiguration.builder()
                    .profile(OptionalInt.of(5))
                    .baseLayerCompatibilityId(OptionalInt.of(0))
                    .baseLayer(true)
                    .rpu(true)
                    .build()),
            Presence.PRESENT));
  }

  private static VideoDynamicRange profile81() {
    return new VideoDynamicRange(
        CompatibleBase.PQ,
        Presence.ABSENT,
        new DolbyVision.Present(
            Optional.of(
                DolbyVisionConfiguration.builder()
                    .profile(OptionalInt.of(8))
                    .level(OptionalInt.of(6))
                    .baseLayerCompatibilityId(OptionalInt.of(1))
                    .baseLayer(true)
                    .rpu(true)
                    .build()),
            Presence.PRESENT));
  }

  private static VideoDynamicRange rpusStartingTheirSamples() {
    var present = (DolbyVision.Present) profile81().dolbyVision();
    return new VideoDynamicRange(
        CompatibleBase.PQ,
        Presence.ABSENT,
        new DolbyVision.Present(
            present.declared(),
            Presence.PRESENT,
            Optional.empty(),
            DolbyVisionRpuPlacement.STARTS_SAMPLE));
  }

  /**
   * A 1080p 4:2:0 source at 24000/1001 fps, 8-bit H.264 High at level 4.0 unless it names others,
   * whose keyframes open every 6 s interval, beside stereo AAC LC at 128 kb/s.
   */
  @Builder
  record Source(
      String codec,
      boolean codecNameUnreported,
      String codecString,
      boolean codecStringUnreported,
      Integer bitDepth,
      boolean bitDepthUnreported,
      Optional<ChromaSubsampling> chromaSubsampling,
      VideoDynamicRange dynamicRange,
      Optional<VideoStreamProperties> videoProperties,
      FrameRateRule frameRateRule,
      Fraction maximumFrameRate,
      KeyframeKnowledge keyframes,
      String audioCodec,
      String audioCodecString,
      boolean audioCodecStringUnreported,
      Integer audioChannels,
      boolean audioChannelsUnreported,
      Integer audioBitrate,
      Long videoBitrate,
      String containerFormat,
      Duration videoEnd,
      Duration audioEnd,
      Duration secondAudioEnd) {

    private OptionalInt reportedAudioChannels() {
      if (audioChannelsUnreported) {
        return OptionalInt.empty();
      }

      return OptionalInt.of(audioChannels == null ? 2 : audioChannels);
    }

    private Optional<String> reportedCodecString() {
      if (codecStringUnreported) {
        return Optional.empty();
      }

      return Optional.of(codecString == null ? "avc1.640028" : codecString);
    }

    private OptionalInt reportedBitDepth() {
      if (bitDepthUnreported) {
        return OptionalInt.empty();
      }

      return OptionalInt.of(bitDepth == null ? 8 : bitDepth);
    }

    MediaProbe probe() {
      var videoCodec = codec == null ? "h264" : codec;
      var audio = audioCodec == null ? "aac" : audioCodec;
      var facts =
          VideoPlaybackFactsFixture.sdrH264FactsBuilder()
              .codecFamily(Optional.of(ProbedCodecFamily.fromProbedName(videoCodec)))
              .bitDepth(reportedBitDepth())
              .chromaSubsampling(
                  chromaSubsampling == null
                      ? Optional.of(ChromaSubsampling.CHROMA_420)
                      : chromaSubsampling)
              .codecString(reportedCodecString())
              .videoProperties(
                  videoProperties == null
                      ? Optional.of(VideoPlaybackFactsFixture.h264HighPropertiesBuilder().build())
                      : videoProperties);
      if (dynamicRange != null) {
        facts.dynamicRange(dynamicRange);
      }

      if (frameRateRule != null) {
        facts.frameRateRule(frameRateRule);
      }

      facts.maximumFrameRate(Optional.ofNullable(maximumFrameRate));

      var probe =
          MediaProbe.builder()
              .duration(Duration.ofMinutes(10))
              .framerate(OptionalDouble.of(23.976))
              .width(1920)
              .height(1080)
              .containerFormat(Optional.ofNullable(containerFormat))
              .videoCodec(codecNameUnreported ? null : videoCodec)
              .audioCodec(audio)
              .bitrate(5_000_000)
              .audioChannels(reportedAudioChannels())
              .audioBitrate(OptionalLong.of(audioBitrate == null ? 128_000 : audioBitrate))
              .keyframes(keyframes == null ? KEYFRAMES_EVERY_TWO_SECONDS : keyframes)
              .videoPlaybackFacts(Optional.of(facts.build()));
      var streams = new ArrayList<StreamInfo>();
      streams.add(
          ProbeFixture.audioStreamBuilder(audio)
              .index(2)
              .codecString(Optional.ofNullable(audioCodecString(audio)))
              .endTime(Optional.ofNullable(audioEnd))
              .build());
      if (secondAudioEnd != null) {
        streams.add(
            ProbeFixture.audioStreamBuilder(audio)
                .index(3)
                .endTime(Optional.of(secondAudioEnd))
                .build());
      }

      if (videoBitrate != null || videoEnd != null) {
        streams.add(
            ProbeFixture.videoStreamBuilder(probe.build())
                .bitrate(
                    videoBitrate == null ? OptionalLong.empty() : OptionalLong.of(videoBitrate))
                .endTime(Optional.ofNullable(videoEnd))
                .build());
      }

      return probe.streams(streams).build();
    }

    private String audioCodecString(@NonNull String audio) {
      if (audioCodecStringUnreported) {
        return null;
      }

      if (audioCodecString != null) {
        return audioCodecString;
      }

      return switch (audio) {
        case "aac" -> "mp4a.40.2";
        case "ac3" -> "ac-3";
        default -> null;
      };
    }
  }
}
