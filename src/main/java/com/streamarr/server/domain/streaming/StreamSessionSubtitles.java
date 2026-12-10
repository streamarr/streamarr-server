package com.streamarr.server.domain.streaming;

import com.streamarr.server.domain.subtitle.SubtitleFont;
import com.streamarr.server.domain.subtitle.SubtitleFontOutcome;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;

/**
 * The subtitle extraction attempt that a stream session reads (ADR 0112), with the text tracks and
 * the fonts that it serves from that attempt. Keeps only the fonts that the attempt delivered. No
 * attempt while no subtitle extraction of the source is stored.
 */
public record StreamSessionSubtitles(
    @NonNull Optional<UUID> attemptId,
    @NonNull List<SubtitleRendition> renditions,
    @NonNull List<SubtitleFont> fonts) {

  public StreamSessionSubtitles {
    renditions = List.copyOf(renditions);
    fonts =
        fonts.stream()
            .filter(font -> font.outcome() instanceof SubtitleFontOutcome.Delivered)
            .toList();
  }

  public static StreamSessionSubtitles none() {
    return new StreamSessionSubtitles(Optional.empty(), List.of(), List.of());
  }

  public static StreamSessionSubtitles of(
      @NonNull UUID attemptId, @NonNull List<SubtitleRendition> renditions) {
    return new StreamSessionSubtitles(Optional.of(attemptId), renditions, List.of());
  }

  /** The same attempt and tracks, with the media file's fonts. */
  public StreamSessionSubtitles withFonts(@NonNull List<SubtitleFont> mediaFileFonts) {
    return new StreamSessionSubtitles(attemptId, renditions, mediaFileFonts);
  }

  /** The font that the attempt delivered from the attachment stream with this index, if any. */
  public Optional<SubtitleFont> findFont(int streamIndex) {
    return fonts.stream().filter(font -> font.streamIndex() == streamIndex).findFirst();
  }

  /** Whether a rendition serves the captions that a video stream carries. */
  public boolean servesVideoStreamCaptions() {
    return renditions.stream().anyMatch(SubtitleRendition::videoStreamCaptions);
  }
}
