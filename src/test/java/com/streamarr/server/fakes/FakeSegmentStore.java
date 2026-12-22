package com.streamarr.server.fakes;

import static org.awaitility.Awaitility.await;

import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.StoredSegment;
import com.streamarr.server.services.streaming.playlist.SegmentNames;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class FakeSegmentStore implements SegmentStore {

  private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);

  private final Map<UUID, Map<String, byte[]>> sessions = new ConcurrentHashMap<>();
  private final Set<StoredSegment> openSegments = ConcurrentHashMap.newKeySet();
  private final Set<String> heldReadNames = ConcurrentHashMap.newKeySet();
  private final AtomicInteger heldReaders = new AtomicInteger();
  private final AtomicInteger releasedReaders = new AtomicInteger();
  private volatile CountDownLatch readRelease = new CountDownLatch(0);
  private final AtomicReference<Runnable> afterNextMiss = new AtomicReference<>();

  @Override
  public Optional<StoredSegment> openSegment(UUID sessionId, String segmentName) {
    var held = heldReadNames.contains(segmentName);
    if (held) {
      awaitReadRelease();
    }

    var segment =
        Optional.ofNullable(sessions.getOrDefault(sessionId, Map.of()).get(segmentName))
            .map(this::opened);
    if (held) {
      releasedReaders.incrementAndGet();
    }

    if (segment.isEmpty()) {
      Optional.ofNullable(afterNextMiss.getAndSet(null)).ifPresent(Runnable::run);
    }

    return segment;
  }

  /** Runs once right after the next read that finds nothing, as uploads that land then would. */
  public void afterNextMiss(Runnable callback) {
    afterNextMiss.set(callback);
  }

  /**
   * Holds each read of the named segments until {@link #releaseReads}, so that racing requests have
   * all looked for their segments before a test stores one.
   */
  public void holdReads(Set<String> segmentNames) {
    readRelease = new CountDownLatch(1);
    heldReaders.set(0);
    releasedReaders.set(0);
    heldReadNames.addAll(segmentNames);
  }

  public void awaitHeldReaders(int count) {
    await().atMost(READ_TIMEOUT).until(() -> heldReaders.get() >= count);
  }

  /** Lets the held reads look, then returns once that many have found what the store holds. */
  public void releaseReads(int count) {
    heldReadNames.clear();
    readRelease.countDown();
    await().atMost(READ_TIMEOUT).until(() -> releasedReaders.get() >= count);
  }

  private void awaitReadRelease() {
    heldReaders.incrementAndGet();
    try {
      readRelease.await();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  /** The segments that were opened and not yet closed. */
  public int openSegmentCount() {
    return openSegments.size();
  }

  // Like a file opened for one request, the segment reads nothing once it is closed.
  private StoredSegment opened(byte[] data) {
    var closed = new AtomicBoolean();
    var opened =
        new StoredSegment() {
          @Override
          public long length() {
            return data.length;
          }

          @Override
          public InputStream newInputStream() {
            return new OpenedSegmentStream(new ByteArrayInputStream(data), closed);
          }

          @Override
          public void close() {
            closed.set(true);
            openSegments.remove(this);
          }
        };
    openSegments.add(opened);
    return opened;
  }

  private static final class OpenedSegmentStream extends FilterInputStream {

    private final AtomicBoolean segmentClosed;

    private OpenedSegmentStream(InputStream bytes, AtomicBoolean segmentClosed) {
      super(bytes);
      this.segmentClosed = segmentClosed;
    }

    @Override
    public int read() throws IOException {
      requireOpenSegment();
      return super.read();
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
      requireOpenSegment();
      return super.read(buffer, offset, length);
    }

    @Override
    public long skip(long count) throws IOException {
      requireOpenSegment();
      return super.skip(count);
    }

    private void requireOpenSegment() throws IOException {
      if (segmentClosed.get()) {
        throw new IOException("The segment was closed before its stream was read");
      }
    }
  }

  @Override
  public boolean segmentExists(UUID sessionId, String segmentName) {
    return sessions.getOrDefault(sessionId, Map.of()).containsKey(segmentName);
  }

  @Override
  public PreparedSegment prepareSegment(UUID sessionId, String segmentName) {
    var appended = new ByteArrayOutputStream();
    var session = sessions.computeIfAbsent(sessionId, _ -> new ConcurrentHashMap<>());
    return new PreparedSegment() {
      @Override
      public void append(ByteBuffer bytes) {
        var chunk = new byte[bytes.remaining()];
        bytes.get(chunk);
        appended.writeBytes(chunk);
      }

      @Override
      public SegmentPublication publish() {
        if (sessions.get(sessionId) != session) {
          return SegmentPublication.STREAM_SESSION_ENDED;
        }

        var data = appended.toByteArray();
        if (SegmentNames.isInitSegment(segmentName)) {
          return publishInitialization(sessionId, segmentName, data);
        }

        addSegmentUnlessStored(sessionId, segmentName, data);
        return SegmentPublication.PUBLISHED;
      }

      @Override
      public void close() {
        // The appended bytes stay on the heap until publish(), so there is nothing to release.
      }
    };
  }

  private SegmentPublication publishInitialization(
      UUID sessionId, String segmentName, byte[] data) {
    var stored =
        sessions
            .computeIfAbsent(sessionId, id -> new ConcurrentHashMap<>())
            .putIfAbsent(segmentName, data);
    if (stored == null || Arrays.equals(stored, data)) {
      return SegmentPublication.PUBLISHED;
    }

    return SegmentPublication.INITIALIZATION_SEGMENT_DIFFERS;
  }

  @Override
  public void deleteSession(UUID sessionId) {
    sessions.remove(sessionId);
  }

  private synchronized void addSegmentUnlessStored(
      UUID sessionId, String segmentName, byte[] data) {
    if (!segmentExists(sessionId, segmentName)) {
      addSegment(sessionId, segmentName, data);
    }
  }

  public void addSegment(UUID sessionId, String segmentName, byte[] data) {
    sessions.computeIfAbsent(sessionId, id -> new ConcurrentHashMap<>()).put(segmentName, data);
  }
}
