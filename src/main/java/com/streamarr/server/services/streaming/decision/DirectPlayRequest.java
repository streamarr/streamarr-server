package com.streamarr.server.services.streaming.decision;

import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * What the direct-play decision reads. {@code startsSubtitleRendition}: the stream session starts a
 * subtitle rendition, which only HLS serves; {@code namesASubtitleTrack}: the viewer named the
 * selected track, which replaces every forced track (ADR 0097).
 */
@Builder
public record DirectPlayRequest(
    @NonNull MediaProbe source,
    @NonNull ClientCapabilityDeclaration capabilityDeclaration,
    @NonNull VideoFormatConstraint videoFormatConstraint,
    @NonNull ViewerLimits viewerLimits,
    boolean startsSubtitleRendition,
    boolean namesASubtitleTrack,
    @NonNull Optional<StreamInfo> selectedSubtitle,
    @NonNull SubtitlePreferenceMode subtitleMode) {

  // Lombok builder defaults — its generated setters assign them
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class DirectPlayRequestBuilder {
    private Optional<StreamInfo> selectedSubtitle = Optional.empty();
    private SubtitlePreferenceMode subtitleMode = SubtitlePreferenceMode.FORCED;
  }
}
