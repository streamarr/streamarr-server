package com.streamarr.server.domain.streaming;

import java.util.Set;

/**
 * The samples that a FLAC or ALAC encode writes: the source's sample rate, which the encode keeps,
 * at the written bit depth of 16 or 24 bits. A FLAC or ALAC encode has no target bitrate, so its
 * count comes from these samples (#503).
 */
public record WrittenSamples(int sampleRateHz, int bitDepth) {

  private static final Set<Integer> BIT_DEPTHS = Set.of(16, 24);
  // The worker's FLAC frames hold the sample rate ÷ 20 samples, rounded down (#503).
  private static final int FLAC_FRAMES_PER_SECOND = 20;
  // A FLAC encode that the server has not measured counts 65 % of its PCM bitrate (#503).
  private static final long UNMEASURED_PERCENT_OF_PCM = 65;
  private static final long PERCENT = 100;
  // FFmpeg's FLAC encoder writes a frame that does not compress as plain samples, and keeps any
  // smaller frame: its flac_get_max_frame_size bounds every frame, with these sizes.
  private static final int FLAC_FRAME_HEADER_BYTES = 16;
  private static final int FLAC_SUBFRAME_HEADER_BITS_BEYOND_DEPTH = 14;
  private static final int FLAC_FRAME_FOOTER_BYTES = 2;
  private static final int STEREO = 2;

  public WrittenSamples {
    if (!holdsAFlacFrame(sampleRateHz)) {
      throw new IllegalArgumentException(
          "A FLAC or ALAC encode writes at least one sample in each of its frames");
    }

    if (!BIT_DEPTHS.contains(bitDepth)) {
      throw new IllegalArgumentException("A FLAC or ALAC encode writes 16 or 24 bits");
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

  /**
   * The largest FLAC frame of this many channels that the worker's FFmpeg writes, in bytes (#503).
   * A stereo frame can store its side channel, whose samples take one more bit.
   */
  public long largestFlacFrameBytes(int channels) {
    var sideChannelBits = channels == STEREO ? 1 : 0;
    var sampleBits = (long) flacFrameSamples() * (channels * bitDepth + sideChannelBits);
    var subframeHeaderBytes =
        channels * ((bitDepth + FLAC_SUBFRAME_HEADER_BITS_BEYOND_DEPTH) / Byte.SIZE);
    return FLAC_FRAME_HEADER_BYTES
        + subframeHeaderBytes
        + Math.ceilDiv(sampleBits, Byte.SIZE)
        + FLAC_FRAME_FOOTER_BYTES;
  }
}
