package com.streamarr.server.services.playbackreport;

import com.streamarr.server.repositories.playbackreport.PlaybackReportRepository;
import com.streamarr.server.services.events.auth.ProfileDeletionEvent;
import com.streamarr.server.services.playbackreport.events.PlaybackReportsChangedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Announces the playback reports that the database deletes together with their Profile. */
@Component
@RequiredArgsConstructor
public class DeletedProfileReports {

  private final PlaybackReportRepository playbackReportRepository;
  private final ApplicationEventPublisher events;

  @EventListener
  public void onProfileDeletion(ProfileDeletionEvent event) {
    var playbackReportIds = playbackReportRepository.findIdsByProfileId(event.profileId());
    if (!playbackReportIds.isEmpty()) {
      events.publishEvent(new PlaybackReportsChangedEvent(playbackReportIds));
    }
  }
}
