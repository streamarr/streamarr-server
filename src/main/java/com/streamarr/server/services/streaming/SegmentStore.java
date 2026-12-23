package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.nio.ByteBuffer;
import java.util.Optional;
import lombok.NonNull;

/** The stored segments of each start of a stream session, which no other start finds (ADR 0129). */
public interface SegmentStore {

  /**
   * Opens a published segment, or answers empty when the start stores no segment under the name.
   * The caller closes the opened segment.
   */
  Optional<StoredSegment> openSegment(StreamSessionRegistration registration, String segmentName);

  boolean segmentExists(StreamSessionRegistration registration, String segmentName);

  /**
   * Lets a start store segments until {@link #deleteSegmentsOf}. Only the step that registers the
   * start calls this, once, so nothing can store a segment after the deletion.
   */
  void acceptSegmentsOf(StreamSessionRegistration registration);

  /**
   * Starts storing a segment. Nothing is readable under the segment's name until the prepared
   * segment is published. The caller closes the prepared segment.
   */
  PreparedSegment prepareSegment(StreamSessionRegistration registration, String segmentName);

  default SegmentPublication storeSegment(
      @NonNull StreamSessionRegistration registration, @NonNull String segmentName, byte[] data) {
    try (var prepared = prepareSegment(registration, segmentName)) {
      prepared.append(ByteBuffer.wrap(data));
      return prepared.publish();
    }
  }

  /**
   * Deletes the segments of a start that ended. A segment that was prepared before is refused from
   * then on, and no new read finds it. A segment that is already open stays readable.
   */
  void deleteSegmentsOf(StreamSessionRegistration registration);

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
