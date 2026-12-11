package com.streamarr.server.domain.streaming;

import java.util.List;
import lombok.NonNull;

/**
 * The layout a FLAC encode writes: the smallest that keeps every speaker FFmpeg decodes, counting a
 * side and a back pair as one pair the worker renames and padding with silence (ADR 0043, ADR
 * 0105), or else ADR 0105's downmix layout for the track's channel count.
 */
final class FlacLayouts {

  // One for each channel count, fewest channels first.
  private static final List<ChannelLayout> OUTPUTS =
      List.of(
          ChannelLayout.MONO,
          ChannelLayout.STEREO,
          ChannelLayout.THREE_POINT_ZERO,
          ChannelLayout.QUAD,
          ChannelLayout.FIVE_POINT_ZERO_SIDE,
          ChannelLayout.FIVE_POINT_ONE_SIDE,
          ChannelLayout.SIX_POINT_ONE,
          ChannelLayout.SEVEN_POINT_ONE);
  private static final SpeakerKeepingLayouts LAYOUTS = SpeakerKeepingLayouts.of(OUTPUTS);

  private FlacLayouts() {}

  static boolean supports(ChannelLayout layout) {
    return OUTPUTS.contains(layout);
  }

  static ChannelLayout of(@NonNull AudioTrackChannels track) {
    return SpeakerLayouts.decodedSpeakers(track)
        .flatMap(LAYOUTS::keepingEverySpeaker)
        .orElseGet(() -> downmixLayout(track.count()));
  }

  /** ADR 0105's layout for a FLAC encode that downmixes a track to this many channels. */
  static ChannelLayout downmixLayout(int channels) {
    return LAYOUTS.downmixLayout(channels);
  }
}
