package com.streamarr.server.domain.streaming;

import java.util.Set;
import lombok.NonNull;

/**
 * The bit depth, 16 or 24, at which a FLAC encode writes an audio stream (ADR 0043), from probe
 * version 7's bit depth and sample format (ADR 0032).
 *
 * <p>A lossless stream is TrueHD, MLP, FLAC, ALAC, any PCM codec ({@code pcm_*}), or DTS whose
 * profile starts with "DTS-HD MA". Decoded lossy audio writes 16 bits. A lossless stream with
 * floating-point samples ({@code flt}, {@code fltp}, {@code dbl} or {@code dblp}) writes 24 bits.
 * Otherwise a lossless stream of at most 16 bits writes 16, and one of more writes 24. Without a
 * probed bit depth, PCM whose codec name starts with {@code pcm_s16} or {@code pcm_u16} writes 16
 * bits and every other lossless stream 24. The worker applies the same rule when a job names no
 * depth.
 */
final class WrittenBitDepth {

  private static final Set<String> LOSSLESS_CODECS = Set.of("truehd", "mlp", "flac", "alac");
  private static final Set<String> FLOATING_POINT_SAMPLE_FORMATS =
      Set.of("flt", "fltp", "dbl", "dblp");
  private static final String PCM_PREFIX = "pcm_";
  private static final String DTS = "dts";
  private static final String DTS_MASTER_AUDIO = "DTS-HD MA";
  private static final int SIXTEEN_BITS = 16;
  private static final int TWENTY_FOUR_BITS = 24;

  private WrittenBitDepth() {}

  static int of(@NonNull StreamInfo stream) {
    if (!lossless(stream)) {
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

  private static boolean lossless(StreamInfo stream) {
    var codec = stream.codec().orElse("");
    return LOSSLESS_CODECS.contains(codec)
        || codec.startsWith(PCM_PREFIX)
        || (DTS.equals(codec) && masterAudioProfile(stream));
  }

  private static boolean masterAudioProfile(StreamInfo stream) {
    return stream
        .audioProfile()
        .filter(profile -> profile.startsWith(DTS_MASTER_AUDIO))
        .isPresent();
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
