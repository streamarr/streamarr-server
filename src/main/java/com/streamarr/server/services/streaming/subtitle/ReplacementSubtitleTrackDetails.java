package com.streamarr.server.services.streaming.subtitle;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.services.streaming.ReplacementSubtitleTracks;
import com.streamarr.server.services.streaming.StreamSessionDetails;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * The text tracks that a replacement stream session can serve, as the viewer reads them, with the
 * track that the Profile's language preferences prefer (ADR 0096, ADR 0097).
 */
@Service
@RequiredArgsConstructor
public class ReplacementSubtitleTrackDetails {

  private final ReplacementSubtitleTracks replacementTracks;
  private final PreferredSubtitleTrack preferredSubtitleTrack;

  public List<StreamSessionDetails.ReplacementSubtitleTrack> of(@NonNull StreamSession session) {
    var tracks = replacementTracks.of(session);
    var preferred = preferredSubtitleTrack.positionAmong(session, tracks);
    return tracks.stream()
        .map(
            track ->
                StreamSessionDetails.ReplacementSubtitleTrack.builder()
                    .position(track.position())
                    .name(track.name().name())
                    .language(track.languageTag())
                    .forced(track.forced())
                    .preferred(preferred.isPresent() && track.position() == preferred.getAsInt())
                    .build())
        .toList();
  }
}
