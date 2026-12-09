package com.streamarr.server.domain.streaming;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import lombok.Builder;
import lombok.NonNull;

/**
 * One video capability entry (ADR 0049): values and maximums the player accepts in any combination
 * for one codec family. {@code compatibleBases} names only SDR, PQ or HLG; the direct-play lists
 * name the containers and MP4 or MOV sample entries the player opens (ADR 0045).
 */
@Builder
public record VideoCapabilityEntry(
    @NonNull ProbedCodecFamily codecFamily,
    @NonNull List<VideoCodecProfileCapability> codecProfiles,
    int maxBitDepth,
    int maxWidth,
    int maxHeight,
    double maxFrameRate,
    @NonNull List<CompatibleBase> compatibleBases,
    @NonNull List<DolbyVisionProfileCapability> dolbyVisionProfiles,
    boolean hdr10Plus,
    boolean hls,
    @NonNull List<SourceContainer> directPlayContainers,
    @NonNull List<VideoSampleEntry> directPlaySampleEntries) {

  private static final EnumSet<CompatibleBase> DECLARABLE_COMPATIBLE_BASES =
      EnumSet.of(CompatibleBase.SDR, CompatibleBase.PQ, CompatibleBase.HLG);
  // A frame rate fits up to half a percent over the maximum, as millisecond timestamps can measure
  // 60.2 fps for 60. Decimal arithmetic keeps a rate exactly at the margin inside: 50 × 1.005 in
  // binary floating point is 50.24999999999999.
  private static final BigDecimal FRAME_RATE_MARGIN = new BigDecimal("1.005");
  // Every encode is 8-bit SDR video without Dolby Vision or HDR10+ information.
  // ADR 0037's frame-rate rule chooses no output frame rate below 10 fps.
  private static final BigDecimal LOWEST_ENCODED_FRAME_RATE = BigDecimal.TEN;

  public VideoCapabilityEntry {
    if (codecFamily == ProbedCodecFamily.OTHER) {
      throw new IllegalArgumentException("A video capability entry names a known codec family");
    }

    if (!DECLARABLE_COMPATIBLE_BASES.containsAll(compatibleBases)) {
      throw new IllegalArgumentException(
          "A video capability entry declares only SDR, PQ or HLG compatible bases");
    }

    codecProfiles = List.copyOf(codecProfiles);
    compatibleBases = List.copyOf(compatibleBases);
    dolbyVisionProfiles = List.copyOf(dolbyVisionProfiles);
    directPlayContainers = List.copyOf(directPlayContainers);
    directPlaySampleEntries = List.copyOf(directPlaySampleEntries);
  }

  // Lombok builder defaults — its generated setters assign them
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class VideoCapabilityEntryBuilder {
    private List<SourceContainer> directPlayContainers = List.of();
    private List<VideoSampleEntry> directPlaySampleEntries = List.of();
  }

  /**
   * Whether this entry accepts every property of the stream copy over HLS (ADR 0049). A copy that a
   * probe version 4 outcome describes keeps that version's decision until the file's probe version
   * 5 outcome is stored (ADR 0032): it needs only an HLS entry of its codec family.
   */
  public boolean acceptsHlsCopy(@NonNull VideoStreamCopy copy) {
    return appliesToHlsCopyOf(copy) && hlsCopyRefusals(copy).isEmpty();
  }

  /** Whether this entry applies to HLS delivery and names the copy's codec family. */
  public boolean appliesToHlsCopyOf(@NonNull VideoStreamCopy copy) {
    return hls && copy.codecFamily() == codecFamily;
  }

  /**
   * Each property of the stream copy that this entry refuses, in the order the entry checks them,
   * for an entry that {@linkplain #appliesToHlsCopyOf applies to the copy}.
   */
  public List<DecisionReason> hlsCopyRefusals(@NonNull VideoStreamCopy copy) {
    return copy.videoProperties()
        .map(properties -> refusedProperties(copy, properties))
        .orElseGet(List::of);
  }

  /**
   * Whether this entry accepts direct play of the stream from the container (ADR 0049), listing its
   * MP4 or MOV sample entry too (ADR 0045). A stream without a probed codec profile, or an MP4 or
   * MOV one without a reported sample entry, never plays directly.
   */
  public boolean acceptsDirectPlay(
      @NonNull VideoStreamCopy video, @NonNull SourceContainer container) {
    return directPlayRefusals(video, container).isEmpty();
  }

  /**
   * Each check of {@linkplain #acceptsDirectPlay direct play} that this entry refuses (#396): the
   * container, then in MP4 or MOV the sample entry, then every property of the stream that the
   * entry refuses. Empty when the entry accepts direct play of the stream.
   */
  public List<DecisionReason> directPlayRefusals(
      @NonNull VideoStreamCopy video, @NonNull SourceContainer container) {
    if (!listsDirectPlayContainerOf(video, container)) {
      return List.of(DecisionReason.DIRECT_PLAY_CONTAINER_NOT_DECLARED);
    }

    if (!listsDirectPlaySampleEntryOf(video, container)) {
      return List.of(DecisionReason.DIRECT_PLAY_SAMPLE_ENTRY_NOT_DECLARED);
    }

    return video
        .videoProperties()
        .map(properties -> refusedDirectPlayProperties(video, properties, container))
        .orElseGet(() -> List.of(DecisionReason.VIDEO_PROPERTIES_NOT_PROBED));
  }

  private List<DecisionReason> refusedDirectPlayProperties(
      VideoStreamCopy video, VideoStreamProperties properties, SourceContainer container) {
    var refusals = codingAndPictureRefusals(video, properties);
    if (!acceptsDirectPlayDolbyVision(video, container)) {
      refusals.add(dolbyVisionRefusal(video));
    }

    if (!acceptsCompatibleBase(video.dynamicRange().compatibleBase())) {
      refusals.add(DecisionReason.DYNAMIC_RANGE_NOT_DECLARED);
    }

    if (!acceptsHdr10Plus(video.dynamicRange().hdr10Plus())) {
      refusals.add(DecisionReason.HDR10_PLUS_NOT_DECLARED);
    }

    return List.copyOf(refusals);
  }

  /** Whether this entry names the video stream's codec family and lists the source container. */
  public boolean listsDirectPlayContainerOf(
      @NonNull VideoStreamCopy video, @NonNull SourceContainer container) {
    return directPlayContainers.contains(container) && video.codecFamily() == codecFamily;
  }

  /**
   * Whether this entry lists the video stream's sample entry where the source container stores one,
   * as MP4 and MOV do. A stream without a reported sample entry has none to match.
   */
  public boolean listsDirectPlaySampleEntryOf(
      @NonNull VideoStreamCopy video, @NonNull SourceContainer container) {
    return !container.storesSampleEntries() || listsSampleEntry(video.sampleEntry());
  }

  private boolean listsSampleEntry(Optional<String> sampleEntry) {
    return sampleEntry
        .filter(
            stored ->
                directPlaySampleEntries.stream()
                    .map(VideoSampleEntry::getLabel)
                    .anyMatch(stored::equals))
        .isPresent();
  }

  /**
   * The largest encode within the request's bounds this entry accepts over HLS (ADR 0049), empty if
   * none. A rate above the maximum divides by the smallest whole number that fits, a picture over
   * its level shrinks until the level fits, and the bitrate caps at that level's.
   */
  public Optional<EncodedVideoOutput> fitHlsEncode(@NonNull EncodedVariantRequest request) {
    if (!acceptsHlsEncode(request.codecProfile(), request.format())) {
      return Optional.empty();
    }

    var frameRate = encodedFrameRate(request.frameRate());
    if (frameRate.isEmpty()) {
      return Optional.empty();
    }

    return codecProfiles.stream()
        .filter(capability -> capability.profile() == request.codecProfile().codecProfile())
        .map(capability -> fitWithinLevel(capability, request, frameRate.get()))
        .flatMap(Optional::stream)
        .max(EncodedVideoOutput.FASTER_FRAME_RATE_THEN_LARGER_PICTURE_THEN_HIGHER_BITRATE);
  }

  private boolean acceptsHlsEncode(EncodeCodecProfile codecProfile, EncodeFormat format) {
    return hls
        && codecProfile.codecProfile().codecFamily() == codecFamily
        && compatibleBases.contains(format.compatibleBase())
        && format.bitDepth() <= maxBitDepth;
  }

  // The margin also lets a declared 29.97 or 59.94 accept the exact NTSC rate 30000/1001 or
  // 60000/1001, which lies just above it. Dividing by a whole number keeps motion even.
  private Optional<Fraction> encodedFrameRate(Fraction rate) {
    var fastestAcceptedRate = BigDecimal.valueOf(maxFrameRate).multiply(FRAME_RATE_MARGIN);
    var divisor =
        BigDecimal.valueOf(rate.numerator())
            .divide(
                BigDecimal.valueOf(rate.denominator()).multiply(fastestAcceptedRate),
                0,
                RoundingMode.CEILING)
            .max(BigDecimal.ONE);
    if (isBelowLowestEncodedFrameRate(rate, divisor)) {
      return Optional.empty();
    }

    return Optional.of(rate.dividedBy(divisor.intValueExact()));
  }

  // Every segment interval needs a frame to start it, however slow a variant runs (ADR 0093), and
  // the floor keeps the divided denominator within an int. It takes the maximum's margin, so NTSC
  // 30000/1001 divided by 3 still counts as 10 fps.
  private static boolean isBelowLowestEncodedFrameRate(Fraction rate, BigDecimal divisor) {
    var lowestNumerator =
        LOWEST_ENCODED_FRAME_RATE
            .multiply(BigDecimal.valueOf(rate.denominator()))
            .multiply(divisor);
    return BigDecimal.valueOf(rate.numerator())
            .multiply(FRAME_RATE_MARGIN)
            .compareTo(lowestNumerator)
        < 0;
  }

  private Optional<EncodedVideoOutput> fitWithinLevel(
      VideoCodecProfileCapability capability, EncodedVariantRequest request, Fraction frameRate) {
    var codecProfile = request.codecProfile();
    var highestBitrate = codecProfile.highestBitrateAtOrBelow(capability.maxLevel());
    if (highestBitrate.isEmpty()) {
      return Optional.empty();
    }

    var bitrate = Math.min(request.bitrate(), highestBitrate.getAsLong());
    var source = request.source();
    var bounds = request.bounds().boundedBy(maximums().orientedLike(source));
    return EncodedPictureSizes.picturesWithin(source, bounds)
        .map(
            size ->
                EncodedVideoOutput.builder()
                    .codecFamily(codecProfile.codecFamilyName())
                    .width(size.width())
                    .height(size.height())
                    .frameRate(frameRate)
                    .bitrate(bitrate)
                    .format(request.format())
                    .build())
        .filter(output -> acceptsLevel(capability, output))
        .findFirst();
  }

  private static boolean acceptsLevel(
      VideoCodecProfileCapability capability, EncodedVideoOutput output) {
    return VideoEncodeDecision.allowing(output)
        .filter(decision -> capability.acceptsLevel(OptionalInt.of(decision.level())))
        .isPresent();
  }

  // An unknown codec level fits wherever the known picture size and frame rate fit, so it passes
  // its own check and leaves the decision to those maximums.
  private List<DecisionReason> refusedProperties(
      VideoStreamCopy copy, VideoStreamProperties properties) {
    var refusals = codingAndPictureRefusals(copy, properties);
    refusals.addAll(dynamicRangeRefusals(copy));
    return List.copyOf(refusals);
  }

  private List<DecisionReason> codingAndPictureRefusals(
      VideoStreamCopy copy, VideoStreamProperties properties) {
    var refusals = new ArrayList<DecisionReason>();
    codecProfileRefusal(properties).ifPresent(refusals::add);
    bitDepthRefusal(copy.bitDepth()).ifPresent(refusals::add);

    if (!acceptsPictureSize(copy.decodedSize())) {
      refusals.add(DecisionReason.VIDEO_PICTURE_SIZE_NOT_DECLARED);
    }

    if (!acceptsFrameRate(copy.highestFrameRate())) {
      refusals.add(DecisionReason.VIDEO_FRAME_RATE_NOT_DECLARED);
    }

    return refusals;
  }

  private Optional<DecisionReason> codecProfileRefusal(VideoStreamProperties properties) {
    if (properties.codecProfile().isEmpty()) {
      return Optional.of(DecisionReason.VIDEO_CODEC_PROFILE_UNKNOWN);
    }

    var profile = properties.codecProfile().get();
    var listed =
        codecProfiles.stream().filter(capability -> capability.profile() == profile).toList();
    if (listed.isEmpty()) {
      return Optional.of(DecisionReason.VIDEO_CODEC_PROFILE_NOT_DECLARED);
    }

    if (listed.stream().noneMatch(capability -> capability.acceptsLevel(properties.codecLevel()))) {
      return Optional.of(DecisionReason.VIDEO_CODEC_LEVEL_NOT_DECLARED);
    }

    return Optional.empty();
  }

  private Optional<DecisionReason> bitDepthRefusal(OptionalInt bitDepth) {
    if (bitDepth.isEmpty()) {
      return Optional.of(DecisionReason.VIDEO_BIT_DEPTH_UNKNOWN);
    }

    if (bitDepth.getAsInt() > maxBitDepth) {
      return Optional.of(DecisionReason.VIDEO_BIT_DEPTH_NOT_DECLARED);
    }

    return Optional.empty();
  }

  // The maximums bound a picture in either orientation, so a portrait phone video fits an entry
  // declared as landscape. The codec level still bounds the picture's total size.
  private boolean acceptsPictureSize(Optional<PictureSize> size) {
    return size.filter(picture -> picture.fitsWithinEitherOrientation(maximums())).isPresent();
  }

  private PictureSize maximums() {
    return new PictureSize(maxWidth, maxHeight);
  }

  // A stream without a usable frame rate cannot be encoded (#446), so a copy is its only path.
  private boolean acceptsFrameRate(OptionalDouble frameRate) {
    if (frameRate.isEmpty()) {
      return true;
    }

    var fastestAcceptedRate = BigDecimal.valueOf(maxFrameRate).multiply(FRAME_RATE_MARGIN);
    return BigDecimal.valueOf(frameRate.getAsDouble()).compareTo(fastestAcceptedRate) <= 0;
  }

  // Declaring a compatible base declares neither Dolby Vision nor HDR10+ (ADR 0049).
  private List<DecisionReason> dynamicRangeRefusals(VideoStreamCopy copy) {
    var range = copy.dynamicRange();
    var refusals = new ArrayList<DecisionReason>();
    if (!acceptsDolbyVision(copy)) {
      refusals.add(dolbyVisionRefusal(copy));
    }

    if (!acceptsCompatibleBase(range.compatibleBase())) {
      refusals.add(DecisionReason.DYNAMIC_RANGE_NOT_DECLARED);
    }

    if (!acceptsHdr10Plus(range.hdr10Plus())) {
      refusals.add(DecisionReason.HDR10_PLUS_NOT_DECLARED);
    }

    return refusals;
  }

  // Direct play sends the stream under its own sample entry and configuration record, so a profile
  // 5 or 10.0 stream plays where the entry lists its profile, and only at a level that its record
  // names.
  private boolean acceptsDirectPlayDolbyVision(VideoStreamCopy video, SourceContainer container) {
    return switch (CopiedDolbyVision.of(video)) {
      case CopiedDolbyVision.None _ -> true;
      case CopiedDolbyVision.KeptUnderSdrBase(var baseSampleEntry) ->
          playsAsItsSdrBase(video, container, baseSampleEntry);
      case CopiedDolbyVision.Declarable(var profile, var level) ->
          CopiedDolbyVision.isLevelNamedByRecord(video) && listsDolbyVision(profile, level);
      case CopiedDolbyVision.NeedsDolbyVisionSampleEntry(var profile, var level) ->
          level.isPresent()
              && CopiedDolbyVision.isLevelNamedByRecord(video)
              && listsDolbyVision(profile, level.getAsInt());
      case CopiedDolbyVision.Undeclarable _,
          CopiedDolbyVision.ConvertibleToProfile81 _,
          CopiedDolbyVision.Unknown _ ->
          false;
    };
  }

  private static DecisionReason dolbyVisionRefusal(VideoStreamCopy copy) {
    return switch (CopiedDolbyVision.of(copy)) {
      case CopiedDolbyVision.Unknown _ -> DecisionReason.DOLBY_VISION_PROFILE_OR_LEVEL_UNKNOWN;
      case CopiedDolbyVision.NeedsDolbyVisionSampleEntry(_, var level) when level.isEmpty() ->
          DecisionReason.DOLBY_VISION_PROFILE_OR_LEVEL_UNKNOWN;
      case CopiedDolbyVision.None _,
          CopiedDolbyVision.KeptUnderSdrBase _,
          CopiedDolbyVision.Declarable _,
          CopiedDolbyVision.Undeclarable _,
          CopiedDolbyVision.ConvertibleToProfile81 _,
          CopiedDolbyVision.NeedsDolbyVisionSampleEntry _ ->
          DecisionReason.DOLBY_VISION_NOT_DECLARED;
    };
  }

  // A profile 8.2 or 9 stream in MP4 or MOV plays as its SDR base only under that base's sample
  // entry: under dvh1 or dvav, players refuse it, whatever the entry lists. Matroska stores no
  // sample entry, so the stream plays there as a plain HEVC or H.264 stream.
  private static boolean playsAsItsSdrBase(
      VideoStreamCopy video, SourceContainer container, VideoSampleEntry baseSampleEntry) {
    if (container.storesSampleEntries()) {
      return video.sampleEntry().filter(baseSampleEntry.getLabel()::equals).isPresent();
    }

    return container == SourceContainer.MATROSKA;
  }

  private boolean acceptsDolbyVision(VideoStreamCopy copy) {
    return switch (CopiedDolbyVision.of(copy)) {
      case CopiedDolbyVision.None _, CopiedDolbyVision.KeptUnderSdrBase _ -> true;
      case CopiedDolbyVision.Declarable(var profile, var level) -> listsDolbyVision(profile, level);
      case CopiedDolbyVision.NeedsDolbyVisionSampleEntry(var profile, var level) ->
          level.isPresent() && listsDolbyVision(profile, level.getAsInt());
      case CopiedDolbyVision.Undeclarable _,
          CopiedDolbyVision.ConvertibleToProfile81 _,
          CopiedDolbyVision.Unknown _ ->
          false;
    };
  }

  // A base of NONE comes only with Dolby Vision, which decides alone whether the copy fits.
  private boolean acceptsCompatibleBase(CompatibleBase base) {
    return switch (base) {
      case UNSPECIFIED -> compatibleBases.contains(CompatibleBase.SDR);
      case NONE -> true;
      case SDR, PQ, HLG -> compatibleBases.contains(base);
    };
  }

  private boolean acceptsHdr10Plus(Presence hdr10PlusInformation) {
    return hdr10PlusInformation != Presence.PRESENT || hdr10Plus;
  }

  private boolean listsDolbyVision(DolbyVisionProfile profile, int level) {
    return dolbyVisionProfiles.stream()
        .anyMatch(capability -> capability.profile() == profile && level <= capability.maxLevel());
  }
}
