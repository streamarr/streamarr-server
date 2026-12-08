package com.streamarr.server.domain.streaming;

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

  private FlacLayouts() {}

  static ChannelLayout of(@NonNull AudioTrackChannels track) {
    throw new UnsupportedOperationException(
        "streamarr/streamarr-server#503: the FLAC layout table is not implemented yet");
  }
}
