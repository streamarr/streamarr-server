package com.streamarr.server.domain.streaming;

import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;
import lombok.Builder;
import lombok.NonNull;

/**
 * An image subtitle track that a viewer can select. {@code position} counts as {@link
 * MediaProbe#subtitleTrackAt} counts. {@code name} follows the naming rule among the file's image
 * tracks (ADR 0114), which leaves an SDH track's SDH token to {@code hearingImpaired}.
 */
@Builder
public record ImageSubtitleTrack(
    int position,
    @NonNull String name,
    @NonNull ImageSubtitleFormat format,
    @NonNull Optional<String> language,
    boolean forced,
    boolean hearingImpaired) {

  /** The file's image subtitle tracks in stream order; empty when the file holds none. */
  public static List<ImageSubtitleTrack> allOf(@NonNull MediaProbe probe) {
    var subtitleTracks = probe.subtitleTracksInStreamOrder();
    var positions =
        IntStream.range(0, subtitleTracks.size())
            .filter(position -> BurnedInSubtitle.of(subtitleTracks.get(position)).isPresent())
            .boxed()
            .toList();
    var names =
        RenditionNames.forSubtitleTracks(positions.stream().map(subtitleTracks::get).toList());
    return IntStream.range(0, positions.size())
        .mapToObj(
            listed -> {
              var position = positions.get(listed);
              return track(position, subtitleTracks.get(position), names.get(listed));
            })
        .toList();
  }

  private static ImageSubtitleTrack track(int position, StreamInfo stream, RenditionName name) {
    return ImageSubtitleTrack.builder()
        .position(position)
        .name(name.name())
        .format(BurnedInSubtitle.of(stream).orElseThrow().format())
        .language(stream.language())
        .forced(stream.isForced())
        .hearingImpaired(
            name.characteristics().contains(RenditionCharacteristic.TRANSCRIBES_SPOKEN_DIALOG))
        .build();
  }
}
