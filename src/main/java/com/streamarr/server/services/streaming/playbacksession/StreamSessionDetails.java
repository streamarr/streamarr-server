package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.PgsDocument;
import com.streamarr.server.domain.streaming.ReplacementAudioTrack;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.domain.subtitle.SubtitleFont;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A stream session as its viewer reads it, with no playback token. Each caller's stream URLs join
 * the signed decisions to that caller's own token, which lasts through {@code mediaEnd}.
 */
@Builder
public record StreamSessionDetails(
    @NonNull UUID id,
    @NonNull UUID ownerProfileId,
    @NonNull Duration mediaEnd,
    @NonNull String signedDecisions,
    @NonNull VideoRange videoRange,
    @NonNull UploadBudgetUse uploadBudgetUse,
    @NonNull Optional<Duration> startPosition,
    @NonNull List<SubtitleTrack> subtitleTracks,
    @NonNull List<PgsDocument> pgsDocuments,
    @NonNull List<Font> fonts,
    @NonNull Optional<AudioSelection> audioSelection,
    @NonNull Delivery delivery) {

  @Override
  public String toString() {
    return "StreamSessionDetails[id=%s, signedDecisions=REDACTED]".formatted(id);
  }

  public static class StreamSessionDetailsBuilder {

    @Override
    public String toString() {
      return "StreamSessionDetailsBuilder[signedDecisions=REDACTED]";
    }
  }

  /** The builder lacks the signed decisions and the upload budget use. */
  static StreamSessionDetailsBuilder builderOf(
      @NonNull StreamSession session, @NonNull OptionalInt chosenAudioTrackPosition) {
    var subtitles = session.getSubtitles();
    return builder()
        .id(session.getStreamSessionId())
        .ownerProfileId(session.getAuthority().profileId())
        .mediaEnd(session.getMediaEnd())
        .videoRange(session.getVideoRange())
        .startPosition(session.getStartPosition())
        .subtitleTracks(subtitles.renditions().stream().map(SubtitleTrack::of).toList())
        .pgsDocuments(subtitles.pgsDocuments())
        .fonts(subtitles.fonts().stream().map(Font::of).toList())
        .audioSelection(audioSelection(session, chosenAudioTrackPosition))
        .delivery(deliveryOf(session));
  }

  private static Optional<AudioSelection> audioSelection(
      StreamSession session, OptionalInt chosenAudioTrackPosition) {
    var chosen = chosenAudioTrackPosition.isPresent();
    var position = chosen ? chosenAudioTrackPosition : session.defaultAudioTrackPosition();
    if (position.isEmpty()) {
      return Optional.empty();
    }

    var track = position.getAsInt();
    return Optional.of(new AudioSelection(track, chosen, session.audioRenditionNameAt(track)));
  }

  private static Delivery deliveryOf(StreamSession session) {
    return switch (session.getDelivery()) {
      case HLS ->
          Hls.builder()
              .transcodeMode(session.getTranscodeDecision().transcodeMode())
              .replacementAudioTracks(session.facts().replacementAudioTracks())
              .normalEnd(session.getNormalEnd())
              .startingSubtitleRendition(
                  session.getStartingSubtitleRendition().map(SubtitleTrack::of))
              .burnedInSubtitleTrackPosition(session.getBurnedInSubtitleTrackPosition())
              .build();
      case DIRECT_PLAY ->
          DirectPlay.builder()
              .sourceContainer(session.getSourceContainer().orElseThrow())
              .audioTrackPosition(session.getDirectPlayAudioTrackPosition())
              .audioTracks(
                  session.getMediaProbe().audioStreamsInStreamOrder().stream()
                      .map(stream -> new AudioTrack(stream.language(), stream.title()))
                      .toList())
              .build();
    };
  }

  public sealed interface Delivery {}

  /** {@code normalEnd} is empty while nothing shows that the media ends before its playlist. */
  @Builder
  public record Hls(
      @NonNull TranscodeMode transcodeMode,
      @NonNull List<ReplacementAudioTrack> replacementAudioTracks,
      @NonNull Optional<Duration> normalEnd,
      @NonNull Optional<SubtitleTrack> startingSubtitleRendition,
      @NonNull OptionalInt burnedInSubtitleTrackPosition)
      implements Delivery {}

  /** The audio tracks follow the file's stream order, so a track's position is its index. */
  @Builder
  public record DirectPlay(
      @NonNull SourceContainer sourceContainer,
      @NonNull OptionalInt audioTrackPosition,
      @NonNull List<AudioTrack> audioTracks)
      implements Delivery {}

  /** A subtitle rendition; {@code number} is its track number in the stream URL. */
  @Builder
  public record SubtitleTrack(
      int number,
      int position,
      @NonNull String name,
      @NonNull Optional<String> language,
      boolean forced,
      @NonNull Optional<OriginalDocumentFormat> originalDocument) {

    static SubtitleTrack of(SubtitleRendition rendition) {
      return builder()
          .number(rendition.trackNumber())
          .position(rendition.position())
          .name(rendition.name().name())
          .language(rendition.languageTag())
          .forced(rendition.forced())
          .originalDocument(rendition.originalDocument())
          .build();
    }
  }

  /** A font attachment; {@code streamIndex} names it in the stream URL. */
  public record Font(
      int streamIndex, @NonNull Optional<String> fileName, @NonNull Optional<String> mediaType) {

    static Font of(SubtitleFont font) {
      return new Font(font.streamIndex(), font.fileName(), font.mediaType());
    }
  }

  public record AudioTrack(@NonNull Optional<String> language, @NonNull Optional<String> title) {}

  /** The audio track that plays, and its HLS rendition NAME when it has one. */
  public record AudioSelection(
      int position, boolean chosenByViewer, @NonNull Optional<String> renditionName) {}

  /** A text track that a replacement stream session can serve (ADR 0097). */
  @Builder
  public record ReplacementSubtitleTrack(
      int position,
      @NonNull String name,
      @NonNull Optional<String> language,
      boolean forced,
      boolean preferred) {}
}
