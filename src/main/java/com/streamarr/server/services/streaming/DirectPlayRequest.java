package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamInfo;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * What the direct-play decision reads: the source, the declaration, the format attempt, the
 * subtitle track that counts as selected, if any, and the subtitle mode. {@code
 * startsSubtitleRendition}: the stream session starts a subtitle rendition, which only HLS serves.
 */
@Builder
public record DirectPlayRequest(
    @NonNull MediaProbe source,
    @NonNull ClientCapabilityDeclaration capabilityDeclaration,
    @NonNull VideoFormatConstraint videoFormatConstraint,
    @NonNull ViewerLimits viewerLimits,
    boolean startsSubtitleRendition,
    @NonNull Optional<StreamInfo> selectedSubtitle,
    @NonNull SubtitlePreferenceMode subtitleMode) {

  /** The direct-play request of a stream session that starts on {@code media}. */
  static DirectPlayRequest of(
      @NonNull CreateStreamSessionCommand command, @NonNull SessionMedia media) {
    return DirectPlayRequest.builder()
        .source(media.probe())
        .capabilityDeclaration(command.capabilityDeclaration())
        .videoFormatConstraint(command.videoFormatConstraint())
        .viewerLimits(ViewerLimits.of(command.options()))
        .startsSubtitleRendition(media.startingSubtitleRendition().isPresent())
        .selectedSubtitle(media.selectedSubtitle())
        .subtitleMode(media.subtitleMode())
        .build();
  }

  // Lombok builder defaults — its generated setters assign them
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class DirectPlayRequestBuilder {
    private Optional<StreamInfo> selectedSubtitle = Optional.empty();
    private SubtitlePreferenceMode subtitleMode = SubtitlePreferenceMode.FORCED;
  }
}
