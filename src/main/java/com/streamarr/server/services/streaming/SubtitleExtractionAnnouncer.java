package com.streamarr.server.services.streaming;

import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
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
  private final Map<UUID, Notice> lastNoticeByPlaybackSession = new HashMap<>();

  /** The stream session of a playback session that the announcer last read the store for. */
  private record Notice(UUID streamSessionId, boolean told) {}

  @EventListener
  public synchronized void onSubtitleExtractionFinished(
      @NonNull SubtitleExtractionFinishedEvent event) {
    playbackSessions.activity().stream()
        .filter(activity -> activity.mediaFileId().equals(event.mediaFileId()))
        .forEach(this::tellOnce);
  }

  // A stream session can read the store before the extraction is stored and become the current
  // one after the completion was announced, so each one is also checked when it becomes current.
  @EventListener
  public synchronized void onPlaybackSessionChanged(@NonNull PlaybackSessionChangedEvent event) {
    var activity = playbackSessions.activity(event.playbackSessionId());
    if (activity.isEmpty()) {
      lastNoticeByPlaybackSession.remove(event.playbackSessionId());
      return;
    }

    var last = lastNoticeByPlaybackSession.get(event.playbackSessionId());
    var currentId = activity.get().currentFormatAttempt().streamSessionId();
    if (last == null || !last.streamSessionId().equals(currentId)) {
      tellOnce(activity.get());
    }
  }

  private void tellOnce(PlaybackSessionActivity activity) {
    // Only a stream session that named no extraction when it started gains tracks from this one.
    if (!(activity.currentFormatAttempt() instanceof PlaybackFormatAttempt.Ready(var session))
        || session.getSubtitles().attemptId().isPresent()) {
      return;
    }

    var told = new Notice(session.getSessionId(), true);
    if (told.equals(lastNoticeByPlaybackSession.get(activity.playbackSessionId()))) {
      return;
    }

    if (replacementTracks.of(session).isEmpty()) {
      lastNoticeByPlaybackSession.put(
          activity.playbackSessionId(), new Notice(session.getSessionId(), false));
      return;
    }

    lastNoticeByPlaybackSession.put(activity.playbackSessionId(), told);
    eventPublisher.publishEvent(
        new PlaybackSubtitleExtractionFinishedEvent(
            activity.playbackSessionId(), session.getSessionId()));
  }
}
