package com.streamarr.server.domain.streaming;

import static java.util.stream.Collectors.toUnmodifiableSet;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.NonNull;

/**
 * The speakers in which FFmpeg decodes an audio track, read as the worker reads them (ADR 0105):
 * the speakers of the layout that ffprobe names, such as {@code 5.1(side)}, or that ffprobe lists
 * for a layout without a name, such as {@code 3 channels (FL+FR+TFL)}. A track whose layout the
 * probe did not store decodes in FFmpeg's default layout for its channel count.
 */
final class SpeakerLayouts {

  // How ffprobe lists the speakers of a layout that has no name.
  private static final Pattern LISTED_SPEAKERS =
      Pattern.compile("\\d+ channels \\(([A-Z0-9+]+)\\)");

  // FFmpeg 8.1's named layouts as `ffmpeg -layouts` prints them, in the order of libavutil's
  // channel_layout_map, whose first layout of each channel count is FFmpeg's default for it.
  private static final List<NamedLayout> NAMED_LAYOUTS =
      List.of(
          named("mono", "FC"),
          named("stereo", "FL+FR"),
          named("2.1", "FL+FR+LFE"),
          named("3.0", "FL+FR+FC"),
          named("3.0(back)", "FL+FR+BC"),
          named("4.0", "FL+FR+FC+BC"),
          named("quad", "FL+FR+BL+BR"),
          named("quad(side)", "FL+FR+SL+SR"),
          named("3.1", "FL+FR+FC+LFE"),
          named("5.0", "FL+FR+FC+BL+BR"),
          named("5.0(side)", "FL+FR+FC+SL+SR"),
          named("4.1", "FL+FR+FC+LFE+BC"),
          named("5.1", "FL+FR+FC+LFE+BL+BR"),
          named("5.1(side)", "FL+FR+FC+LFE+SL+SR"),
          named("6.0", "FL+FR+FC+BC+SL+SR"),
          named("6.0(front)", "FL+FR+FLC+FRC+SL+SR"),
          named("3.1.2", "FL+FR+FC+LFE+TFL+TFR"),
          named("hexagonal", "FL+FR+FC+BL+BR+BC"),
          named("6.1", "FL+FR+FC+LFE+BC+SL+SR"),
          named("6.1(back)", "FL+FR+FC+LFE+BL+BR+BC"),
          named("6.1(front)", "FL+FR+LFE+FLC+FRC+SL+SR"),
          named("7.0", "FL+FR+FC+BL+BR+SL+SR"),
          named("7.0(front)", "FL+FR+FC+FLC+FRC+SL+SR"),
          named("7.1", "FL+FR+FC+LFE+BL+BR+SL+SR"),
          named("7.1(wide)", "FL+FR+FC+LFE+BL+BR+FLC+FRC"),
          named("7.1(wide-side)", "FL+FR+FC+LFE+FLC+FRC+SL+SR"),
          named("5.1.2", "FL+FR+FC+LFE+SL+SR+TFL+TFR"),
          named("5.1.2(back)", "FL+FR+FC+LFE+BL+BR+TFL+TFR"),
          named("octagonal", "FL+FR+FC+BL+BR+BC+SL+SR"),
          named("cube", "FL+FR+BL+BR+TFL+TFR+TBL+TBR"),
          named("5.1.4", "FL+FR+FC+LFE+SL+SR+TFL+TFR+TBL+TBR"),
          named("7.1.2", "FL+FR+FC+LFE+BL+BR+SL+SR+TFL+TFR"),
          named("7.1.4", "FL+FR+FC+LFE+BL+BR+SL+SR+TFL+TFR+TBL+TBR"),
          named("7.2.3", "FL+FR+FC+LFE+BL+BR+SL+SR+TFL+TFR+TBC+LFE2"),
          named("9.1.4", "FL+FR+FC+LFE+BL+BR+FLC+FRC+SL+SR+TFL+TFR+TBL+TBR"),
          named("9.1.6", "FL+FR+FC+LFE+BL+BR+FLC+FRC+SL+SR+TFL+TFR+TBL+TBR+TSL+TSR"),
          named("hexadecagonal", "FL+FR+FC+BL+BR+BC+SL+SR+TFL+TFC+TFR+TBL+TBC+TBR+WL+WR"),
          named("binaural", "BIL+BIR"),
          named("downmix", "DL+DR"),
          named(
              "22.2",
              "FL+FR+FC+LFE+BL+BR+FLC+FRC+BC+SL+SR+TC+TFL+TFC+TFR+TBL+TBC+TBR+LFE2+TSL+TSR+BFC"
                  + "+BFL+BFR"));

  private SpeakerLayouts() {}

  /**
   * The speakers in which FFmpeg decodes the track. Empty when FFmpeg names no speaker for one of
   * the track's channels, as in an ambisonic layout or a user channel, or when the probe stored no
   * layout and FFmpeg has no default layout of that many channels.
   */
  static Optional<Set<Speaker>> decodedSpeakers(@NonNull AudioTrackChannels track) {
    return track
        .layout()
        .map(SpeakerLayouts::speakersOf)
        .orElseGet(() -> defaultSpeakers(track.count()));
  }

  /** The speakers of an encode's output layout; FFmpeg names every {@link ChannelLayout}. */
  static Set<Speaker> of(@NonNull ChannelLayout layout) {
    return namedSpeakers(layout.getFfmpegName()).orElseThrow();
  }

  private static Optional<Set<Speaker>> speakersOf(String layout) {
    var named = namedSpeakers(layout);
    if (named.isPresent()) {
      return named;
    }

    var listed = LISTED_SPEAKERS.matcher(layout);
    if (!listed.matches()) {
      return Optional.empty();
    }

    return speakers(listed.group(1));
  }

  private static Optional<Set<Speaker>> namedSpeakers(String name) {
    return NAMED_LAYOUTS.stream()
        .filter(layout -> layout.name().equals(name))
        .findFirst()
        .map(NamedLayout::speakers);
  }

  private static Optional<Set<Speaker>> defaultSpeakers(int channels) {
    return NAMED_LAYOUTS.stream()
        .filter(layout -> layout.speakers().size() == channels)
        .findFirst()
        .map(NamedLayout::speakers);
  }

  private static Optional<Set<Speaker>> speakers(String joinedNames) {
    var names = joinedNames.split("\\+");
    if (!Arrays.stream(names).allMatch(SpeakerLayouts::isSpeaker)) {
      return Optional.empty();
    }

    return Optional.of(Arrays.stream(names).map(Speaker::valueOf).collect(toUnmodifiableSet()));
  }

  private static boolean isSpeaker(String name) {
    return Arrays.stream(Speaker.values()).anyMatch(speaker -> speaker.name().equals(name));
  }

  private static NamedLayout named(String name, String joinedSpeakers) {
    return new NamedLayout(name, speakers(joinedSpeakers).orElseThrow());
  }

  private record NamedLayout(String name, Set<Speaker> speakers) {}
}
