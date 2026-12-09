package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamInfo;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * What the direct-play decision reads: the source, the declaration, the format attempt and the
 * subtitle track that the viewer selected, if any. {@code startsSubtitleRendition}: the stream
 * session starts a subtitle rendition, which only HLS serves.
 */
@Builder(toBuilder = true)
public record DirectPlayRequest(
    @NonNull MediaProbe source,
    @NonNull ClientCapabilityDeclaration capabilityDeclaration,
    @NonNull VideoFormatConstraint videoFormatConstraint,
    @NonNull ViewerLimits viewerLimits,
    boolean startsSubtitleRendition,
    @NonNull Optional<StreamInfo> selectedSubtitle) {

  /** The direct-play request of a stream session that starts on {@code probe}. */
  public static DirectPlayRequest of(
      @NonNull CreateStreamSessionCommand command, @NonNull MediaProbe probe) {
    return DirectPlayRequest.builder()
        .source(probe)
        .capabilityDeclaration(command.capabilityDeclaration())
        .videoFormatConstraint(command.videoFormatConstraint())
        .viewerLimits(ViewerLimits.of(command.options()))
        .selectedSubtitle(selectedSubtitle(command, probe))
        .build();
  }

  private static Optional<StreamInfo> selectedSubtitle(
      CreateStreamSessionCommand command, MediaProbe probe) {
    return switch (command.subtitleTrackChoice()) {
      case SubtitleTrackChoice.AtPosition(var position) -> probe.subtitleTrackAt(position);
      case SubtitleTrackChoice.LanguagePreferences _, SubtitleTrackChoice.Off _ -> Optional.empty();
    };
  }

  // Lombok builder default — its generated setter assigns it
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class DirectPlayRequestBuilder {
    private Optional<StreamInfo> selectedSubtitle = Optional.empty();
  }
}
