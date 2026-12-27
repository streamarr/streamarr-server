package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.services.streaming.SegmentRequest;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * The segment requests of one start of a stream session that have not ended. A request ends without
 * the session mutex.
 */
final class WaitingSegmentRequests {
  private final Set<SegmentRequest> requests = ConcurrentHashMap.newKeySet();

  void add(SegmentRequest request) {
    requests.add(request);
  }

  void remove(SegmentRequest ended) {
    requests.remove(ended);
  }

  /** An audio rendition's request waits for whichever variant the player requests (ADR 0043). */
  Stream<SegmentRequest> forVariant(String label) {
    return requests.stream()
        .filter(request -> request.isAudioRendition() || request.variantLabel().equals(label));
  }
}
