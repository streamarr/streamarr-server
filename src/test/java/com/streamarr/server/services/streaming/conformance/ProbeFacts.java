package com.streamarr.server.services.streaming.conformance;

import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.DolbyVisionConfiguration;
import com.streamarr.server.domain.streaming.DolbyVisionRpuHeader;
import com.streamarr.server.domain.streaming.DolbyVisionRpuPlacement;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoPlaybackFacts;
import java.util.Optional;
import java.util.OptionalInt;
import lombok.Builder;

/**
 * The Dolby Vision facts of a stored probe outcome that a conformance row's hand-built source and
 * the constructed media behind its sample checks must share: the base, the record's presence,
 * profile and compatibility, whether RPUs were seen, where they sit, and the first RPU header's
 * profile. The level and compression stay out, since the constructed media are 128x72 and some
 * records name compression 3 to exercise its normalization.
 */
@Builder
public record ProbeFacts(
    CompatibleBase compatibleBase,
    boolean dolbyVision,
    boolean recordPresent,
    OptionalInt profile,
    OptionalInt compatibilityId,
    Presence observedRpu,
    DolbyVisionRpuPlacement rpuPlacement,
    OptionalInt firstRpuHeaderProfile) {

  /** The facts of the probe outcome that the server stored. */
  public static ProbeFacts of(MediaProbe probe) {
    var range =
        probe
            .videoPlaybackFacts()
            .map(VideoPlaybackFacts::dynamicRange)
            .orElse(VideoDynamicRange.UNSPECIFIED);
    if (!(range.dolbyVision() instanceof DolbyVision.Present present)) {
      return ProbeFacts.builder()
          .compatibleBase(range.compatibleBase())
          .dolbyVision(false)
          .recordPresent(false)
          .profile(OptionalInt.empty())
          .compatibilityId(OptionalInt.empty())
          .observedRpu(Presence.ABSENT)
          .rpuPlacement(DolbyVisionRpuPlacement.UNSPECIFIED)
          .firstRpuHeaderProfile(OptionalInt.empty())
          .build();
    }

    var declared = present.declared();
    return ProbeFacts.builder()
        .compatibleBase(range.compatibleBase())
        .dolbyVision(true)
        .recordPresent(declared.isPresent())
        .profile(declared.map(DolbyVisionConfiguration::profile).orElse(OptionalInt.empty()))
        .compatibilityId(
            declared
                .map(DolbyVisionConfiguration::baseLayerCompatibilityId)
                .orElse(OptionalInt.empty()))
        .observedRpu(present.observedRpu())
        .rpuPlacement(present.rpuPlacement())
        .firstRpuHeaderProfile(headerProfileOf(present.firstRpuHeader()))
        .build();
  }

  /** The facts of the source that the conformance row of the title builds by hand. */
  public static ProbeFacts ofRow(String title) {
    return ConformanceRows.all().stream()
        .filter(row -> row.title().equals(title))
        .findFirst()
        .map(row -> of(row.source()))
        .orElseThrow(() -> new AssertionError("No conformance row is titled " + title));
  }

  private static OptionalInt headerProfileOf(Optional<DolbyVisionRpuHeader> header) {
    return header.map(read -> OptionalInt.of(read.vdrRpuProfile())).orElse(OptionalInt.empty());
  }
}
