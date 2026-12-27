package com.streamarr.server.domain.playbackreport;

import java.util.Arrays;
import java.util.HexFormat;
import lombok.NonNull;

/**
 * What the server decided for the reported playback, as the encoded message that a report stores.
 * Only the service that wrote it reads it.
 */
public record DecidedPlaybackMessage(byte @NonNull [] encoded) {

  @Override
  public boolean equals(Object other) {
    return other instanceof DecidedPlaybackMessage(var otherEncoded)
        && Arrays.equals(encoded, otherEncoded);
  }

  @Override
  public int hashCode() {
    return Arrays.hashCode(encoded);
  }

  @Override
  public String toString() {
    return HexFormat.of().formatHex(encoded);
  }
}
