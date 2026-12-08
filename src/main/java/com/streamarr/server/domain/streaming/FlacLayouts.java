package com.streamarr.server.domain.streaming;

import java.util.List;
import java.util.Set;
import lombok.NonNull;

/**
 * The layout that a FLAC encode writes for a track (ADR 0043, ADR 0105): of FLAC's layouts, mono,
 * stereo, {@code 3.0}, {@code quad}, {@code 5.0(side)}, {@code 5.1(side)}, {@code 6.1} and {@code
 * 7.1}, the one with the fewest channels among those that keep the most of the speakers in which
 * FFmpeg decodes the track.
 *
 * <p>A layout keeps a speaker that it names. A side pair and a back pair are one surround pair, so
 * it also keeps a surround speaker whose partner it names when the track lacks that partner; the
 * worker renames the pair. A larger layout that keeps every speaker pads the others with silence,
 * so {@code 2.1} becomes {@code 5.1(side)} and {@code hexagonal} becomes {@code 6.1}. The worker
 * downmixes the speakers that a layout does not keep with ADR 0105's matrix, such as the
 * front-of-centre pair of {@code 7.1(wide)} into the front pair of {@code 5.1(side)}. A track of
 * two or more channels keeps at least two, so a pair that no FLAC layout holds, such as {@code
 * binaural} or a stereo {@code downmix}, stays a pair. A track in which FFmpeg names no speakers
 * takes FLAC's layout of its channel count, up to {@code 7.1}.
 */
final class FlacLayouts {

  // Fewest channels first.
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
  private static final int PAIR = 2;

  private FlacLayouts() {}

  static ChannelLayout of(@NonNull AudioTrackChannels track) {
    return SpeakerLayouts.decodedSpeakers(track)
        .map(FlacLayouts::keepingTheMostSpeakers)
        .orElseGet(() -> LAYOUTS.get(Math.clamp(track.count(), 1, LAYOUTS.size()) - 1));
  }

  private static ChannelLayout keepingTheMostSpeakers(Set<Speaker> track) {
    var fewestChannels = Math.min(track.size(), PAIR);
    return LAYOUTS.stream()
        .filter(layout -> layout.getChannels() >= fewestChannels)
        .reduce(
            (best, larger) ->
                keptSpeakers(track, larger) > keptSpeakers(track, best) ? larger : best)
        .orElseThrow();
  }

  private static long keptSpeakers(Set<Speaker> track, ChannelLayout layout) {
    var flac = SpeakerLayouts.of(layout);
    return track.stream()
        .filter(speaker -> flac.contains(speaker) || renamedIntoItsPartner(speaker, track, flac))
        .count();
  }

  private static boolean renamedIntoItsPartner(
      Speaker speaker, Set<Speaker> track, Set<Speaker> flac) {
    return speaker
        .surroundPartner()
        .filter(partner -> flac.contains(partner) && !track.contains(partner))
        .isPresent();
  }
}
