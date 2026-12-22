package com.streamarr.server.services.streaming.decision;

import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.StartTimeCorrections;
import com.streamarr.server.domain.streaming.StreamCopySegments;
import com.streamarr.server.domain.streaming.VideoCapabilityEntry;
import com.streamarr.server.domain.streaming.VideoCapabilityEntryRefusal;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoStreamCopy;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.segment.CountedAudioRendition;
import com.streamarr.server.services.streaming.segment.KeyframeSegmentBoundaries;
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import com.streamarr.server.services.streaming.streamcopy.CopyMediaPlaylist;
import com.streamarr.server.services.streaming.streamcopy.VideoCopyBandwidth;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import lombok.NonNull;

/**
 * Whether the server may stream copy a source's video: the copy rules (ADR 0013), the bitstream
 * rewrites that make a copy fit a capability entry (ADR 0091), and the keyframes that open the
 * copy's segments (ADR 0093).
 */
final class StreamCopyRules {

  private static final List<BitstreamRewrite> STRIP_HDR10_PLUS =
      List.of(BitstreamRewrite.STRIP_HDR10_PLUS);
  private static final List<BitstreamRewrite> NORMALIZE_DOLBY_VISION_RECORD =
      List.of(BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD);
  private static final List<BitstreamRewrite> STRIP_HDR10_PLUS_AND_NORMALIZE_DOLBY_VISION_RECORD =
      List.of(BitstreamRewrite.STRIP_HDR10_PLUS, BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD);
  private static final List<BitstreamRewrite> CONVERT_PROFILE_7_AND_NORMALIZE_DOLBY_VISION_RECORD =
      List.of(
          BitstreamRewrite.CONVERT_DOLBY_VISION_PROFILE_7_TO_8_1,
          BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD);
  private static final List<BitstreamRewrite>
      STRIP_HDR10_PLUS_CONVERT_PROFILE_7_AND_NORMALIZE_DOLBY_VISION_RECORD =
          List.of(
              BitstreamRewrite.STRIP_HDR10_PLUS,
              BitstreamRewrite.CONVERT_DOLBY_VISION_PROFILE_7_TO_8_1,
              BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD);
  private static final CopyPlan STRIPPING_DOLBY_VISION =
      new CopyPlan(List.of(BitstreamRewrite.STRIP_DOLBY_VISION), Optional.empty());
  private static final CopyPlan STRIPPING_DOLBY_VISION_AND_HDR10_PLUS =
      new CopyPlan(
          List.of(BitstreamRewrite.STRIP_DOLBY_VISION, BitstreamRewrite.STRIP_HDR10_PLUS),
          Optional.empty());

  private StreamCopyRules() {}

  /**
   * The first copy plan that a capability entry for HLS accepts, or why each plan is refused.
   * {@link #segmentCapRefusal} can still refuse an accepted copy for the audio beside it.
   */
  static StreamCopyChoice choose(
      @NonNull StreamCopyRequest request, @NonNull StreamingProperties properties) {
    var choice = chooseBeforeTheKeyframeCheck(request);
    if (choice instanceof StreamCopyChoice.Refused) {
      return choice;
    }

    // A copy ends with the video, while its media playlist runs to the session's media end; an
    // encode holds the last frame up to that end (ADR 0037, early ends).
    var source = request.source();
    if (source.videoEndsEarly(properties.targetSegmentDuration())
        || endsBeforeTheChosenRendition(request)) {
      return StreamCopyChoice.Refused.because(DecisionReason.VIDEO_ENDS_EARLY);
    }

    return keyframeRefusal(source, properties)
        .<StreamCopyChoice>map(StreamCopyChoice.Refused::counted)
        .orElse(choice);
  }

  /**
   * Why no copy with these audio renditions fits the segment cap (ADR 0037), from the measured
   * segments or, without a measurement, from their estimate. Empty when the copy fits.
   */
  static Optional<StreamCopyChoice.Refused> segmentCapRefusal(
      @NonNull MediaProbe source,
      @NonNull List<CountedAudioRendition> renditions,
      @NonNull CopyMediaPlaylist playlist) {
    if (VideoCopyBandwidth.exceedsSegmentCap(source, renditions, playlist)) {
      return Optional.of(StreamCopyChoice.Refused.counted(StreamCopyRefusal.EXCEEDS_SEGMENT_CAP));
    }

    if (VideoCopyBandwidth.estimateExceedsSegmentCap(source, renditions, playlist)) {
      return Optional.of(
          StreamCopyChoice.Refused.counted(StreamCopyRefusal.ESTIMATE_EXCEEDS_SEGMENT_CAP));
    }

    return Optional.empty();
  }

  private static boolean endsBeforeTheChosenRendition(StreamCopyRequest request) {
    return request
        .chosenRenditionEnd()
        .filter(end -> end.compareTo(request.source().mediaEnd()) > 0)
        .isPresent();
  }

  /**
   * Whether a video capability entry for HLS accepts a copy of the source and the copy rules allow
   * it, before the keyframe check that refuses a copy whose keyframes open no segment list.
   */
  static boolean isAcceptedBeforeTheKeyframeCheck(
      @NonNull MediaProbe source, @NonNull ClientCapabilityDeclaration declaration) {
    var request =
        StreamCopyRequest.builder()
            .source(source)
            .capabilityDeclaration(declaration)
            .videoFormatConstraint(VideoFormatConstraint.COPY_OR_ENCODE)
            .chosenRenditionEnd(Optional.empty())
            .build();
    return chooseBeforeTheKeyframeCheck(request) instanceof StreamCopyChoice.Accepted;
  }

  /**
   * What each entry of the source's codec family refuses in the best copy that the format attempt
   * permits, whatever the copy rules decide (#396). Empty without a codec or playback facts.
   */
  static List<VideoCapabilityEntryRefusal> refusalsByEntry(@NonNull StreamCopyRequest request) {
    var copy = VideoStreamCopy.of(request.source());
    if (copy.isEmpty()) {
      return List.of();
    }

    return permittedPlans(copy.get(), request.videoFormatConstraint()).stream()
        .findFirst()
        .map(plan -> copy.get().afterRewrites(plan.bitstreamRewrites()))
        .map(request.capabilityDeclaration()::hlsCopyRefusalsByEntry)
        .orElseGet(List::of);
  }

  // The first copy plan an HLS entry accepts, or why the copy rules or every entry refuse each, a
  // later plan leaving out what earlier ones were refused. Apple's HLS Authoring Specification 1.14
  // requires deinterlaced video, so an interlaced source is deinterlaced in an encode (#653).
  private static StreamCopyChoice chooseBeforeTheKeyframeCheck(StreamCopyRequest request) {
    var source = request.source();
    if (source.videoCodec() == null) {
      return StreamCopyChoice.Refused.because(DecisionReason.VIDEO_CODEC_UNKNOWN);
    }

    var copy = VideoStreamCopy.of(source);
    var facts = source.videoPlaybackFacts();
    if (copy.isEmpty() || facts.isEmpty()) {
      return StreamCopyChoice.Refused.because(DecisionReason.VIDEO_SOURCE_NOT_COPYABLE);
    }

    if (source.isInterlaced()) {
      return StreamCopyChoice.Refused.because(DecisionReason.SOURCE_INTERLACED);
    }

    var ruleRefusal = InterimVideoCopyRule.copyRefusal(source.videoCodec(), facts.get());
    if (ruleRefusal.isPresent()) {
      return StreamCopyChoice.Refused.because(ruleRefusal.get());
    }

    var declaration = request.capabilityDeclaration();
    var plans = permittedPlans(copy.get(), request.videoFormatConstraint());
    for (var index = 0; index < plans.size(); index++) {
      var plan = plans.get(index);
      var entry = declaration.hlsCopyEntry(copy.get().afterRewrites(plan.bitstreamRewrites()));
      if (entry.isPresent()) {
        var refused = refusedBy(entry.get(), copy.get(), plans.subList(0, index));
        var leftOut = Stream.concat(refused.stream(), strippedWhateverTheClientDeclares(plan));
        return new StreamCopyChoice.Accepted(plan, leftOut.toList());
      }
    }

    return plans.stream()
        .findFirst()
        .map(best -> copy.get().afterRewrites(best.bitstreamRewrites()))
        .map(declaration::hlsCopyRefusals)
        .map(StreamCopyChoice.Refused::uncounted)
        .orElse(StreamCopyChoice.Refused.uncounted(List.of()));
  }

  // A plan that keeps Dolby Vision strips HDR10+ whatever the client declares (ADR 0036). Every
  // other plan strips HDR10+ only after an entry refused it in the plan before.
  private static Stream<DecisionReason> strippedWhateverTheClientDeclares(CopyPlan plan) {
    if (plan.dolbyVisionOutput().isEmpty()
        || !plan.bitstreamRewrites().contains(BitstreamRewrite.STRIP_HDR10_PLUS)) {
      return Stream.empty();
    }

    return Stream.of(DecisionReason.HDR10_PLUS_STRIPPED_BESIDE_DOLBY_VISION);
  }

  // What the entry that accepts a later plan refused in the plans before it: only the dynamic-range
  // information that the later plan strips, because the plans differ in nothing else.
  private static List<DecisionReason> refusedBy(
      VideoCapabilityEntry entry, VideoStreamCopy copy, List<CopyPlan> earlierPlans) {
    return earlierPlans.stream()
        .flatMap(
            plan -> entry.hlsCopyRefusals(copy.afterRewrites(plan.bitstreamRewrites())).stream())
        .distinct()
        .toList();
  }

  private static List<CopyPlan> permittedPlans(
      VideoStreamCopy copy, VideoFormatConstraint constraint) {
    return copyPlans(copy).stream().filter(plan -> isPermittedBy(constraint, plan)).toList();
  }

  // The copies the server can plan, best picture first (ADR 0013), with ADR 0091's rewrites. A
  // client declaring the base range but not the Dolby Vision or HDR10+ gets the copy with that
  // stripped.
  private static List<CopyPlan> copyPlans(VideoStreamCopy copy) {
    var hasHdr10Plus = copy.dynamicRange().hdr10Plus() == Presence.PRESENT;
    var plans = new ArrayList<>(keepingDolbyVisionPlans(copy, hasHdr10Plus));
    if (!copy.hasDolbyVisionStrippableToAnHdrBase()) {
      return plans;
    }

    plans.add(STRIPPING_DOLBY_VISION);
    if (hasHdr10Plus) {
      plans.add(STRIPPING_DOLBY_VISION_AND_HDR10_PLUS);
    }

    return plans;
  }

  // After a failed Dolby Vision copy, only the copy with Dolby Vision stripped may follow (ADR
  // 0052).
  private static boolean isPermittedBy(VideoFormatConstraint constraint, CopyPlan plan) {
    return constraint != VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE
        || plan.bitstreamRewrites().contains(BitstreamRewrite.STRIP_DOLBY_VISION);
  }

  // Dolby Vision that no capability entry can name stays in these plans, and every entry refuses
  // them.
  private static List<CopyPlan> keepingDolbyVisionPlans(
      VideoStreamCopy copy, boolean hasHdr10Plus) {
    var dolbyVisionOutput = copy.dolbyVisionOutput();
    if (dolbyVisionOutput.isPresent()) {
      return List.of(new CopyPlan(keepingDolbyVisionRewrites(hasHdr10Plus), dolbyVisionOutput));
    }

    var convertedOutput = copy.dolbyVisionOutputAfterConversionToProfile81();
    if (convertedOutput.isPresent()) {
      return List.of(new CopyPlan(convertingProfile7Rewrites(hasHdr10Plus), convertedOutput));
    }

    var passThrough = new CopyPlan(List.of(), Optional.empty());
    if (!hasHdr10Plus) {
      return List.of(passThrough);
    }

    return List.of(passThrough, new CopyPlan(STRIP_HDR10_PLUS, Optional.empty()));
  }

  private static List<BitstreamRewrite> keepingDolbyVisionRewrites(boolean hasHdr10Plus) {
    if (hasHdr10Plus) {
      return STRIP_HDR10_PLUS_AND_NORMALIZE_DOLBY_VISION_RECORD;
    }

    return NORMALIZE_DOLBY_VISION_RECORD;
  }

  private static List<BitstreamRewrite> convertingProfile7Rewrites(boolean hasHdr10Plus) {
    if (hasHdr10Plus) {
      return STRIP_HDR10_PLUS_CONVERT_PROFILE_7_AND_NORMALIZE_DOLBY_VISION_RECORD;
    }

    return CONVERT_PROFILE_7_AND_NORMALIZE_DOLBY_VISION_RECORD;
  }

  // A copy's segments start only at source keyframes (ADR 0093), so the video is copied only when
  // known or earlier-scanned keyframes open its segment list. Starts keep stored ticks only while
  // FFmpeg makes no start time correction, which no stored probe outcome carries yet.
  private static Optional<StreamCopyRefusal> keyframeRefusal(
      MediaProbe source, StreamingProperties properties) {
    return switch (source.keyframes()) {
      case KeyframeKnowledge.Known _, KeyframeKnowledge.PacketScanRequiredWithKeptPositions _
          when StartTimeCorrections.isCorrectedBy(source.containerFormat()) ->
          Optional.of(StreamCopyRefusal.NO_START_TIME_CORRECTION);
      case KeyframeKnowledge.Known(var positions) ->
          keyframeRefusal(positions, MediaSegmentTimelines.of(source, properties));
      case KeyframeKnowledge.PacketScanRequiredWithKeptPositions(_, var keptPositions) ->
          keyframeRefusal(keptPositions, MediaSegmentTimelines.of(source, properties));
      case KeyframeKnowledge.PacketScanRequired _ ->
          Optional.of(StreamCopyRefusal.PACKET_SCAN_REQUIRED);
      case KeyframeKnowledge.Unavailable _ -> Optional.of(StreamCopyRefusal.KEYFRAMES_UNAVAILABLE);
      case KeyframeKnowledge.NotReported _ -> Optional.of(StreamCopyRefusal.KEYFRAMES_NOT_REPORTED);
    };
  }

  private static Optional<StreamCopyRefusal> keyframeRefusal(
      KeyframePositions positions, MediaSegmentTimeline.PlainGrid grid) {
    return switch (KeyframeSegmentBoundaries.forStreamCopy(
        positions, grid.targetSegmentDurationSeconds())) {
      case StreamCopySegments.Starts starts
          when grid.openedAt(positions, starts).mediaSegmentCount() == 0 ->
          Optional.of(StreamCopyRefusal.NO_OPENING_KEYFRAME);
      case StreamCopySegments.Starts _ -> Optional.empty();
      case StreamCopySegments.PresentationTimeRegressed _ ->
          Optional.of(StreamCopyRefusal.PRESENTATION_TIME_REGRESSED);
      case StreamCopySegments.PresentationTimeOutOfRange _ ->
          Optional.of(StreamCopyRefusal.PRESENTATION_TIME_OUT_OF_RANGE);
      case StreamCopySegments.DecodeTimeOutOfRange _ ->
          Optional.of(StreamCopyRefusal.DECODE_TIME_OUT_OF_RANGE);
    };
  }
}
