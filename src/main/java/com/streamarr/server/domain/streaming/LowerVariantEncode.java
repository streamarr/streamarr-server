package com.streamarr.server.domain.streaming;

import lombok.NonNull;

/**
 * The encode that every lower variant beside a copy runs in Auto (ADR 0050). Its codec profile
 * holds its format's bit depth, so H.265 Main 10 never pairs with 8 bits (#58). It runs on a
 * software encoder after a hardware encoder of its codec family failed (ADR 0086).
 */
public record LowerVariantEncode(
    @NonNull EncodeCodecProfile codecProfile,
    @NonNull EncodeFormat format,
    boolean softwareEncoder) {

  public LowerVariantEncode {
    if (!codecProfile.holdsBitDepth(format.bitDepth())) {
      throw new IllegalArgumentException(
          "A lower variant's codec profile must hold the bit depth of its encode format");
    }
  }

  /** The encode on any encoder of its codec family. */
  public LowerVariantEncode(EncodeCodecProfile codecProfile, EncodeFormat format) {
    this(codecProfile, format, false);
  }
}
