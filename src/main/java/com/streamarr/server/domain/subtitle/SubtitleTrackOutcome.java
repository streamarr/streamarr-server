package com.streamarr.server.domain.subtitle;

import java.util.Map;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/** What a subtitle extraction made of one track (ADR 0113). */
public sealed interface SubtitleTrackOutcome {

  /**
   * The track's WebVTT document holds {@code cueCount} cues, possibly none, and lacks the source
   * lines counted by reason in {@code lostLines}; a track that lost lines is damaged, never failed.
   * A SubRip, ASS or SSA track also has an original document in {@code originalDocument}'s format.
   */
  @Builder
  record Extracted(
      long cueCount,
      @NonNull Map<LostLineReason, Long> lostLines,
      @NonNull Optional<OriginalDocumentFormat> originalDocument)
      implements SubtitleTrackOutcome {

    public Extracted {
      lostLines = Map.copyOf(lostLines);
    }

    public static class ExtractedBuilder {
      private Map<LostLineReason, Long> lostLines = Map.of();
      private Optional<OriginalDocumentFormat> originalDocument = Optional.empty();
    }
  }

  record Failed(@NonNull SubtitleTrackFailureReason reason) implements SubtitleTrackOutcome {}
}
