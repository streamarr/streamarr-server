package com.streamarr.server.domain.streaming;

import java.util.Set;
import lombok.NonNull;

/**
 * The bit depth, 16 or 24, at which a FLAC or ALAC encode writes an audio stream (ADR 0115), from
 * probe version 7's bit depth and sample format (ADR 0032).
 */
final class WrittenBitDepth {

  private static final Set<String> FLOATING_POINT_SAMPLE_FORMATS =
      Set.of("flt", "fltp", "dbl", "dblp");
  private static final int SIXTEEN_BITS = 16;
  private static final int TWENTY_FOUR_BITS = 24;

  private WrittenBitDepth() {}

  static int of(@NonNull StreamInfo stream) {
    // The probe cannot distinguish lossless WavPack from hybrid WavPack. Use the same sample
    // depth rule for both without ranking either as a known lossless track.
    if (!AudioTrackFormat.isLossless(stream)
        && stream.codec().filter("wavpack"::equals).isEmpty()) {
      return SIXTEEN_BITS;
    }

    if (floatingPointSamples(stream)) {
      return TWENTY_FOUR_BITS;
    }

    var bitDepth = stream.bitDepth();
    if (bitDepth.isPresent()) {
      return bitDepth.getAsInt() <= SIXTEEN_BITS ? SIXTEEN_BITS : TWENTY_FOUR_BITS;
    }

    return sixteenBitPcm(stream) ? SIXTEEN_BITS : TWENTY_FOUR_BITS;
  }

  private static boolean floatingPointSamples(StreamInfo stream) {
    return stream
        .audioProperties()
        .flatMap(AudioStreamProperties::sampleFormat)
        .filter(FLOATING_POINT_SAMPLE_FORMATS::contains)
        .isPresent();
  }

  private static boolean sixteenBitPcm(StreamInfo stream) {
    return stream
        .codec()
        .filter(codec -> codec.startsWith("pcm_s16") || codec.startsWith("pcm_u16"))
        .isPresent();
  }
}
