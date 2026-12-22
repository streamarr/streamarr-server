package com.streamarr.server.services.streaming;

import java.nio.ByteBuffer;
import java.util.Optional;
import java.util.UUID;

public interface SegmentStore {

  /**
   * Opens a published segment, or answers empty when the stream session stores no segment under the
   * name. The caller closes the opened segment.
   */
  Optional<StoredSegment> openSegment(UUID sessionId, String segmentName);

  boolean segmentExists(UUID sessionId, String segmentName);

  /**
   * Starts storing a segment. Nothing is readable under the segment's name until the prepared
   * segment is published. The caller closes the prepared segment.
   */
  PreparedSegment prepareSegment(UUID sessionId, String segmentName);

  default SegmentPublication storeSegment(UUID sessionId, String segmentName, byte[] data) {
    try (var prepared = prepareSegment(sessionId, segmentName)) {
      prepared.append(ByteBuffer.wrap(data));
      return prepared.publish();
    }
  }

  /**
   * Ends the stream session and deletes its segments. A segment prepared before the deletion is
   * then refused and never readable, even when the stream session starts again under the same
   * identifier.
   */
  void deleteSession(UUID sessionId);

  interface PreparedSegment extends AutoCloseable {

    /** Writes the segment's next bytes after those already appended. */
    void append(ByteBuffer bytes);

    /**
     * Makes the bytes readable under the segment's name, atomically and once, unless the stream
     * session has ended. Within it, a later media segment succeeds and changes nothing, and a later
     * initialization segment succeeds only with identical bytes.
     */
    SegmentPublication publish();

    @Override
    void close();
  }
}
