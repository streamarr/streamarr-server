package com.streamarr.server.services.streaming.delivery;

import com.streamarr.server.services.streaming.StoredSegment;
import lombok.NonNull;

/** Terminal outcome of one segment delivery attempt (ADR 0019). */
public sealed interface SegmentDelivery {

  /**
   * The published segment, opened for reading. Whoever receives the delivery closes the segment
   * when its answer ends.
   */
  record Ready(@NonNull StoredSegment segment) implements SegmentDelivery {}

  /**
   * The session — or the requested variant or segment name — was destroyed, never existed, or names
   * nothing the playlist advertises; the request maps to 404.
   */
  record SessionEnded() implements SegmentDelivery {}

  /**
   * No job attempt can produce the segment; maps to 503. Recovery exhausted every eligible target,
   * consulted live (ADR 0019), the variant has no job attempt, a newer request positioned it past
   * the segment, or the segment lies past a short copy while the source still has media.
   */
  record Unrecoverable() implements SegmentDelivery {}

  /** No job attempt will store the segment; the request maps to 404. */
  record PassedOver() implements SegmentDelivery {}

  /**
   * The server shuts down, or the waiting thread was interrupted; the request maps to 503, which a
   * player retries, while a dropped connection ends its playback.
   */
  record Cancelled() implements SegmentDelivery {}
}
