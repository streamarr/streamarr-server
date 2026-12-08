package com.streamarr.server.domain.streaming;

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

  private WrittenBitDepth() {}

  static int of(@NonNull StreamInfo stream) {
    throw new UnsupportedOperationException(
        "streamarr/streamarr-server#503: the written bit depth is not implemented yet");
  }
}
