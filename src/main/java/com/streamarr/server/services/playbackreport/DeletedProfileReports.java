package com.streamarr.server.services.playbackreport;

import com.streamarr.server.repositories.playbackreport.PlaybackReportRepository;
import com.streamarr.server.services.events.auth.ProfileDeletionEvent;
import com.streamarr.server.services.playbackreport.events.PlaybackReportsChangedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Announces the playback reports that the database deletes together with their Profile, and
 * dismisses the Notifications about them.
 */
@Component
@RequiredArgsConstructor
public class DeletedProfileReports {

  private final PlaybackReportRepository playbackReportRepository;
  private final PlaybackReportNotifications notifications;
  private final ApplicationEventPublisher events;

  @EventListener
  public void onProfileDeletion(ProfileDeletionEvent event) {
    var playbackReportIds = playbackReportRepository.lockIdsByProfileId(event.profileId());
    if (playbackReportIds.isEmpty()) {
      return;
    }

    notifications.reportsDeleted(playbackReportIds);
    events.publishEvent(new PlaybackReportsChangedEvent(playbackReportIds));
  }
}
