package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.services.mutation.Outcome;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Switches a playback session to a subtitle track that its stream session does not play (ADR 0097):
 * a stream session that serves the stored text track, or draws the chosen image track into the
 * video, replaces it.
 */
@Service
@RequiredArgsConstructor
public class SubtitleTrackSwitcher {

  private final PlaybackSessionService playbackSessions;
  private final ReplacementSubtitleTracks replacementTracks;

  /**
   * Replaces the named stream session unless it plays the chosen track already, and turns subtitles
   * off when the position is empty. A negative position, or a position that holds neither an image
   * track nor an extracted text track, is refused.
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
      return playbackSessions.switchSubtitleTrack(command);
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

    return switchToTrackAt(command, snapshot.get(), session);
  }

  private Outcome<PlaybackSessionSnapshot, SubtitleTrackSwitchRejection> switchToTrackAt(
      SwitchPlaybackSubtitleTrackCommand command,
      PlaybackSessionSnapshot snapshot,
      StreamSession session) {
    var position = command.subtitleTrackPosition().getAsInt();
    var imageTrack = session.getMediaProbe().burnedInSubtitleAt(position);
    if (imageTrack.isPresent() && imageTrack.equals(session.getBurnedInSubtitle())) {
      return Outcome.accepted(snapshot);
    }

    if (imageTrack.isPresent()
        || replacementTracks.of(session).stream().anyMatch(track -> track.position() == position)) {
      return playbackSessions.switchSubtitleTrack(command);
    }

    if (!serves(session, position)) {
      return Outcome.rejected(new SubtitleTrackSwitchRejection.SubtitleTrackNotExtracted());
    }

    // A stream session that draws an image track into the video would go on drawing it.
    if (session.getBurnedInSubtitle().isPresent()) {
      return playbackSessions.switchSubtitleTrack(command);
    }

    return Outcome.accepted(snapshot);
  }

  private static boolean serves(StreamSession session, int position) {
    return session.getSubtitles().renditions().stream()
        .map(SubtitleRendition::position)
        .anyMatch(served -> served == position);
  }
}
