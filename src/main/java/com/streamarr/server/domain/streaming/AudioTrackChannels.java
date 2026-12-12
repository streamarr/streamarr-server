package com.streamarr.server.domain.streaming;

import java.util.Optional;
import java.util.OptionalInt;
import lombok.NonNull;

/**
 * An audio track's channel count and its channel layout as ffprobe names it, such as {@code 7.0}.
 * The layout is empty when the probe stored none (ADR 0050).
 */
public record AudioTrackChannels(int count, @NonNull Optional<String> layout) {

  private static final int STEREO = 2;

  /**
   * The first audio stream's channels. A probe that reports no channel count, or zero, says no more
   * than a stereo track would.
   */
  public static AudioTrackChannels of(@NonNull MediaProbe source) {
    return of(source.audioChannels(), source.audioChannelLayout());
  }

  public static AudioTrackChannels of(@NonNull StreamInfo stream) {
    return of(
        stream.channels(), stream.audioProperties().flatMap(AudioStreamProperties::channelLayout));
  }

  private static AudioTrackChannels of(OptionalInt channels, Optional<String> layout) {
    var count = channels.orElse(STEREO);
    if (count <= 0) {
      count = STEREO;
    }

    return new AudioTrackChannels(count, layout);
  }
}
