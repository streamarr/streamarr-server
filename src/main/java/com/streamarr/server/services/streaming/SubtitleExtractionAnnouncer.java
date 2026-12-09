package com.streamarr.server.services.streaming;

import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Tells each playback session whose stream session started before its media file's subtitle
 * extraction was stored that the extraction finished (ADR 0097). It tells a stream session once,
 * however often the extraction's completion is replayed.
 */
@Component
@RequiredArgsConstructor
public class SubtitleExtractionAnnouncer {

  private final PlaybackSessionService playbackSessions;
  private final ReplacementSubtitleTracks replacementTracks;
  private final ApplicationEventPublisher eventPublisher;
  private final Set<UUID> toldStreamSessions = new HashSet<>();

  // One completion at a time, so that forgetting the stream sessions that no longer play cannot
  // drop one that another completion told meanwhile.
  @EventListener
  public synchronized void onSubtitleExtractionFinished(
      @NonNull SubtitleExtractionFinishedEvent event) {
    var playing = playbackSessions.activity();
    toldStreamSessions.retainAll(
        playing.stream()
            .map(activity -> activity.currentFormatAttempt().streamSessionId())
            .collect(Collectors.toSet()));
    playing.stream()
        .filter(activity -> activity.mediaFileId().equals(event.mediaFileId()))
        .filter(activity -> gainsTextTracks(activity.currentFormatAttempt()))
        .filter(
            activity -> toldStreamSessions.add(activity.currentFormatAttempt().streamSessionId()))
        .forEach(
            activity ->
                eventPublisher.publishEvent(
                    new PlaybackSubtitleExtractionFinishedEvent(activity.playbackSessionId())));
  }

  // Only a stream session that named no extraction when it started gains tracks from this one.
  private boolean gainsTextTracks(PlaybackFormatAttempt attempt) {
    return attempt instanceof PlaybackFormatAttempt.Ready(var session)
        && session.getSubtitles().attemptId().isEmpty()
        && !replacementTracks.of(session).isEmpty();
  }
}
