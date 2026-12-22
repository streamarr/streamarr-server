package com.streamarr.server.services.streaming.subtitle;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.streaming.PlaybackLanguagePreferences;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import java.util.List;
import java.util.OptionalInt;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * The replacement subtitle track that the Profile's language preferences would start a stream
 * session on (ADR 0096), which a client switches to once the subtitle extraction finishes.
 */
@Service
@RequiredArgsConstructor
public class PreferredSubtitleTrack {

  private final MediaFileRepository mediaFiles;
  private final PlaybackLanguagePreferences languagePreferences;
  private final PlaybackSessionService playbackSessions;

  /** The position of the preferred track among {@code tracks}, or empty when none applies. */
  public OptionalInt positionAmong(
      @NonNull StreamSession session, @NonNull List<SubtitleRendition> tracks) {
    if (tracks.isEmpty()) {
      return OptionalInt.empty();
    }

    var file = mediaFiles.findById(session.getMediaFileId());
    if (file.isEmpty()) {
      return OptionalInt.empty();
    }

    var preference =
        languagePreferences.languagePreferenceFor(session.getAuthority().profileId(), file.get());
    return new StartingSubtitleRendition(
            tracks, playbackSessions.probeForSubtitlePreference(session))
        .preferredFor(session.getOptions(), preference)
        .map(SubtitleRendition::position)
        .map(OptionalInt::of)
        .orElse(OptionalInt.empty());
  }
}
