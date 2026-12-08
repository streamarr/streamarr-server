package com.streamarr.server.domain.streaming;

import java.util.Map;
import java.util.Optional;
import lombok.NonNull;

/**
 * The layout that a FLAC encode writes for a track: the smallest FLAC layout that holds every
 * channel of the track (ADR 0043, ADR 0105).
 *
 * <p>FLAC carries mono, stereo, {@code 3.0}, {@code quad}, {@code 5.0(side)}, {@code 5.1(side)},
 * {@code 6.1} and {@code 7.1}. A side pair and a back pair are one surround pair, so a track in
 * {@code quad(side)}, {@code 5.0} or {@code 5.1} keeps every channel in FLAC's layout of its count,
 * and {@code 6.1(back)} keeps every channel as FLAC's {@code 6.1}. FLAC pads {@code 2.1} and {@code
 * 3.1} to {@code 5.1(side)}, {@code 3.0(back)}, {@code 4.0}, {@code 4.1} and {@code 6.0} to {@code
 * 6.1}, and {@code 7.0} to {@code 7.1}, with silent channels. No FLAC layout holds {@code
 * 7.1(wide)} or {@code 7.1(wide-side)}, so they take ADR 0050's downmix to {@code 7.1}. A track
 * whose layout the probe did not store, or that names another layout, takes FLAC's layout of its
 * channel count, and a track of more than 8 channels takes {@code 7.1}.
 */
final class FlacLayouts {

  private static final Map<String, ChannelLayout> LAYOUTS =
      Map.ofEntries(
          Map.entry("mono", ChannelLayout.MONO),
          Map.entry("stereo", ChannelLayout.STEREO),
          Map.entry("3.0", ChannelLayout.THREE_POINT_ZERO),
          Map.entry("quad", ChannelLayout.QUAD),
          Map.entry("quad(side)", ChannelLayout.QUAD),
          Map.entry("5.0", ChannelLayout.FIVE_POINT_ZERO_SIDE),
          Map.entry("5.0(side)", ChannelLayout.FIVE_POINT_ZERO_SIDE),
          Map.entry("2.1", ChannelLayout.FIVE_POINT_ONE_SIDE),
          Map.entry("3.1", ChannelLayout.FIVE_POINT_ONE_SIDE),
          Map.entry("5.1", ChannelLayout.FIVE_POINT_ONE_SIDE),
          Map.entry("5.1(side)", ChannelLayout.FIVE_POINT_ONE_SIDE),
          Map.entry("3.0(back)", ChannelLayout.SIX_POINT_ONE),
          Map.entry("4.0", ChannelLayout.SIX_POINT_ONE),
          Map.entry("4.1", ChannelLayout.SIX_POINT_ONE),
          Map.entry("6.0", ChannelLayout.SIX_POINT_ONE),
          Map.entry("6.1", ChannelLayout.SIX_POINT_ONE),
          Map.entry("6.1(back)", ChannelLayout.SIX_POINT_ONE),
          Map.entry("7.0", ChannelLayout.SEVEN_POINT_ONE),
          Map.entry("7.1", ChannelLayout.SEVEN_POINT_ONE),
          Map.entry("7.1(wide)", ChannelLayout.SEVEN_POINT_ONE),
          Map.entry("7.1(wide-side)", ChannelLayout.SEVEN_POINT_ONE));

  private FlacLayouts() {}

  static ChannelLayout of(@NonNull AudioTrackChannels track) {
    return track
        .layout()
        .flatMap(name -> Optional.ofNullable(LAYOUTS.get(name)))
        .orElseGet(() -> byChannelCount(track.count()));
  }

  // A track of fewer than 1 channel reads as 1, and FLAC holds no more than 8 channels.
  private static ChannelLayout byChannelCount(int count) {
    return switch (Math.max(count, 1)) {
      case 1 -> ChannelLayout.MONO;
      case 2 -> ChannelLayout.STEREO;
      case 3 -> ChannelLayout.THREE_POINT_ZERO;
      case 4 -> ChannelLayout.QUAD;
      case 5 -> ChannelLayout.FIVE_POINT_ZERO_SIDE;
      case 6 -> ChannelLayout.FIVE_POINT_ONE_SIDE;
      case 7 -> ChannelLayout.SIX_POINT_ONE;
      default -> ChannelLayout.SEVEN_POINT_ONE;
    };
  }
}
