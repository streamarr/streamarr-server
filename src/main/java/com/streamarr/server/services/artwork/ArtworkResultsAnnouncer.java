package com.streamarr.server.services.artwork;

import com.streamarr.server.services.artwork.events.ArtworkResultsStoredEvent;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/** Tells the waits for a target's primary artwork that the target's results have committed. */
@Slf4j
@Component
@RequiredArgsConstructor
public class ArtworkResultsAnnouncer {

  static final String FAILURES_METRIC = "streamarr.artwork.result_announcement_failures";

  private final ApplicationEventPublisher events;
  private final MeterRegistry meterRegistry;

  // The results have committed, so a failed listener must not undo the write or stop the cleanup
  // that follows; a wait still finds the results at its next full read.
  void announceStoredResults(UUID targetId) {
    try {
      events.publishEvent(new ArtworkResultsStoredEvent(targetId));
    } catch (RuntimeException e) {
      meterRegistry.counter(FAILURES_METRIC).increment();
      log.warn("Could not announce the stored artwork results of {}", targetId, e);
    }
  }
}
