package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;

/**
 * Reports each stored media segment to the owner of the variant's running job attempt, and then to
 * {@link JobAttemptPauser}, which asks that owner for the job attempt's lead (ADR 0044). It takes
 * no session mutex, so an upload never waits for a request of its stream session.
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
