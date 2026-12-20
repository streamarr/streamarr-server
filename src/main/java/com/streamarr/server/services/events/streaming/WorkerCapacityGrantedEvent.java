package com.streamarr.server.services.events.streaming;

import java.util.Set;
import lombok.NonNull;

/** A worker granted or freed capacity of these kinds through a worker session of this instance. */
public record WorkerCapacityGrantedEvent(@NonNull Set<Kind> kinds) {

  public WorkerCapacityGrantedEvent {
    kinds = Set.copyOf(kinds);
  }

  /** A kind of capacity that a worker grants, which one scheduler's claims follow. */
  public enum Kind {
    PROBE,
    KEYFRAME_PACKET_SCAN,
    SUBTITLE_EXTRACTION
  }
}
