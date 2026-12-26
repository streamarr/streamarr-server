package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;

/**
 * Reports each stored media segment to the owner of the variant's running job attempt, which takes
 * no lock.
 */
@RequiredArgsConstructor
public class MediaSegmentPublicationListener {

  @NonNull private final RuntimeStreamSessionRegistry runtimeRegistry;

  @EventListener
  public void onMediaSegmentPublished(@NonNull MediaSegmentPublishedEvent event) {
    runtimeRegistry
        .find(event.registration())
        .map(session -> session.runningJobAttempt(event.variantLabel()))
        .ifPresent(owner -> owner.mediaSegmentStored(event.jobAttemptId(), event.segmentIndex()));
  }
}
