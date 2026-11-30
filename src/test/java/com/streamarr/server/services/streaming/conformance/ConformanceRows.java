package com.streamarr.server.services.streaming.conformance;

import static com.streamarr.server.services.streaming.conformance.ExpectedOutput.converting;
import static com.streamarr.server.services.streaming.conformance.ExpectedOutput.copyingTheSdrBase;
import static com.streamarr.server.services.streaming.conformance.ExpectedOutput.encoding;
import static com.streamarr.server.services.streaming.conformance.ExpectedOutput.keeping;
import static com.streamarr.server.services.streaming.conformance.ExpectedOutput.keepingWithoutHdr10Plus;
import static com.streamarr.server.services.streaming.conformance.ExpectedOutput.stripping;
import static com.streamarr.server.services.streaming.conformance.ExpectedOutput.strippingWithHdr10Plus;

import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.DolbyVisionConfiguration;
import com.streamarr.server.domain.streaming.DolbyVisionEnhancementLayer;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.DolbyVisionRpuHeader;
import com.streamarr.server.domain.streaming.DolbyVisionRpuPlacement;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoCodecTier;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.streaming.VideoStreamProperties;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.services.streaming.conformance.ConformanceRow.Expectations;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import lombok.Builder;
import lombok.NonNull;
import lombok.experimental.UtilityClass;

/**
 * The sources of the Dolby Vision conformance matrix, in the order of
 * streamarr/streamarr-server#399's gate, then profile 6 and the stream whose RPUs start their
 * samples. Every source is a probe outcome built in code: no row reads a media file. Each
 * expectation follows the epic's "Dolby Vision delivery" rules for the client's declaration, with
 * the comment that names the rule.
 */
@UtilityClass
class ConformanceRows {

  // Dolby's level table puts 1920x1080 at 24 fps at level 3, so a row with a record and a row
  // without one plan the same level.
  static final int DOLBY_VISION_LEVEL = 3;

  private static final String MP4_DEMUXER = "mov,mp4,m4a,3gp,3g2,mj2";
  private static final String HEVC_UNDER_HVC1 = "hvc1.2.4.L120.90";
  private static final String HEVC_UNDER_HEV1 = "hev1.2.4.L120.90";
  private static final String AV1_MAIN_10_BIT = "av01.0.08M.10";
  private static final String H264_HIGH = "avc1.640028";
  private static final Fraction TWENTY_FOUR = new Fraction(24, 1);

  // Profiles 8.1 and 8.4 copy with SUPPLEMENTAL-CODECS to a client that declares the profile, and a
  // client that declares only the base receives the copy with Dolby Vision stripped. Firefox
  // declares no HEVC, so it receives the encode in the range that it declares.
  private static final Expectations PROFILE_8_1 =
      Expectations.builder()
          .tvos(keeping(DolbyVisionProfile.PROFILE_8_1))
          .ios(keeping(DolbyVisionProfile.PROFILE_8_1))
          .safari(keeping(DolbyVisionProfile.PROFILE_8_1))
          .chromium(stripping(VideoRange.PQ))
          .firefox(encoding(VideoRange.PQ))
          .media3(keeping(DolbyVisionProfile.PROFILE_8_1))
          .build();

  // Profile 5 copies as dvh1 to a client that declares the profile. Every other client receives an
  // HDR10 encode when it declares PQ.
  private static final Expectations PROFILE_5 =
      Expectations.builder()
          .tvos(keeping(DolbyVisionProfile.PROFILE_5))
          .ios(keeping(DolbyVisionProfile.PROFILE_5))
          .safari(keeping(DolbyVisionProfile.PROFILE_5))
          .chromium(encoding(VideoRange.PQ))
          .firefox(encoding(VideoRange.PQ))
          .media3(keeping(DolbyVisionProfile.PROFILE_5))
          .build();

  // Single-track profile 7 reaches a client that declares profile 8.1 as a converted profile 8.1
  // copy. A client that declares only PQ receives the copy with Dolby Vision stripped.
  private static final Expectations SINGLE_TRACK_PROFILE_7 =
      Expectations.builder()
          .tvos(converting())
          .ios(converting())
          .safari(converting())
          .chromium(stripping(VideoRange.PQ))
          .firefox(encoding(VideoRange.PQ))
          .media3(converting())
          .build();

  // A dual-track profile 7 source and profile 6 play their HDR10 base.
  private static final Expectations HDR10_BASE =
      Expectations.builder()
          .tvos(stripping(VideoRange.PQ))
          .ios(stripping(VideoRange.PQ))
          .safari(stripping(VideoRange.PQ))
          .chromium(stripping(VideoRange.PQ))
          .firefox(encoding(VideoRange.PQ))
          .media3(stripping(VideoRange.PQ))
          .build();

  private static final Expectations ENCODED_TO_PQ = everyClient(encoding(VideoRange.PQ));

  /** The rows of the matrix, each with its expectations and sample checks. */
  static List<ConformanceRow> all() {
    return List.of(
        profile5(),
        singleTrackProfile7(DolbyVisionEnhancementLayer.MEL),
        singleTrackProfile7(DolbyVisionEnhancementLayer.FEL),
        profile81(),
        profile82(),
        profile84(),
        profile9(),
        profile100(),
        profile10WithABase(DolbyVisionProfile.PROFILE_10_1),
        profile10WithABase(DolbyVisionProfile.PROFILE_10_4),
        profile81WithHdr10Plus(),
        profile8WithCompatibility6(),
        compatibilityThatDisagreesWithTheTransfer(),
        mpegTsWithMetadataCompression(),
        hev1Profile5WithoutARecord(),
        profile81WithoutARecord(),
        profile7WithSeveralEnhancementLayerUnits(),
        dualTrackProfile7(),
        profile6(),
        rpusThatStartTheirSamples());
  }

  private static ConformanceRow profile5() {
    return ConformanceRow.builder()
        .title("Profile 5")
        .construction(
            "HEVC Main 10 under hvc1 in MP4, a profile 5 record of level 3 with compatibility 0, no"
                + " compatible base, and an RPU at the end of each picture's sample.")
        .source(hevc(withRecord(configurationOf(5, 0), CompatibleBase.NONE)).build().probe())
        .expected(PROFILE_5)
        .sampleChecks(
            Map.of(OutputKind.DOLBY_VISION_COPY, List.of(SampleCheck.SERVER_PROFILE_5_KEPT)))
        .build();
  }

  // The worker's constructed conversion check reads FEL RPUs. A MEL check needs an RPU whose
  // mapping and NLQ syntax the conversion parses, which the worker's test fixtures build and the
  // server's synthetic sources do not, so the MEL conversion's sample check stays pending.
  private static ConformanceRow singleTrackProfile7(DolbyVisionEnhancementLayer layer) {
    var checks =
        layer == DolbyVisionEnhancementLayer.FEL
            ? Map.of(
                OutputKind.CONVERTED_COPY,
                List.of(SampleCheck.WORKER_PROFILE_7_CONVERTED),
                OutputKind.STRIPPED_COPY,
                List.of(SampleCheck.WORKER_PROFILE_7_STRIPPED))
            : Map.of(OutputKind.STRIPPED_COPY, List.of(SampleCheck.WORKER_PROFILE_7_STRIPPED));
    return ConformanceRow.builder()
        .title("Profile 7 " + layer.name())
        .construction(
            "Single-track HEVC Main 10 under hvc1 in MP4, a profile 7 record of level 3 with"
                + " compatibility 6, an enhancement layer and an RPU, PQ transfer, and an RPU of"
                + " the "
                + layer.name()
                + " type at the end of each picture's sample.")
        .source(hevc(profile7(layer)).build().probe())
        .expected(SINGLE_TRACK_PROFILE_7)
        .sampleChecks(checks)
        .build();
  }

  private static ConformanceRow profile81() {
    return ConformanceRow.builder()
        .title("Profile 8.1")
        .construction(
            "HEVC Main 10 under hvc1 in MP4, PQ transfer, a profile 8 record of level 3 with"
                + " compatibility 1, and an RPU at the end of each picture's sample.")
        .source(hevc(withRecord(configurationOf(8, 1), CompatibleBase.PQ)).build().probe())
        .expected(PROFILE_8_1)
        .sampleChecks(profile8Checks())
        .build();
  }

  // Profiles 8.2 and 9 keep the rule of streamarr/streamarr-server#501: the copy keeps its RPUs
  // under the SDR base sample entry, whatever the client declares. Firefox declares no HEVC.
  private static ConformanceRow profile82() {
    return ConformanceRow.builder()
        .title("Profile 8.2")
        .construction(
            "HEVC Main 10 under hvc1 in MP4, BT.709 transfer, a profile 8 record of level 3 with"
                + " compatibility 2, and an RPU at the end of each picture's sample.")
        .source(hevc(withRecord(configurationOf(8, 2), CompatibleBase.SDR)).build().probe())
        .expected(
            Expectations.builder()
                .tvos(copyingTheSdrBase())
                .ios(copyingTheSdrBase())
                .safari(copyingTheSdrBase())
                .chromium(copyingTheSdrBase())
                .firefox(encoding(VideoRange.SDR))
                .media3(copyingTheSdrBase())
                .build())
        .sampleChecks(Map.of(OutputKind.SDR_BASE_COPY, List.of(SampleCheck.SERVER_SDR_BASE_KEPT)))
        .build();
  }

  private static ConformanceRow profile84() {
    return ConformanceRow.builder()
        .title("Profile 8.4")
        .construction(
            "HEVC Main 10 under hvc1 in MP4, HLG transfer, a profile 8 record of level 3 with"
                + " compatibility 4, and an RPU at the end of each picture's sample.")
        .source(hevc(withRecord(configurationOf(8, 4), CompatibleBase.HLG)).build().probe())
        .expected(
            Expectations.builder()
                .tvos(keeping(DolbyVisionProfile.PROFILE_8_4))
                .ios(keeping(DolbyVisionProfile.PROFILE_8_4))
                .safari(keeping(DolbyVisionProfile.PROFILE_8_4))
                .chromium(stripping(VideoRange.HLG))
                .firefox(encoding(VideoRange.HLG))
                .media3(keeping(DolbyVisionProfile.PROFILE_8_4))
                .build())
        .sampleChecks(profile8Checks())
        .build();
  }

  private static ConformanceRow profile9() {
    return ConformanceRow.builder()
        .title("Profile 9")
        .construction(
            "8-bit H.264 High under avc1 in MP4, BT.709 transfer, a profile 9 record of level 3"
                + " with compatibility 2, and an RPU at the end of each picture's sample.")
        .source(
            SourceProbe.builder()
                .codec(ProbedCodecFamily.H264)
                .codecString(H264_HIGH)
                .dynamicRange(withRecord(configurationOf(9, 2), CompatibleBase.SDR))
                .build()
                .probe())
        .expected(everyClient(copyingTheSdrBase()))
        .sampleChecks(Map.of(OutputKind.SDR_BASE_COPY, List.of(SampleCheck.SERVER_PROFILE_9_KEPT)))
        .build();
  }

  // Profile 10.0 needs a dav1 sample entry, which the pinned worker cannot write, so every client
  // receives an encode, HDR10 for a client that declares PQ.
  private static ConformanceRow profile100() {
    return ConformanceRow.builder()
        .title("Profile 10.0")
        .construction(
            "AV1 Main 10-bit in MP4, a profile 10 record of level 3 with compatibility 0, no"
                + " compatible base, and an RPU in front of each frame.")
        .source(av1(withRecord(configurationOf(10, 0), CompatibleBase.NONE)).build().probe())
        .expected(ENCODED_TO_PQ)
        .sampleChecks(Map.of())
        .plumbingOnly(true)
        .build();
  }

  // Profiles 10.1 and 10.4 copy with SUPPLEMENTAL-CODECS to a client that declares the profile, and
  // a client that declares only the base receives the copy with Dolby Vision stripped. tvOS and
  // the Media3 app declare no AV1, so they receive the encode in the base's range.
  private static ConformanceRow profile10WithABase(DolbyVisionProfile profile) {
    var range = VideoRange.ofCompatibleBase(profile.compatibleBase());
    var compatibilityId = profile == DolbyVisionProfile.PROFILE_10_1 ? 1 : 4;
    return ConformanceRow.builder()
        .title(profile == DolbyVisionProfile.PROFILE_10_1 ? "Profile 10.1" : "Profile 10.4")
        .construction(
            "AV1 Main 10-bit in MP4, "
                + range.name()
                + " transfer, a profile 10 record of level 3 with compatibility "
                + compatibilityId
                + ", and an RPU in front of each frame.")
        .source(
            av1(withRecord(configurationOf(10, compatibilityId), profile.compatibleBase()))
                .build()
                .probe())
        .expected(
            Expectations.builder()
                .tvos(encoding(range))
                .ios(keeping(profile))
                .safari(stripping(range))
                .chromium(stripping(range))
                .firefox(stripping(range))
                .media3(encoding(range))
                .build())
        .sampleChecks(
            Map.of(
                OutputKind.DOLBY_VISION_COPY,
                List.of(SampleCheck.SERVER_AV1_KEPT, SampleCheck.WORKER_AV1_DOLBY_VISION_KEPT),
                OutputKind.STRIPPED_COPY,
                List.of(SampleCheck.SERVER_AV1_STRIPPED)))
        .plumbingOnly(true)
        .build();
  }

  // A copy that keeps Dolby Vision strips HDR10+ by default. A copy that strips Dolby Vision keeps
  // HDR10+ only for a client that declares HDR10+, and none of the six does.
  private static ConformanceRow profile81WithHdr10Plus() {
    return ConformanceRow.builder()
        .title("Profile 8.1 with HDR10+")
        .construction("The profile 8.1 source with an HDR10+ message in each picture's sample.")
        .source(
            hevc(new VideoDynamicRange(
                    CompatibleBase.PQ,
                    Presence.PRESENT,
                    withRecord(configurationOf(8, 1), CompatibleBase.PQ).dolbyVision()))
                .build()
                .probe())
        .expected(
            Expectations.builder()
                .tvos(keepingWithoutHdr10Plus(DolbyVisionProfile.PROFILE_8_1))
                .ios(keepingWithoutHdr10Plus(DolbyVisionProfile.PROFILE_8_1))
                .safari(keepingWithoutHdr10Plus(DolbyVisionProfile.PROFILE_8_1))
                .chromium(strippingWithHdr10Plus(VideoRange.PQ))
                .firefox(encoding(VideoRange.PQ))
                .media3(keepingWithoutHdr10Plus(DolbyVisionProfile.PROFILE_8_1))
                .build())
        .sampleChecks(
            Map.of(
                OutputKind.DOLBY_VISION_COPY,
                List.of(SampleCheck.SERVER_HDR10_PLUS_STRIPPED),
                OutputKind.STRIPPED_COPY,
                List.of(SampleCheck.SERVER_BOTH_STRIPPED)))
        .build();
  }

  // A profile 8 stream with compatibility identifier 6 has a PQ base and follows the profile 8.1
  // rules; a copy that keeps the Dolby Vision normalizes the record.
  private static ConformanceRow profile8WithCompatibility6() {
    return ConformanceRow.builder()
        .title("Profile 8 with compatibility 6")
        .construction(
            "HEVC Main 10 under hvc1 in MP4, PQ transfer, a profile 8 record of level 3 with"
                + " compatibility 6, and an RPU at the end of each picture's sample.")
        .source(hevc(withRecord(configurationOf(8, 6), CompatibleBase.PQ)).build().probe())
        .expected(PROFILE_8_1)
        .sampleChecks(profile8Checks())
        .build();
  }

  // streamarr/streamarr-server#501: the server copies only when no compatibility identifier
  // disagrees with the signaled transfer, and otherwise encodes, interpreting the transfer.
  private static ConformanceRow compatibilityThatDisagreesWithTheTransfer() {
    return ConformanceRow.builder()
        .title("Compatibility that disagrees with the transfer")
        .construction(
            "HEVC Main 10 under hvc1 in MP4, BT.709 transfer, a profile 8 record of level 3 whose"
                + " compatibility 1 claims a PQ base, and an RPU at the end of each picture's"
                + " sample.")
        .source(hevc(withRecord(configurationOf(8, 1), CompatibleBase.SDR)).build().probe())
        .expected(everyClient(encoding(VideoRange.SDR)))
        .sampleChecks(
            Map.of(
                OutputKind.ENCODE,
                List.of(
                    SampleCheck.SERVER_DISAGREEING_COMPATIBILITY_ENCODED,
                    SampleCheck.SERVER_ENCODE)))
        .build();
  }

  // The profile 8.1 rules would copy this stream, but ADR 0037 copies a source only when its
  // segments start at the keyframes' stored ticks, and FFmpeg corrects an MPEG-TS source's start
  // time, which no stored probe outcome carries yet. So every client receives the encode, and no
  // copy exercises the descriptor's metadata compression.
  private static ConformanceRow mpegTsWithMetadataCompression() {
    return ConformanceRow.builder()
        .title("MPEG-TS with metadata compression")
        .construction(
            "HEVC Main 10 in MPEG-TS, PQ transfer, a profile 8 descriptor of level 3 with"
                + " compatibility 1, and an RPU at the end of each picture's sample. The server"
                + " copies no MPEG-TS source yet: FFmpeg corrects an MPEG-TS source's start time,"
                + " and ADR 0037 copies only a source whose segments start at the keyframes' stored"
                + " ticks. So every client receives an encode, and this row cannot exercise the"
                + " descriptor's metadata compression, which only a copy would normalize. The"
                + " stored probe outcome holds no metadata compression field.")
        .source(
            hevc(withRecord(configurationOf(8, 1), CompatibleBase.PQ))
                .codecString(HEVC_UNDER_HEV1)
                .containerFormat("mpegts")
                .build()
                .probe())
        .expected(ENCODED_TO_PQ)
        .sampleChecks(Map.of())
        .build();
  }

  // Without a record, the server takes the profile from the first RPU header and the level from
  // the stored size and maximum frame rate. For an hev1 source, the worker writes a genuine dvh1
  // output with the parameter sets in the record.
  private static ConformanceRow hev1Profile5WithoutARecord() {
    return ConformanceRow.builder()
        .title("hev1 profile 5 without a record")
        .construction(
            "HEVC Main 10 under hev1 in MP4, no record, no compatible base, and a profile 5 RPU"
                + " header at the end of each picture's sample.")
        .source(
            hevc(withRpusOnly(
                    CompatibleBase.NONE,
                    DolbyVisionRpuHeader.builder()
                        .vdrRpuProfile(0)
                        .baseLayerFullRange(true)
                        .vdrBitDepth(12)
                        .build()))
                .codecString(HEVC_UNDER_HEV1)
                .build()
                .probe())
        .expected(PROFILE_5)
        .sampleChecks(
            Map.of(OutputKind.DOLBY_VISION_COPY, List.of(SampleCheck.SERVER_PROFILE_5_KEPT)))
        .build();
  }

  private static ConformanceRow profile81WithoutARecord() {
    return ConformanceRow.builder()
        .title("Profile 8.1 without a record")
        .construction(
            "HEVC Main 10 under hvc1 in MP4, PQ transfer, no record, and a profile 8.1 RPU header"
                + " without a residual at the end of each picture's sample.")
        .source(
            hevc(withRpusOnly(
                    CompatibleBase.PQ,
                    DolbyVisionRpuHeader.builder()
                        .vdrRpuProfile(1)
                        .disableResidual(true)
                        .vdrBitDepth(12)
                        .build()))
                .build()
                .probe())
        .expected(PROFILE_8_1)
        .sampleChecks(
            Map.of(
                OutputKind.DOLBY_VISION_COPY,
                List.of(SampleCheck.SERVER_DOLBY_VISION_KEPT),
                OutputKind.STRIPPED_COPY,
                List.of(SampleCheck.SERVER_PROFILE_8_1_WITHOUT_A_RECORD_STRIPPED)))
        .build();
  }

  // The decision reads no NAL unit count, so the row plans as single-track profile 7; the worker's
  // sample checks put several NAL units of type 63 in every picture's sample.
  private static ConformanceRow profile7WithSeveralEnhancementLayerUnits() {
    return ConformanceRow.builder()
        .title("Profile 7 with several type 63 units in a sample")
        .construction(
            "The profile 7 FEL source, whose every picture's sample holds several NAL units of type"
                + " 63.")
        .source(hevc(profile7(DolbyVisionEnhancementLayer.FEL)).build().probe())
        .expected(SINGLE_TRACK_PROFILE_7)
        .sampleChecks(
            Map.of(
                OutputKind.CONVERTED_COPY,
                List.of(SampleCheck.WORKER_PROFILE_7_CONVERTED),
                OutputKind.STRIPPED_COPY,
                List.of(SampleCheck.WORKER_PROFILE_7_STRIPPED)))
        .build();
  }

  // The base layer track of a dual-track source names the base layer in its record, and its RPUs
  // sit in the other track.
  private static ConformanceRow dualTrackProfile7() {
    return ConformanceRow.builder()
        .title("Dual-track profile 7")
        .construction(
            "The base layer track of a dual-track source: HEVC Main 10 under hvc1 in MP4, PQ"
                + " transfer, a profile 7 record of level 3 with compatibility 6 that names the base"
                + " layer and no RPU, and no RPU in its samples.")
        .source(hevc(baseLayerTrack(7, 6)).build().probe())
        .expected(HDR10_BASE)
        .sampleChecks(
            Map.of(OutputKind.STRIPPED_COPY, List.of(SampleCheck.SERVER_DUAL_TRACK_STRIPPED)))
        .build();
  }

  private static ConformanceRow profile6() {
    return ConformanceRow.builder()
        .title("Profile 6")
        .construction(
            "The base layer track of a profile 6 source: HEVC Main 10 under hvc1 in MP4, PQ"
                + " transfer, a profile 6 record of level 3 with compatibility 1 that names the base"
                + " layer and no RPU, and no RPU in its samples.")
        .source(hevc(baseLayerTrack(6, 1)).build().probe())
        .expected(HDR10_BASE)
        .sampleChecks(
            Map.of(OutputKind.STRIPPED_COPY, List.of(SampleCheck.SERVER_DUAL_TRACK_STRIPPED)))
        .build();
  }

  // A stream with the property issue DOLBY_VISION_RPU_STARTS_SAMPLE is never copied.
  private static ConformanceRow rpusThatStartTheirSamples() {
    var profile81 =
        (DolbyVision.Present) withRecord(configurationOf(8, 1), CompatibleBase.PQ).dolbyVision();
    return ConformanceRow.builder()
        .title("HEVC with DOLBY_VISION_RPU_STARTS_SAMPLE")
        .construction(
            "The profile 8.1 source whose every RPU starts its sample instead of ending it.")
        .source(
            hevc(new VideoDynamicRange(
                    CompatibleBase.PQ,
                    Presence.ABSENT,
                    profile81.toBuilder()
                        .rpuPlacement(DolbyVisionRpuPlacement.STARTS_SAMPLE)
                        .build()))
                .build()
                .probe())
        .expected(ENCODED_TO_PQ)
        .sampleChecks(Map.of())
        .build();
  }

  private static Map<OutputKind, List<SampleCheck>> profile8Checks() {
    return Map.of(
        OutputKind.DOLBY_VISION_COPY,
        List.of(SampleCheck.SERVER_DOLBY_VISION_KEPT),
        OutputKind.STRIPPED_COPY,
        List.of(SampleCheck.SERVER_DOLBY_VISION_STRIPPED));
  }

  private static Expectations everyClient(ExpectedOutput output) {
    return Expectations.builder()
        .tvos(output)
        .ios(output)
        .safari(output)
        .chromium(output)
        .firefox(output)
        .media3(output)
        .build();
  }

  private static DolbyVisionConfiguration.DolbyVisionConfigurationBuilder configurationOf(
      int profile, int compatibilityId) {
    return DolbyVisionConfiguration.builder()
        .profile(OptionalInt.of(profile))
        .level(OptionalInt.of(DOLBY_VISION_LEVEL))
        .baseLayerCompatibilityId(OptionalInt.of(compatibilityId))
        .baseLayer(true)
        .rpu(true);
  }

  // A probe reads the RPU of each picture at the end of its sample; an AV1 RPU sits in front of its
  // frame, so the probe names no placement for AV1.
  private static VideoDynamicRange withRecord(
      DolbyVisionConfiguration.DolbyVisionConfigurationBuilder declared, CompatibleBase base) {
    var configuration = declared.build();
    var placement =
        configuration.profile().getAsInt() == 10
            ? DolbyVisionRpuPlacement.UNSPECIFIED
            : DolbyVisionRpuPlacement.AFTER_OWN_PICTURE;
    return new VideoDynamicRange(
        base,
        Presence.ABSENT,
        DolbyVision.Present.builder()
            .declared(Optional.of(configuration))
            .observedRpu(Presence.PRESENT)
            .rpuPlacement(placement)
            .enhancementLayer(DolbyVisionEnhancementLayer.NONE)
            .build());
  }

  private static VideoDynamicRange withRpusOnly(CompatibleBase base, DolbyVisionRpuHeader header) {
    return new VideoDynamicRange(
        base,
        Presence.ABSENT,
        DolbyVision.Present.builder()
            .observedRpu(Presence.PRESENT)
            .firstRpuHeader(Optional.of(header))
            .rpuPlacement(DolbyVisionRpuPlacement.AFTER_OWN_PICTURE)
            .enhancementLayer(DolbyVisionEnhancementLayer.NONE)
            .build());
  }

  private static VideoDynamicRange profile7(DolbyVisionEnhancementLayer layer) {
    return new VideoDynamicRange(
        CompatibleBase.PQ,
        Presence.ABSENT,
        DolbyVision.Present.builder()
            .declared(Optional.of(configurationOf(7, 6).enhancementLayer(true).build()))
            .observedRpu(Presence.PRESENT)
            .firstRpuHeader(
                Optional.of(
                    DolbyVisionRpuHeader.builder()
                        .vdrRpuProfile(1)
                        .enhancementLayerSpatialResamplingFilter(true)
                        .vdrBitDepth(12)
                        .build()))
            .rpuPlacement(DolbyVisionRpuPlacement.AFTER_OWN_PICTURE)
            .enhancementLayer(layer)
            .build());
  }

  private static VideoDynamicRange baseLayerTrack(int profile, int compatibilityId) {
    return new VideoDynamicRange(
        CompatibleBase.PQ,
        Presence.ABSENT,
        DolbyVision.Present.builder()
            .declared(Optional.of(configurationOf(profile, compatibilityId).rpu(false).build()))
            .observedRpu(Presence.ABSENT)
            .build());
  }

  private static SourceProbe.SourceProbeBuilder hevc(VideoDynamicRange range) {
    return SourceProbe.builder()
        .codec(ProbedCodecFamily.HEVC)
        .codecString(HEVC_UNDER_HVC1)
        .dynamicRange(range);
  }

  private static SourceProbe.SourceProbeBuilder av1(VideoDynamicRange range) {
    return SourceProbe.builder()
        .codec(ProbedCodecFamily.AV1)
        .codecString(AV1_MAIN_10_BIT)
        .dynamicRange(range);
  }

  /**
   * A stored probe outcome of a 10-minute 1920x1080 source at 24 fps whose keyframes open every 2
   * s, at codec level 4.0, 10-bit unless it is H.264, beside stereo AAC. The probe stored a maximum
   * frame rate of 24 fps.
   */
  @Builder
  record SourceProbe(
      @NonNull ProbedCodecFamily codec,
      @NonNull String codecString,
      @NonNull VideoDynamicRange dynamicRange,
      String containerFormat) {

    MediaProbe probe() {
      var isH264 = codec == ProbedCodecFamily.H264;
      var properties =
          isH264
              ? VideoPlaybackFactsFixture.h264HighPropertiesBuilder().build()
              : VideoStreamProperties.builder()
                  .codecProfile(
                      Optional.of(
                          codec == ProbedCodecFamily.AV1
                              ? VideoCodecProfile.AV1_MAIN
                              : VideoCodecProfile.HEVC_MAIN_10))
                  .codecLevel(OptionalInt.of(40))
                  .codecTier(Optional.of(VideoCodecTier.MAIN))
                  .firstFramesRead(true)
                  .build();
      var facts =
          VideoPlaybackFactsFixture.sdrH264FactsBuilder()
              .codecFamily(Optional.of(codec))
              .dynamicRange(dynamicRange)
              .bitDepth(OptionalInt.of(isH264 ? 8 : 10))
              .codecString(Optional.of(codecString))
              .videoProperties(Optional.of(properties))
              .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(TWENTY_FOUR))
              .maximumFrameRate(Optional.of(TWENTY_FOUR));
      var probe =
          MediaProbe.builder()
              .duration(Duration.ofMinutes(10))
              .framerate(OptionalDouble.of(24))
              .width(1920)
              .height(1080)
              .videoCodec(codec.name().toLowerCase(Locale.ROOT))
              .audioCodec("aac")
              .containerFormat(Optional.of(containerFormat == null ? MP4_DEMUXER : containerFormat))
              .bitrate(5_000_000)
              .keyframes(ProbeFixture.keyframesEvery(Duration.ofSeconds(2), Duration.ofMinutes(10)))
              .videoPlaybackFacts(Optional.of(facts.build()))
              .build();
      // The stored video stream keeps the maximum frame rate, from which Dolby's level table gives
      // the level of a row without a record.
      var video = ProbeFixture.videoStreamBuilder(probe).maximumFrameRate(Optional.of(TWENTY_FOUR));
      return probe.toBuilder()
          .streams(
              List.of(
                  video.build(),
                  ProbeFixture.audioStreamBuilder("aac")
                      .index(2)
                      .channels(OptionalInt.of(2))
                      .build()))
          .build();
    }
  }
}
