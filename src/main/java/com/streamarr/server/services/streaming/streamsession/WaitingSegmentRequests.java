package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.services.streaming.SegmentRequest;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/** The segment requests that wait on one start of a stream session. Safe to use from any thread. */
final class WaitingSegmentRequests {
  private final Set<SegmentRequest> requests = ConcurrentHashMap.newKeySet();

  void add(SegmentRequest waiting) {
    requests.add(waiting);
  }

  void remove(SegmentRequest ended) {
    requests.remove(ended);
  }

  Stream<SegmentRequest> forVariant(String label) {
    return requests.stream().filter(request -> request.variantLabel().equals(label));
  }
}
