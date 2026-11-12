package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.services.streaming.events.HardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;

/**
 * Tells the playback session when the hardware encoder of the variant that the player requests
 * fails. Any other variant's job attempt has already ended, so that variant stops and the stream
 * session keeps playing (ADR 0044).
 */
@RequiredArgsConstructor
public class HardwareEncoderFailureListener {

  @NonNull private final ProducerLifecycleService producerLifecycle;
  @NonNull private final ApplicationEventPublisher eventPublisher;

  @EventListener
  public void onHardwareEncoderFailed(@NonNull HardwareEncoderFailedEvent event) {
    if (!producerLifecycle.isRequestedVariant(event.registration(), event.variantLabel())) {
      return;
    }

    eventPublisher.publishEvent(
        RequestedVariantHardwareEncoderFailedEvent.builder()
            .registration(event.registration())
            .variantLabel(event.variantLabel())
            .build());
  }
}
