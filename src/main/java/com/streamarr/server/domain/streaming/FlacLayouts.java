package com.streamarr.server.domain.streaming;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;

/**
 * The layout that a FLAC encode writes for a track. FLAC's layouts are mono, stereo, {@code 3.0},
 * {@code quad}, {@code 5.0(side)}, {@code 5.1(side)}, {@code 6.1} and {@code 7.1}.
 *
 * <p>The encode writes the smallest of them that keeps every speaker in which FFmpeg decodes the
 * track (ADR 0043). A layout keeps a speaker that it names. A side pair and a back pair are one
 * surround pair, so it also keeps a surround speaker whose partner it names when the track lacks
 * that partner; the worker renames the pair. A larger layout pads the speakers it adds with
 * silence, so {@code 2.1} becomes {@code 5.1(side)} and {@code hexagonal} becomes {@code 6.1}.
 *
 * <p>When no FLAC layout keeps every speaker, or FFmpeg names none of the track's speakers, the
 * worker downmixes with ADR 0105's matrix, and the encode writes ADR 0105's layout for the track's
 * channel count: mono or stereo for 1 or 2 channels, stereo for 3 or 4, FLAC's layout for 5 to 8,
 * and {@code 7.1} for more. So {@code 7.1(wide)} becomes {@code 7.1}.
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
