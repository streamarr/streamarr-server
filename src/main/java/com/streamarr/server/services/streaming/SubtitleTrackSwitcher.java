package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.services.mutation.Outcome;
import java.util.OptionalInt;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Switches a playback session to a subtitle track that its stream session does not serve (ADR
 * 0097): a stream session that serves the media file's stored subtitle extraction replaces it.
 */
@Service
@RequiredArgsConstructor
public class SubtitleTrackSwitcher {

  private final PlaybackSessionService playbackSessions;
  private final ReplacementSubtitleTracks replacementTracks;

  /**
   * Replaces the named stream session when a replacement would serve the chosen track. The playback
   * session stays as it is when the named stream session is not its current one, already serves the
   * track, or would gain no track. A negative position or a track in no extraction is refused.
   */
  public Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection> switchSubtitleTrack(
      @NonNull SwitchPlaybackSubtitleTrackCommand command) {
    // Creating the replacement refuses this position too, but only after an encode ended for it.
    if (command.position().isNegative()) {
      return Outcome.rejected(
          new SubtitleTrackSwitchRejection.StreamSessionRefused(
              new CreateStreamSessionRejection.StartPositionOutOfRange()));
    }

    var snapshot =
        playbackSessions.access(
            PlaybackSessionRequest.builder()
                .playbackSessionId(command.playbackSessionId())
                .identity(command.identity())
                .build());
    if (snapshot.isEmpty()) {
      return Outcome.rejected(new SubtitleTrackSwitchRejection.PlaybackSessionClosed());
    }

    if (!(snapshot.get().currentFormatAttempt() instanceof PlaybackFormatAttempt.Ready(var session))
        || !session.getSessionId().equals(command.streamSessionId())) {
      return Outcome.accepted(snapshot.get());
    }

    var chosen = command.subtitleTrackNumber();
    if (replacementServes(session, chosen)) {
      return playbackSessions.switchSubtitleTrack(command);
    }

    if (chosen.isEmpty() || serves(session, chosen.getAsInt())) {
      return Outcome.accepted(snapshot.get());
    }

    return Outcome.rejected(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
  }

  // With no track chosen, the Profile's preferences choose among the tracks of the replacement.
  private boolean replacementServes(StreamSession session, OptionalInt chosen) {
    var gained = replacementTracks.of(session);
    if (chosen.isEmpty()) {
      return !gained.isEmpty();
    }

    return gained.stream().anyMatch(track -> track.trackNumber() == chosen.getAsInt());
  }

  private static boolean serves(StreamSession session, int trackNumber) {
    return session.getSubtitles().renditions().stream()
        .map(SubtitleRendition::trackNumber)
        .anyMatch(number -> number == trackNumber);
  }
}
