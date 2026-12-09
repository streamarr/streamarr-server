package com.streamarr.server.domain.streaming;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;

/**
 * The smallest layout of a codec's layout list that keeps every speaker FFmpeg decodes, a side pair
 * and a back pair counting as one surround pair, or ADR 0105's downmix layout for the list.
 */
final class SpeakerKeepingLayouts {

  private static final int MOST_CHANNELS_DOWNMIXED_TO_STEREO = 4;

  private final List<ChannelLayout> layouts;

  private SpeakerKeepingLayouts(List<ChannelLayout> layouts) {
    this.layouts = layouts;
  }

  static SpeakerKeepingLayouts of(@NonNull List<ChannelLayout> layouts) {
    return new SpeakerKeepingLayouts(layouts);
  }

  /** The smallest layout that keeps every speaker of the track, or empty when none does. */
  Optional<ChannelLayout> keepingEverySpeaker(Set<Speaker> track) {
    return layouts.stream().filter(layout -> keepsEverySpeaker(track, layout)).findFirst();
  }

  /** ADR 0105's layout for an encode that downmixes a track to this many channels. */
  ChannelLayout downmixLayout(int channels) {
    if (channels <= 1) {
      return ChannelLayout.MONO;
    }

    if (channels <= MOST_CHANNELS_DOWNMIXED_TO_STEREO) {
      return ChannelLayout.STEREO;
    }

    return layouts.get(Math.min(channels, layouts.size()) - 1);
  }

  private static boolean keepsEverySpeaker(Set<Speaker> track, ChannelLayout layout) {
    var kept = SpeakerLayouts.of(layout);
    return track.stream()
        .allMatch(speaker -> kept.contains(speaker) || renamedIntoItsPartner(speaker, track, kept));
  }

  private static boolean renamedIntoItsPartner(
      Speaker speaker, Set<Speaker> track, Set<Speaker> kept) {
    return speaker
        .surroundPartner()
        .filter(partner -> kept.contains(partner) && !track.contains(partner))
        .isPresent();
  }
}
