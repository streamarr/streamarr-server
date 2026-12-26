package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;

/**
 * Reports each stored media segment to the owner of the variant's running job attempt, which takes
 * no lock. Then it tells {@link JobAttemptPauser}, which takes the pause lock and compares the job
 * attempt's own output with its viewer's position (ADR 0044).
 */
@RequiredArgsConstructor
public class MediaSegmentPublicationListener {

  @NonNull private final RuntimeStreamSessionRegistry runtimeRegistry;
  @NonNull private final JobAttemptPauser jobAttemptPauser;

  @EventListener
  public void onMediaSegmentPublished(@NonNull MediaSegmentPublishedEvent event) {
    runtimeRegistry
        .find(event.registration())
        .map(session -> session.runningJobAttempt(event.variantLabel()))
        .ifPresent(owner -> owner.mediaSegmentStored(event.jobAttemptId(), event.segmentIndex()));
    jobAttemptPauser.mediaSegmentPublished(event);
  }
}
