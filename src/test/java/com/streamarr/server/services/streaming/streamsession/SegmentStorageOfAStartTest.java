package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.PausingMutexFactory;
import com.streamarr.server.fakes.ThrowingFileSystemWrapper;
import com.streamarr.server.fakes.ThrowingFileSystemWrapper.Hooks;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.UnservedSegments;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.playbacksession.StreamingShutdownHook;
import com.streamarr.server.support.BoundedTask;
import java.nio.file.FileSystem;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A start of a stream session stores segments from its registration until its end (ADR 0129). */
@Tag("UnitTest")
@DisplayName("Segment Storage Of A Start Tests")
class SegmentStorageOfAStartTest {

  private static final String MEDIA_SEGMENT = "segment0.m4s";
  private static final byte[] EARLIER = "moof mdat of the ended start".getBytes();
  private static final byte[] LATER = "moof mdat after the restart".getBytes();

  private static final Duration BOUND = Duration.ofSeconds(5);

  @TempDir Path segmentFolder;

  private final PausingMutexFactory mutexes = new PausingMutexFactory();
  private final UUID streamSessionId = UUID.randomUUID();
  private final AtomicReference<CountDownLatch> diskAnswers =
      new AtomicReference<>(new CountDownLatch(0));
  private LocalSegmentStore store;
  private StreamSessionService streaming;
  private UnservedSegments unservedSegments;

  @BeforeEach
  void setUp() {
    store = new LocalSegmentStore(diskThatCanStopAnswering().getPath(segmentFolder.toString()));
    var properties = StreamingProperties.builder().build();
    var registry = new FakeRuntimeStreamSessionRegistry();
    var workers = new FakeTranscodeExecutor();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(workers)
            .segmentStore(store)
            .properties(properties)
            .runtimeRegistry(registry)
            .sessionMutex(mutexes)
            .build();
    unservedSegments = rig.unservedSegments();
    streaming =
        streamSessionServiceBuilder()
            .transcodeExecutor(workers)
            .segmentStore(store)
            .properties(properties)
            .runtimeRegistry(registry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(rig.coordinator())
            .unservedSegments(unservedSegments)
            .build();
  }

  @Test
  @DisplayName(
      "Should store only the restart's segment when an upload of the ended start and one of the"
          + " restart arrive after the restart")
  void shouldStoreOnlyTheRestartsSegmentWhenUploadsOfBothStartsArriveAfterTheRestart() {
    var ended = started();
    streaming.endStreamSession(ended.getRegistration());
    var restarted = started();

    assertThat(upload(ended, EARLIER)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    assertThat(upload(restarted, LATER)).isEqualTo(SegmentPublication.PUBLISHED);

    assertThat(StoredSegments.bytes(store, restarted.getRegistration(), MEDIA_SEGMENT))
        .isEqualTo(LATER);
  }

  @Test
  @DisplayName(
      "Should store nothing when the stream session ended right after its start registered it")
  void shouldStoreNothingWhenTheStreamSessionEndedRightAfterItsStartRegisteredIt() {
    var ended = nextStart();
    mutexes.afterThisThreadsNextUnlock(() -> streaming.endStreamSession(ended.getRegistration()));
    assertThat(streaming.startAgain(ended)).isTrue();

    assertThat(upload(ended, EARLIER)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);

    assertThat(segmentFolder).isEmptyDirectory();
  }

  // The server must stop within its budget (ADR 0072).
  @Test
  @DisplayName(
      "Should finish the server's shutdown when the segment disk stops answering before a stream"
          + " session's first upload")
  void shouldFinishTheShutdownWhenTheDiskStopsAnsweringBeforeAStreamSessionsFirstUpload()
      throws Exception {
    started();
    stopAnswering();
    var shutdown =
        new StreamingShutdownHook(
            streaming, playbackServiceBuilder(streaming).build(), unservedSegments);

    BoundedTask.runWithin(BOUND, shutdown::onShutdown);

    assertThat(streaming.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should find no segment when the segment disk stops answering before a stream session's"
          + " first upload")
  void shouldFindNoSegmentWhenTheDiskStopsAnsweringBeforeAStreamSessionsFirstUpload()
      throws Exception {
    var registration = started().getRegistration();
    stopAnswering();

    try (var lookup = BoundedTask.start(() -> store.segmentExists(registration, MEDIA_SEGMENT));
        var read = BoundedTask.start(() -> store.openSegment(registration, MEDIA_SEGMENT))) {
      assertThat(lookup.await(BOUND)).isFalse();
      assertThat(read.await(BOUND)).isEmpty();
    }
  }

  @Test
  @DisplayName("Should store nothing when a segment arrives for a direct-play stream session")
  void shouldStoreNothingWhenASegmentArrivesForADirectPlayStreamSession() {
    var directPlay = directPlaySessionBuilder().build();
    assertThat(streaming.startAgain(directPlay)).isTrue();

    assertThat(upload(directPlay, EARLIER)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);

    assertThat(segmentFolder).isEmptyDirectory();
  }

  private StreamSession started() {
    var session = nextStart();
    assertThat(streaming.startAgain(session)).isTrue();
    return session;
  }

  private StreamSession nextStart() {
    return defaultSessionBuilder()
        .registration(StreamSessionRegistration.forStartOf(streamSessionId))
        .build();
  }

  private FileSystem diskThatCanStopAnswering() {
    var hooks =
        Hooks.builder()
            .beforeAccessCheck(_ -> awaitTheDisksAnswer())
            .beforeFileOpens(_ -> awaitTheDisksAnswer())
            .build();
    return ThrowingFileSystemWrapper.withHooks(segmentFolder.getFileSystem(), hooks);
  }

  private void stopAnswering() {
    diskAnswers.set(new CountDownLatch(1));
  }

  // A task that is stuck here ends when its test interrupts it.
  private void awaitTheDisksAnswer() {
    try {
      diskAnswers.get().await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while the disk did not answer", e);
    }
  }

  private SegmentPublication upload(StreamSession session, byte[] data) {
    return store.storeSegment(session.getRegistration(), MEDIA_SEGMENT, data);
  }
}
