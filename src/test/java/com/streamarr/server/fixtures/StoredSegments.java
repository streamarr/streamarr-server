package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.Registrations.reg;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.StoredSegment;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.UUID;

/** Reads stored segments whole, and builds ones held in memory. */
public final class StoredSegments {

  private StoredSegments() {}

  public static StoredSegment inMemory(byte[] data) {
    return new StoredSegment() {
      @Override
      public long length() {
        return data.length;
      }

      @Override
      public InputStream newInputStream() {
        return new ByteArrayInputStream(data);
      }

      @Override
      public void close() {
        // The bytes are on the heap, so there is nothing to release.
      }
    };
  }

  /**
   * The identifier of a new stream session whose start lets the store keep segments, as the start
   * of a stream session does. The start has the registration {@code reg(id)}.
   */
  public static UUID acceptedStreamSessionIn(SegmentStore store) {
    var streamSessionId = UUID.randomUUID();
    store.acceptSegmentsOf(reg(streamSessionId));
    return streamSessionId;
  }

  public static byte[] bytes(SegmentStore store, UUID sessionId, String segmentName) {
    return bytes(store, reg(sessionId), segmentName);
  }

  public static byte[] bytes(
      SegmentStore store, StreamSessionRegistration registration, String segmentName) {
    try (var segment = store.openSegment(registration, segmentName).orElseThrow()) {
      return bytes(segment);
    }
  }

  public static byte[] bytes(SegmentDelivery delivery) {
    if (!(delivery instanceof SegmentDelivery.Ready(var segment))) {
      throw new AssertionError("Expected a ready delivery but got " + delivery);
    }

    try (segment) {
      return bytes(segment);
    }
  }

  private static byte[] bytes(StoredSegment segment) {
    try (var stream = segment.newInputStream()) {
      return stream.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
