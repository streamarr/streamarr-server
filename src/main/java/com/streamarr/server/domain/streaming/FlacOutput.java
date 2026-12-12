package com.streamarr.server.domain.streaming;

import java.util.Optional;
import lombok.NonNull;

/** The audio samples and layout whose FLAC frames the worker measures (ADR 0054). */
public record FlacOutput(@NonNull ChannelLayout channelLayout, @NonNull WrittenSamples samples) {

  public static final int MEASUREMENT_VERSION = 3;

  /** The encode measured for this stream without a client's channel or frame limits. */
  public static Optional<FlacOutput> forScan(@NonNull StreamInfo stream) {
    var track = AudioTrackChannels.of(stream);
    return HlsAudioEncodes.writtenSamplesOf(stream)
        .map(samples -> new FlacOutput(FlacLayouts.of(track), samples));
  }

  public FlacOutput {
    if (!FlacLayouts.supports(channelLayout)) {
      throw new IllegalArgumentException("Unsupported FLAC channel layout");
    }
  }
}
