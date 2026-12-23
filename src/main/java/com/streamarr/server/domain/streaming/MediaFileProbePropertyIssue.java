package com.streamarr.server.domain.streaming;

import java.util.EnumSet;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import lombok.NonNull;

/**
 * A problem in the properties that a media-file probe reported for a video stream (ADR 0036). The
 * server derives the issues from the stored facts whenever it decides, and never stores them, so a
 * change to this rule needs no new probe version.
 */
public enum MediaFileProbePropertyIssue {
  /**
   * The Dolby Vision record claims a compatible base other than the one the signaled transfer
   * decided, such as profile 7 tagged SDR, or an identifier with no known base. The stream is
   * encoded, interpreting the signaled transfer.
   */
  DOLBY_VISION_COMPATIBILITY_DISAGREES_WITH_TRANSFER,
  /**
   * Every Dolby Vision RPU starts its sample, so each RPU sits either in the next picture's sample,
   * as a muxer that started a new sample at each RPU wrote it, or ahead of its own picture. A file
   * whose start was cut away gives this issue too. A copy would hand players the misplaced RPUs.
   */
  DOLBY_VISION_RPU_STARTS_SAMPLE;

  private static final int PROFILE_7_PQ_COMPATIBILITY_ID = 6;

  // The base each bl_signal_compatibility_id of the Dolby Vision profiles specification claims.
  // Identifier 6 is profile 7's PQ base; a profile 8 record pairing it plays as 8.1, and a copy
  // that keeps the Dolby Vision normalizes the record (ADR 0013).
  private static final Map<Integer, CompatibleBase> CLAIMED_BASE_BY_COMPATIBILITY_ID =
      Map.of(
          0,
          CompatibleBase.NONE,
          1,
          CompatibleBase.PQ,
          2,
          CompatibleBase.SDR,
          4,
          CompatibleBase.HLG,
          PROFILE_7_PQ_COMPATIBILITY_ID,
          CompatibleBase.PQ);

  /** Whether the server must encode a stream that has this issue instead of copying it. */
  public boolean rulesOutCopy() {
    return switch (this) {
      case DOLBY_VISION_COMPATIBILITY_DISAGREES_WITH_TRANSFER, DOLBY_VISION_RPU_STARTS_SAMPLE ->
          true;
    };
  }

  /** The decision reason that names this issue. */
  public DecisionReason decisionReason() {
    return switch (this) {
      case DOLBY_VISION_COMPATIBILITY_DISAGREES_WITH_TRANSFER ->
          DecisionReason.DOLBY_VISION_COMPATIBILITY_DISAGREES_WITH_TRANSFER;
      case DOLBY_VISION_RPU_STARTS_SAMPLE -> DecisionReason.DOLBY_VISION_RPU_STARTS_SAMPLE;
    };
  }

  /** The issues of a video stream with this dynamic range. */
  public static Set<MediaFileProbePropertyIssue> foundIn(@NonNull VideoDynamicRange range) {
    var issues = EnumSet.noneOf(MediaFileProbePropertyIssue.class);
    if (!(range.dolbyVision()
        instanceof DolbyVision.Present(var declared, _, _, var rpuPlacement, _, _))) {
      return issues;
    }

    if (hasDisagreeingCompatibility(declared, range.compatibleBase())) {
      issues.add(DOLBY_VISION_COMPATIBILITY_DISAGREES_WITH_TRANSFER);
    }

    if (rpuPlacement.startsSample()) {
      issues.add(DOLBY_VISION_RPU_STARTS_SAMPLE);
    }

    return issues;
  }

  private static boolean hasDisagreeingCompatibility(
      Optional<DolbyVisionConfiguration> declared, CompatibleBase signaled) {
    var compatibilityId =
        declared
            .map(DolbyVisionConfiguration::baseLayerCompatibilityId)
            .orElse(OptionalInt.empty());
    if (compatibilityId.isEmpty()) {
      return false;
    }

    return CLAIMED_BASE_BY_COMPATIBILITY_ID.get(compatibilityId.getAsInt()) != signaled;
  }
}
