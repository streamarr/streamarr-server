package com.streamarr.server.domain.streaming;

import java.util.Set;

/**
 * The samples that a FLAC encode writes: the source's sample rate, which the encode keeps, at the
 * written bit depth of 16 or 24 bits. A FLAC encode has no target bitrate, so its count comes from
 * these samples (#503).
 */
public record WrittenSamples(int sampleRateHz, int bitDepth) {

  private static final Set<Integer> BIT_DEPTHS = Set.of(16, 24);
  // The worker's FLAC frames hold the sample rate ÷ 20 samples, rounded down (#503).
  private static final int FLAC_FRAMES_PER_SECOND = 20;
  // A FLAC encode that the server has not measured counts 65 % of its PCM bitrate (#503).
  private static final long UNMEASURED_PERCENT_OF_PCM = 65;
  private static final long PERCENT = 100;

  public WrittenSamples {
    if (!holdsAFlacFrame(sampleRateHz)) {
      throw new IllegalArgumentException(
          "A FLAC encode writes at least one sample in each of its frames");
    }

    if (!BIT_DEPTHS.contains(bitDepth)) {
      throw new IllegalArgumentException("A FLAC encode writes 16 or 24 bits");
    }
  }

  /** Whether a FLAC frame at this sample rate holds at least one sample. */
  public static boolean holdsAFlacFrame(int sampleRateHz) {
    return sampleRateHz >= FLAC_FRAMES_PER_SECOND;
  }

  /** The PCM bitrate of this many channels of these samples: rate × depth × channels. */
  public long pcmBitrate(int channels) {
    return (long) sampleRateHz * bitDepth * channels;
  }

  /** 65 % of the PCM bitrate of this many channels, rounded up (#503). */
  public long unmeasuredBitrate(int channels) {
    return Math.ceilDiv(pcmBitrate(channels) * UNMEASURED_PERCENT_OF_PCM, PERCENT);
  }

  /** The samples in each FLAC frame that the worker writes. */
  public int flacFrameSamples() {
    return sampleRateHz / FLAC_FRAMES_PER_SECOND;
  }
}
