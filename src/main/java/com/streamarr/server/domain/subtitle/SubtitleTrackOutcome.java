package com.streamarr.server.domain.subtitle;

import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.NonNull;

/** What a subtitle extraction made of one track (ADR 0113). */
public sealed interface SubtitleTrackOutcome {

  /**
   * The track's WebVTT document holds {@code cueCount} cues, possibly none, and lacks the source
   * lines that {@code lostLines} counts by reason, keeping only counts above 0; a damaged track. A
   * SubRip, ASS or SSA track also has an original document in {@code originalDocument}'s format.
   */
  @Builder
  record Extracted(
      long cueCount,
      @NonNull Map<LostLineReason, Long> lostLines,
      @NonNull Optional<OriginalDocumentFormat> originalDocument)
      implements SubtitleTrackOutcome {

    public Extracted {
      lostLines.forEach(Extracted::requireCount);
      lostLines =
          lostLines.entrySet().stream()
              .filter(lost -> lost.getValue() > 0)
              .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private static void requireCount(LostLineReason reason, long count) {
      if (count < 0) {
        throw new NegativeLostLineCountException(reason, count);
      }
    }

    // Lombok skips its own builder() because this one exists.
    public static ExtractedBuilder builder() {
      return new ExtractedBuilder().lostLines(Map.of()).originalDocument(Optional.empty());
    }
  }

  record Failed(@NonNull SubtitleTrackFailureReason reason) implements SubtitleTrackOutcome {}
}
