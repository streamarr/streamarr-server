package com.streamarr.server.services.streaming.decision;

import static java.util.stream.Collectors.toUnmodifiableSet;

import com.streamarr.server.domain.streaming.EncodeFormat;
import java.util.Set;
import java.util.stream.Stream;
import lombok.NonNull;

/**
 * What failed encodes keep out of a stream session: codec families, and formats in every codec
 * family.
 */
public record ExcludedEncodes(
    @NonNull Set<String> codecFamilies, @NonNull Set<EncodeFormat> formats) {

  public ExcludedEncodes {
    codecFamilies = Set.copyOf(codecFamilies);
    formats = Set.copyOf(formats);
  }

  public static ExcludedEncodes none() {
    return new ExcludedEncodes(Set.of(), Set.of());
  }

  /**
   * A failed 8-bit SDR encode adds its codec family, and any other its format. Auto gives HDR up
   * for SDR (#397) and can still try the codec family in 8-bit SDR.
   */
  public ExcludedEncodes afterAFailed(@NonNull String codecFamily, @NonNull EncodeFormat format) {
    if (format.equals(EncodeFormat.SDR_8_BIT)) {
      return new ExcludedEncodes(with(codecFamilies, codecFamily), formats);
    }

    return new ExcludedEncodes(codecFamilies, with(formats, format));
  }

  private static <T> Set<T> with(Set<T> held, T added) {
    return Stream.concat(held.stream(), Stream.of(added)).collect(toUnmodifiableSet());
  }
}
