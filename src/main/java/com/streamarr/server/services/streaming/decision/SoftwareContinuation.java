package com.streamarr.server.services.streaming.decision;

import com.streamarr.server.domain.streaming.EncodeFormat;
import lombok.NonNull;

/**
 * The encode that a stream session continues on a software encoder after its hardware encoder
 * failed (ADR 0100): the codec family and the format of the failed encode.
 */
public record SoftwareContinuation(@NonNull String codecFamily, @NonNull EncodeFormat format) {

  /**
   * Whether the continuation may encode {@code candidate}: the failed encode's own format, or 8-bit
   * SDR after a 10-bit SDR encode, which keeps its range (ADR 0100).
   */
  public boolean mayEncode(@NonNull EncodeFormat candidate) {
    return candidate.equals(format)
        || (format.equals(EncodeFormat.SDR_10_BIT) && candidate.equals(EncodeFormat.SDR_8_BIT));
  }
}
