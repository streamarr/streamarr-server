package com.streamarr.server.services.streaming.delivery;

import com.streamarr.server.services.streaming.events.RequestedVariantChangedEvent;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;

/**
 * An audio rendition's request waits on the requested variant's job attempt, so a change of that
 * variant must wake it to move its demand (ADR 0043).
 */
@RequiredArgsConstructor
public class AudioRenditionWakeListener {

  @NonNull private final HeldSegmentRequests heldRequests;

  @EventListener
  public void onRequestedVariantChanged(@NonNull RequestedVariantChangedEvent event) {
    heldRequests.wakeAudioRenditions(event.streamSessionId());
  }
}
