package com.streamarr.server.graphql.dto;

import com.streamarr.server.services.streaming.playbacksession.StreamSessionDetails;
import java.util.List;
import java.util.function.Supplier;
import lombok.Builder;

/**
 * A stream session as the schema's {@code StreamSession} interface spells it. Each URL carries the
 * playback token, so every record that holds one, and its builder, omits the URL from its text.
 */
public sealed interface StreamSessionDto {

  /**
   * Reads the replacement subtitle tracks, which the server reads only when a client selects them.
   */
  Supplier<List<StreamSessionDetails.ReplacementSubtitleTrack>> replacementSubtitleTrackReader();

  /**
   * {@code mediaEndSeconds} is null while nothing shows that the media ends before its playlist.
   * {@code startPositionSeconds} is null when playback starts at the beginning of the media, and
   * {@code startingSubtitleRendition} when no full subtitle starts.
   */
  @Builder
  record HlsStreamSession(
      String id,
      String streamUrl,
      String transcodeMode,
      String videoRange,
      List<SubtitleTrack> subtitleTracks,
      List<PgsTrack> pgsTracks,
      List<ReplacementAudioTrack> replacementAudioTracks,
      Supplier<List<StreamSessionDetails.ReplacementSubtitleTrack>> replacementSubtitleTrackReader,
      List<Font> fonts,
      Double mediaEndSeconds,
      Double startPositionSeconds,
      SubtitleRendition startingSubtitleRendition,
      Integer burnedInSubtitleTrackPosition,
      String uploadBudgetUse)
      implements StreamSessionDto {

    public static class HlsStreamSessionBuilder {

      @Override
      public String toString() {
        return "HlsStreamSessionBuilder[id=%s, streamUrl=REDACTED]".formatted(id);
      }
    }

    @Override
    public String toString() {
      return "HlsStreamSession[id=%s, streamUrl=REDACTED]".formatted(id);
    }
  }

  /** {@code audioTrackPosition} is null for a file without audio. */
  @Builder
  record DirectPlayStreamSession(
      String id,
      String streamUrl,
      String sourceContainer,
      String videoRange,
      Double startPositionSeconds,
      Integer audioTrackPosition,
      List<AudioTrack> audioTracks,
      List<SubtitleTrack> subtitleTracks,
      List<PgsTrack> pgsTracks,
      Supplier<List<StreamSessionDetails.ReplacementSubtitleTrack>> replacementSubtitleTrackReader,
      List<Font> fonts,
      String uploadBudgetUse)
      implements StreamSessionDto {

    public static class DirectPlayStreamSessionBuilder {

      @Override
      public String toString() {
        return "DirectPlayStreamSessionBuilder[id=%s, streamUrl=REDACTED]".formatted(id);
      }
    }

    @Override
    public String toString() {
      return "DirectPlayStreamSession[id=%s, streamUrl=REDACTED]".formatted(id);
    }
  }

  /**
   * {@code language} is null when the track has none, and {@code originalDocument} when the track
   * has only its WebVTT document.
   */
  @Builder
  record SubtitleTrack(
      int number,
      int position,
      String name,
      String language,
      boolean forced,
      OriginalDocument originalDocument) {}

  record PgsTrack(int position, OriginalDocument originalDocument) {}

  /** {@code language} is null when the track has none. */
  @Builder
  record ReplacementSubtitleTrack(
      int position, String name, String language, boolean forced, boolean preferred) {}

  /** {@code language} is null when the track has none. */
  @Builder
  record ReplacementAudioTrack(
      int position, String name, String language, double mediaEndSeconds) {}

  record OriginalDocument(String format, String url) {

    @Override
    public String toString() {
      return "OriginalDocument[format=%s, url=REDACTED]".formatted(format);
    }
  }

  /** {@code fileName} and {@code mediaType} are null when the media file states none. */
  @Builder
  record Font(String fileName, String mediaType, String url) {

    public static class FontBuilder {

      @Override
      public String toString() {
        return "FontBuilder[fileName=%s, mediaType=%s, url=REDACTED]"
            .formatted(fileName, mediaType);
      }
    }

    @Override
    public String toString() {
      return "Font[fileName=%s, mediaType=%s, url=REDACTED]".formatted(fileName, mediaType);
    }
  }

  /** {@code language} and {@code title} are null when the file gives none. */
  @Builder
  record AudioTrack(int position, String language, String title) {}

  /** A rendition's {@code NAME}, and its {@code LANGUAGE} tag, null when it has none. */
  @Builder
  record SubtitleRendition(String name, String language) {}
}
