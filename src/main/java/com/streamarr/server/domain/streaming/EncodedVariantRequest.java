package com.streamarr.server.domain.streaming;

import lombok.Builder;
import lombok.NonNull;

/**
 * An encoded variant before it is fitted to a capability entry. {@code source} is the displayed
 * picture whose aspect ratio it keeps, and {@code bounds} the largest picture it may take.
 */
@Builder(toBuilder = true)
public record EncodedVariantRequest(
    @NonNull EncodeCodecProfile codecProfile,
    @NonNull PictureSize source,
    @NonNull PictureSize bounds,
    @NonNull Fraction frameRate,
    long bitrate,
    @NonNull EncodeFormat format) {

  // Lombok builder default — its generated setter assigns it
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class EncodedVariantRequestBuilder {
    private EncodeFormat format = EncodeFormat.SDR_8_BIT;
  }
}
