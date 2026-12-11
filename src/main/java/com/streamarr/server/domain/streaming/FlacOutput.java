package com.streamarr.server.domain.streaming;

import lombok.NonNull;

/** The audio samples and layout whose FLAC frames the worker measures (ADR 0054). */
public record FlacOutput(@NonNull ChannelLayout channelLayout, @NonNull WrittenSamples samples) {

  public static final int MEASUREMENT_VERSION = 3;

  public FlacOutput {
    if (!FlacLayouts.supports(channelLayout)) {
      throw new IllegalArgumentException("Unsupported FLAC channel layout");
    }
  }
}
