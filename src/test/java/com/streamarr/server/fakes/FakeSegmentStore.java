package com.streamarr.server.fakes;

import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.StoredSegment;
import com.streamarr.server.services.streaming.segment.SegmentNames;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class FakeSegmentStore implements SegmentStore {

  private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);

  // In the place of an ended start's segments, so that one look at the map tells both.
  private static final Map<String, byte[]> ENDED = Map.of();

  private final Map<StreamSessionRegistration, Map<String, byte[]>> sessions =
      new ConcurrentHashMap<>();
  private final Set<StoredSegment> openSegments = ConcurrentHashMap.newKeySet();
  private final Set<String> heldReadNames = ConcurrentHashMap.newKeySet();
  private final AtomicInteger heldReaders = new AtomicInteger();
  private final AtomicInteger releasedReaders = new AtomicInteger();
  private volatile CountDownLatch readRelease = new CountDownLatch(0);
  private final AtomicReference<Runnable> duringNextRead = new AtomicReference<>();
  private final AtomicReference<Runnable> duringNextPreparation = new AtomicReference<>();
  private final AtomicReference<Runnable> afterNextMiss = new AtomicReference<>();
  private final AtomicReference<Runnable> beforeNextOpen = new AtomicReference<>();
  private final AtomicReference<Runnable> duringNextDeletion = new AtomicReference<>();

  @Override
  public Optional<StoredSegment> openSegment(
      StreamSessionRegistration registration, String segmentName) {
    runOnce(beforeNextOpen);
    var held = heldReadNames.contains(segmentName);
    if (held) {
      awaitReadRelease();
    }

    var segment = storedBytes(registration, segmentName).map(this::opened);
    if (held) {
      releasedReaders.incrementAndGet();
    }

    if (segment.isEmpty()) {
      runOnce(afterNextMiss);
    }

    return segment;
  }

  // An upload that is refused has already put its bytes into the ended stream session's map.
  private Optional<byte[]> storedBytes(StreamSessionRegistration registration, String segmentName) {
    var session = sessions.getOrDefault(registration, ENDED);
    if (session == ENDED) {
      return Optional.empty();
    }

    runOnce(duringNextRead);
    var stored = Optional.ofNullable(session.get(segmentName));
    return sessions.get(registration) == session ? stored : Optional.empty();
  }

  private static void runOnce(AtomicReference<Runnable> callback) {
    Optional.ofNullable(callback.getAndSet(null)).ifPresent(Runnable::run);
  }

  /** Runs once in the next read, after it found the stream session and before the segment. */
  public void duringNextRead(Runnable callback) {
    duringNextRead.set(callback);
  }

  /** Runs once in the next preparation, after it found the stream session. */
  public void duringNextPreparation(Runnable callback) {
    duringNextPreparation.set(callback);
  }

  /** Runs once right after the next read that finds nothing, as uploads that land then would. */
  public void afterNextMiss(Runnable callback) {
    afterNextMiss.set(callback);
  }

  /**
   * Runs once just before the next segment is opened. A look at whether one exists runs nothing.
   */
  public void beforeNextOpen(Runnable callback) {
    beforeNextOpen.set(callback);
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
  public boolean segmentExists(StreamSessionRegistration registration, String segmentName) {
    return storedBytes(registration, segmentName).isPresent();
  }

  @Override
  public void acceptSegmentsOf(StreamSessionRegistration registration) {
    sessions.compute(
        registration,
        (_, stored) -> stored == null || stored == ENDED ? new ConcurrentHashMap<>() : stored);
  }

  // Worker tests upload without calling acceptSegmentsOf, so only an ended start is refused.
  private Map<String, byte[]> sessionToStoreInto(StreamSessionRegistration registration) {
    return sessions.computeIfAbsent(registration, _ -> new ConcurrentHashMap<>());
  }

  @Override
  public PreparedSegment prepareSegment(
      StreamSessionRegistration registration, String segmentName) {
    var appended = new ByteArrayOutputStream();
    var session = sessionToStoreInto(registration);
    runOnce(duringNextPreparation);
    return new PreparedSegment() {
      @Override
      public void append(ByteBuffer bytes) {
        var chunk = new byte[bytes.remaining()];
        bytes.get(chunk);
        appended.writeBytes(chunk);
      }

      @Override
      public SegmentPublication publish() {
        if (session == ENDED) {
          return SegmentPublication.STREAM_SESSION_ENDED;
        }

        var data = appended.toByteArray();
        var stored = session.putIfAbsent(segmentName, data);
        if (sessions.get(registration) != session) {
          return SegmentPublication.STREAM_SESSION_ENDED;
        }

        if (stored == null) {
          segmentStored(registration, segmentName, data);
          return SegmentPublication.PUBLISHED;
        }

        return SegmentNames.isInitSegment(segmentName) && !Arrays.equals(stored, data)
            ? SegmentPublication.INITIALIZATION_SEGMENT_DIFFERS
            : SegmentPublication.PUBLISHED;
      }

      @Override
      public void close() {
        // The appended bytes stay on the heap until publish(), so there is nothing to release.
      }
    };
  }

  @Override
  public void deleteSegmentsOf(StreamSessionRegistration registration) {
    sessions.put(registration, ENDED);
    runOnce(duringNextDeletion);
  }

  /** Runs once while the next deletion of a stream session's segments is under way. */
  public void duringNextDeletion(Runnable callback) {
    duringNextDeletion.set(callback);
  }

  public void addSegment(StreamSessionRegistration registration, String segmentName, byte[] data) {
    var session = sessionToStoreInto(registration);
    if (session == ENDED) {
      return;
    }

    session.put(segmentName, data);
    if (sessions.get(registration) == session) {
      segmentStored(registration, segmentName, data);
    }
  }

  /** Runs after each segment that the running stream session stored. */
  protected void segmentStored(
      StreamSessionRegistration registration, String segmentName, byte[] data) {
    // This store tells nobody. A subclass overrides the method to wait for a segment.
  }
}
