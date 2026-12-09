package com.streamarr.server.domain.streaming;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;

/**
 * The layout a FLAC encode writes: the smallest that keeps every speaker FFmpeg decodes, counting a
 * side and a back pair as one pair the worker renames and padding with silence (ADR 0043, ADR
 * 0105), or else ADR 0105's downmix layout for the track's channel count.
 */
final class FlacLayouts {

  // One for each channel count, fewest channels first.
  private static final List<ChannelLayout> LAYOUTS =
      List.of(
          ChannelLayout.MONO,
          ChannelLayout.STEREO,
          ChannelLayout.THREE_POINT_ZERO,
          ChannelLayout.QUAD,
          ChannelLayout.FIVE_POINT_ZERO_SIDE,
          ChannelLayout.FIVE_POINT_ONE_SIDE,
          ChannelLayout.SIX_POINT_ONE,
          ChannelLayout.SEVEN_POINT_ONE);

  private static final int MOST_CHANNELS_DOWNMIXED_TO_STEREO = 4;

  private FlacLayouts() {}

  static ChannelLayout of(@NonNull AudioTrackChannels track) {
    return SpeakerLayouts.decodedSpeakers(track)
        .flatMap(FlacLayouts::keepingEverySpeaker)
        .orElseGet(() -> downmixLayout(track.count()));
  }

  private static Optional<ChannelLayout> keepingEverySpeaker(Set<Speaker> track) {
    return LAYOUTS.stream().filter(layout -> keepsEverySpeaker(track, layout)).findFirst();
  }

  private static boolean keepsEverySpeaker(Set<Speaker> track, ChannelLayout layout) {
    var flac = SpeakerLayouts.of(layout);
    return track.stream()
        .allMatch(speaker -> flac.contains(speaker) || renamedIntoItsPartner(speaker, track, flac));
  }

  private static boolean renamedIntoItsPartner(
      Speaker speaker, Set<Speaker> track, Set<Speaker> flac) {
    return speaker
        .surroundPartner()
        .filter(partner -> flac.contains(partner) && !track.contains(partner))
        .isPresent();
  }

  /** ADR 0105's layout for a FLAC encode that downmixes a track to this many channels. */
  static ChannelLayout downmixLayout(int channels) {
    if (channels <= 1) {
      return ChannelLayout.MONO;
    }

    if (channels <= MOST_CHANNELS_DOWNMIXED_TO_STEREO) {
      return ChannelLayout.STEREO;
    }

    return LAYOUTS.get(Math.min(channels, LAYOUTS.size()) - 1);
  }
}
