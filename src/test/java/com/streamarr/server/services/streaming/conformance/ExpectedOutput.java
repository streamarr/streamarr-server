package com.streamarr.server.services.streaming.conformance;

import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.VideoRange;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;

/**
 * The output that streamarr/streamarr-server#399's Dolby Vision delivery rules name for one cell:
 * its kind, the Dolby Vision profile that the playlist announces, the bitstream rewrites and the
 * range.
 */
record ExpectedOutput(
    @NonNull OutputKind kind,
    @NonNull Optional<DolbyVisionProfile> profile,
    @NonNull Set<BitstreamRewrite> rewrites,
    @NonNull VideoRange range) {

  /** A copy that keeps Dolby Vision and writes the record that its playlist entry describes. */
  static ExpectedOutput keeping(DolbyVisionProfile profile) {
    return new ExpectedOutput(
        OutputKind.DOLBY_VISION_COPY,
        Optional.of(profile),
        Set.of(BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD),
        VideoRange.ofCompatibleBase(profile.compatibleBase()));
  }

  /** A copy that keeps Dolby Vision and strips HDR10+, the epic's default. */
  static ExpectedOutput keepingWithoutHdr10Plus(DolbyVisionProfile profile) {
    return new ExpectedOutput(
        OutputKind.DOLBY_VISION_COPY,
        Optional.of(profile),
        Set.of(BitstreamRewrite.STRIP_HDR10_PLUS, BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD),
        VideoRange.ofCompatibleBase(profile.compatibleBase()));
  }

  /** A single-track profile 7 copy converted to profile 8.1 on its PQ base. */
  static ExpectedOutput converting() {
    return new ExpectedOutput(
        OutputKind.CONVERTED_COPY,
        Optional.of(DolbyVisionProfile.PROFILE_8_1),
        Set.of(
            BitstreamRewrite.CONVERT_DOLBY_VISION_PROFILE_7_TO_8_1,
            BitstreamRewrite.NORMALIZE_DOLBY_VISION_RECORD),
        VideoRange.PQ);
  }

  /** The copy with Dolby Vision stripped, which plays the compatible base. */
  static ExpectedOutput stripping(VideoRange range) {
    return new ExpectedOutput(
        OutputKind.STRIPPED_COPY,
        Optional.empty(),
        Set.of(BitstreamRewrite.STRIP_DOLBY_VISION),
        range);
  }

  /** The copy with Dolby Vision and HDR10+ stripped, for a client that declares neither. */
  static ExpectedOutput strippingWithHdr10Plus(VideoRange range) {
    return new ExpectedOutput(
        OutputKind.STRIPPED_COPY,
        Optional.empty(),
        Set.of(BitstreamRewrite.STRIP_DOLBY_VISION, BitstreamRewrite.STRIP_HDR10_PLUS),
        range);
  }

  /** A copy under the SDR base's sample entry that keeps its RPUs and announces no Dolby Vision. */
  static ExpectedOutput copyingTheSdrBase() {
    return new ExpectedOutput(OutputKind.SDR_BASE_COPY, Optional.empty(), Set.of(), VideoRange.SDR);
  }

  /** An encode in the range. */
  static ExpectedOutput encoding(VideoRange range) {
    return new ExpectedOutput(OutputKind.ENCODE, Optional.empty(), Set.of(), range);
  }
}
