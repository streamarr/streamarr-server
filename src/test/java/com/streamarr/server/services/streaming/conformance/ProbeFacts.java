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

/**
 * The Dolby Vision facts of a stored probe outcome that a conformance row's hand-built source and
 * the constructed media behind its sample checks must share: the base, the record's presence,
 * profile and compatibility, whether RPUs were seen, where they sit, and the first RPU header's
 * profile. The level and compression stay out, since the constructed media are 128x72 and some
 * records name compression 3 to exercise its normalization.
 */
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
      return new ProbeFacts(
          range.compatibleBase(),
          false,
          false,
          OptionalInt.empty(),
          OptionalInt.empty(),
          Presence.ABSENT,
          DolbyVisionRpuPlacement.UNSPECIFIED,
          OptionalInt.empty());
    }

    var declared = present.declared();
    return new ProbeFacts(
        range.compatibleBase(),
        true,
        declared.isPresent(),
        declared.map(DolbyVisionConfiguration::profile).orElse(OptionalInt.empty()),
        declared
            .map(DolbyVisionConfiguration::baseLayerCompatibilityId)
            .orElse(OptionalInt.empty()),
        present.observedRpu(),
        present.rpuPlacement(),
        headerProfileOf(present.firstRpuHeader()));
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
