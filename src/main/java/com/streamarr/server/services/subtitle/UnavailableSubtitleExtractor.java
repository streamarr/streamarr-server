package com.streamarr.server.services.subtitle;

import java.util.Optional;
import org.springframework.stereotype.Component;

/** Stands in until workers take subtitle extraction attempts: no worker ever has capacity. */
@Component
public class UnavailableSubtitleExtractor implements SubtitleExtractor {

  @Override
  public boolean hasFreeCapacity() {
    return false;
  }

  @Override
  public Optional<SubtitleExtractionAttemptEnd> extract(SubtitleExtractionAttempt attempt) {
    return Optional.empty();
  }
}
