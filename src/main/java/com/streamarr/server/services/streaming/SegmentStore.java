package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.nio.ByteBuffer;
import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;

/**
 * The stored segments of each stream session. A caller that holds a registration passes it,
 * although the store still finds segments by identifier and cannot tell two starts apart. Of the
 * callers outside tests, only segment delivery holds none and asks by identifier.
 */
public interface SegmentStore {

  /**
   * Opens a published segment, or answers empty when the stream session stores no segment under the
   * name. The caller closes the opened segment.
   */
  Optional<StoredSegment> openSegment(UUID sessionId, String segmentName);

  default Optional<StoredSegment> openSegment(
      @NonNull StreamSessionRegistration registration, String segmentName) {
    return openSegment(registration.streamSessionId(), segmentName);
  }

  boolean segmentExists(UUID sessionId, String segmentName);

  default boolean segmentExists(
      @NonNull StreamSessionRegistration registration, String segmentName) {
    return segmentExists(registration.streamSessionId(), segmentName);
  }

  /**
   * Starts storing a segment. Nothing is readable under the segment's name until the prepared
   * segment is published. The caller closes the prepared segment.
   */
  PreparedSegment prepareSegment(UUID sessionId, String segmentName);

  default PreparedSegment prepareSegment(
      @NonNull StreamSessionRegistration registration, String segmentName) {
    return prepareSegment(registration.streamSessionId(), segmentName);
  }

  default SegmentPublication storeSegment(UUID sessionId, String segmentName, byte[] data) {
    try (var prepared = prepareSegment(sessionId, segmentName)) {
      prepared.append(ByteBuffer.wrap(data));
      return prepared.publish();
    }
  }

  default SegmentPublication storeSegment(
      @NonNull StreamSessionRegistration registration, String segmentName, byte[] data) {
    return storeSegment(registration.streamSessionId(), segmentName, data);
  }

  /**
   * Deletes the stream session's segments. A segment that was prepared before is refused from then
   * on, and no new read finds it, even when the stream session starts again under the same
   * identifier. A segment that is already open stays readable.
   */
  void deleteSession(UUID sessionId);

  default void deleteSession(@NonNull StreamSessionRegistration registration) {
    deleteSession(registration.streamSessionId());
  }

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
