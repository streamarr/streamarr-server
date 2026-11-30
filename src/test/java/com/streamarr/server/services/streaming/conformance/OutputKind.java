package com.streamarr.server.services.streaming.conformance;

import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.PlannedVideoOutput;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import lombok.NonNull;

/** The kinds of planned output that a Dolby Vision conformance matrix cell can name. */
enum OutputKind {
  /** A copy that the playlist announces as Dolby Vision. */
  DOLBY_VISION_COPY,
  /** A single-track profile 7 copy converted to profile 8.1. */
  CONVERTED_COPY,
  /** A copy that strips Dolby Vision and plays the compatible base. */
  STRIPPED_COPY,
  /** A copy under the SDR base's sample entry that keeps its RPUs, profiles 8.2 and 9. */
  SDR_BASE_COPY,
  /** A copy of video that carries no Dolby Vision. */
  PLAIN_COPY,
  /** An encode, which writes no Dolby Vision and no HDR10+. */
  ENCODE;

  /** The kind of the decision's planned output. */
  static OutputKind of(@NonNull TranscodeDecision decision) {
    if (!(decision.plannedVideoOutput() instanceof PlannedVideoOutput.StreamCopy copy)) {
      return ENCODE;
    }

    var rewrites = copy.bitstreamRewrites();
    if (rewrites.contains(BitstreamRewrite.CONVERT_DOLBY_VISION_PROFILE_7_TO_8_1)) {
      return CONVERTED_COPY;
    }

    if (copy.dolbyVisionOutput().isPresent()) {
      return DOLBY_VISION_COPY;
    }

    if (rewrites.contains(BitstreamRewrite.STRIP_DOLBY_VISION)) {
      return STRIPPED_COPY;
    }

    if (copy.dynamicRange().dolbyVision() instanceof DolbyVision.Present) {
      return SDR_BASE_COPY;
    }

    return PLAIN_COPY;
  }
}
