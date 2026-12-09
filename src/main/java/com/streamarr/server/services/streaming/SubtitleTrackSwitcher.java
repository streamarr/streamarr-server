package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.services.mutation.Outcome;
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
   * Replaces the named stream session when a replacement serves the chosen position, turns
   * subtitles off when the position is empty, and keeps the stream session otherwise. A negative
   * position or a position that no extraction holds is refused.
   */
  public Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection> switchSubtitleTrack(
      @NonNull SwitchPlaybackSubtitleTrackCommand command) {
    // Creating the replacement refuses this position too, but only after an encode ended for it.
    if (command.position().isNegative()) {
      return Outcome.rejected(
          new SubtitleTrackSwitchRejection.StreamSessionRefused(
              new CreateStreamSessionRejection.StartPositionOutOfRange()));
    }

    if (command.subtitleTrackPosition().isEmpty()) {
      return playbackSessions.turnSubtitlesOff(command);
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

    var position = command.subtitleTrackPosition().getAsInt();
    if (replacementTracks.of(session).stream().anyMatch(track -> track.position() == position)) {
      return playbackSessions.switchSubtitleTrack(command);
    }

    if (serves(session, position)) {
      return Outcome.accepted(snapshot.get());
    }

    return Outcome.rejected(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
  }

  private static boolean serves(StreamSession session, int position) {
    return session.getSubtitles().renditions().stream()
        .map(SubtitleRendition::position)
        .anyMatch(served -> served == position);
  }
}
