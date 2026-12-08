package com.streamarr.server.domain.subtitle;

import java.util.Comparator;
import java.util.List;
import lombok.NonNull;

/**
 * What a subtitle extraction made of a media file: one result for each track and the media file's
 * fonts, or one failure for the whole extraction (ADR 0113).
 */
public sealed interface SubtitleExtractionOutcome {

  /**
   * Holds the tracks in track number order and the fonts in stream index order. A media file
   * without a text track has an extraction without tracks.
   */
  record Extracted(@NonNull List<SubtitleTrackResult> tracks, @NonNull List<SubtitleFont> fonts)
      implements SubtitleExtractionOutcome {

    public Extracted {
      tracks =
          tracks.stream()
              .sorted(Comparator.comparingInt(result -> result.track().trackNumber()))
              .toList();
      fonts = fonts.stream().sorted(Comparator.comparingInt(SubtitleFont::streamIndex)).toList();
    }
  }

  record Failed(@NonNull SubtitleExtractionFailureReason reason)
      implements SubtitleExtractionOutcome {}
}
