package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.JobAttemptPauserFixture.jobAttemptPauserBuilder;
import static com.streamarr.server.fixtures.MediaSegmentUploadFixture.publishedByRunningJobAttempt;
import static com.streamarr.server.fixtures.SegmentRequestFixture.earliestArrivingSegmentRequestBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.fixtures.StreamSessionFixture.mintHandle;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.UnservedSegmentsFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.concurrency.MutexFactory;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Producer Lifecycle Positioning Race Tests")
class ProducerLifecyclePositioningRaceTest {

  private FakeTranscodeExecutor transcodeExecutor;
  private FakeSegmentStore segmentStore;
  private FakeRuntimeStreamSessionRegistry runtimeRegistry;
  private PositioningRaceGate raceGate;
  private ProducerLifecycleService lifecycle;
  private MediaSegmentPublicationListener publications;

  @BeforeEach
  void setUp() {
    transcodeExecutor = new FakeTranscodeExecutor();
    segmentStore = new FakeSegmentStore();
    runtimeRegistry = new FakeRuntimeStreamSessionRegistry();
    raceGate = new PositioningRaceGate();
    var jobAttemptPauser =
        jobAttemptPauserBuilder()
            .jobAttemptControl(transcodeExecutor)
            .pauseCommands(transcodeExecutor)
            .runtimeRegistry(runtimeRegistry)
            .properties(StreamingProperties.builder().build())
            .build();
    lifecycle =
        ProducerLifecycleService.builder()
            .connectedWorkers(transcodeExecutor)
            .jobAttemptControl(transcodeExecutor)
            .unservedSegments(UnservedSegmentsFixture.unservedSegments())
            .eventPublisher(new CapturingEventPublisher())
            .segmentStore(segmentStore)
            .properties(
                StreamingProperties.builder()
                    .targetSegmentDuration(Duration.ofSeconds(6))
                    .sessionTimeout(Duration.ofSeconds(60))
                    .build())
            .runtimeRegistry(runtimeRegistry)
            .sessionMutex(raceGate.mutexFactory())
            .jobAttemptPauser(jobAttemptPauser)
            .build();
    publications = new MediaSegmentPublicationListener(runtimeRegistry, jobAttemptPauser);
  }

  @Test
  @DisplayName(
      "Should not relocate a session when it is removed before acquiring the session mutex")
  void shouldNotRelocateSessionWhenItIsRemovedBeforeAcquiringSessionMutex() throws Exception {
    var session = startedSession();
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var positioning =
          executor.submit(() -> raceGate.blockAtLock(() -> recover(session, "segment100.m4s")));
      try {
        raceGate.awaitBlocked();
        assertThat(lifecycle.removeSession(session.getRegistration()))
            .map(StreamSession::getRegistration)
            .contains(session.getRegistration());
      } finally {
        raceGate.release();
      }
      positioning.get(5, TimeUnit.SECONDS);
    }

    assertThat(runtimeRegistry.findById(session.getStreamSessionId())).isEmpty();
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startsBefore);
  }

  @Test
  @DisplayName(
      "Should not relocate a session when the requested segment is published before acquiring the session mutex")
  void shouldNotRelocateSessionWhenRequestedSegmentIsPublishedBeforeAcquiringSessionMutex()
      throws Exception {
    var session = startedSession();
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var positioning =
          executor.submit(() -> raceGate.blockAtLock(() -> recover(session, "segment100.m4s")));
      try {
        raceGate.awaitBlocked();
        segmentStore.addSegment(session.getRegistration(), "segment100.m4s", new byte[] {0x47});
      } finally {
        raceGate.release();
      }
      positioning.get(5, TimeUnit.SECONDS);
    }

    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startsBefore);
    assertThat(StoredSegments.bytes(segmentStore, session.getRegistration(), "segment100.m4s"))
        .containsExactly(0x47);
  }

  @Test
  @DisplayName(
      "Should not relocate a session when producer progress catches up before acquiring the session mutex")
  void shouldNotRelocateSessionWhenProducerProgressCatchesUpBeforeAcquiringSessionMutex()
      throws Exception {
    var session = startedSession();
    var startsBefore = transcodeExecutor.getStartedRequests().size();
    var attemptBefore = session.getHandle().orElseThrow().attemptId();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var positioning =
          executor.submit(() -> raceGate.blockAtLock(() -> recover(session, "segment100.m4s")));
      try {
        raceGate.awaitBlocked();
        segmentStore.addSegment(session.getRegistration(), "segment96.m4s", new byte[] {0x47});
        publishedByRunningJobAttempt(session, "segment96.m4s", transcodeExecutor)
            .ifPresent(publications::onMediaSegmentPublished);
      } finally {
        raceGate.release();
      }
      positioning.get(5, TimeUnit.SECONDS);
    }

    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startsBefore);
    assertThat(session.getHandle().orElseThrow().attemptId()).isEqualTo(attemptBefore);
  }

  @Test
  @DisplayName(
      "Should not resume a session twice when another caller resumes it before acquiring the session mutex")
  void shouldNotResumeSessionTwiceWhenAnotherCallerResumesItBeforeAcquiringSessionMutex()
      throws Exception {
    var session = suspendedSession();
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var laggingPositioning =
          executor.submit(() -> raceGate.blockAtLock(() -> recover(session, "segment5.m4s")));
      try {
        raceGate.awaitBlocked();
        recover(session, "segment5.m4s");
      } finally {
        raceGate.release();
      }
      laggingPositioning.get(5, TimeUnit.SECONDS);
    }

    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startsBefore + 1);
    assertThat(session.getHandle().orElseThrow().status()).isEqualTo(TranscodeStatus.ACTIVE);
  }

  @Test
  @DisplayName("Should not resume a session when it is removed before acquiring the session mutex")
  void shouldNotResumeSessionWhenItIsRemovedBeforeAcquiringSessionMutex() throws Exception {
    var session = suspendedSession();
    var startsBefore = transcodeExecutor.getStartedRequests().size();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var positioning =
          executor.submit(() -> raceGate.blockAtLock(() -> recover(session, "segment5.m4s")));
      try {
        raceGate.awaitBlocked();
        assertThat(lifecycle.removeSession(session.getRegistration()))
            .map(StreamSession::getRegistration)
            .contains(session.getRegistration());
      } finally {
        raceGate.release();
      }
      positioning.get(5, TimeUnit.SECONDS);
    }

    assertThat(runtimeRegistry.findById(session.getStreamSessionId())).isEmpty();
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(startsBefore);
  }

  private StreamSession startedSession() {
    var session = defaultSessionBuilder().build();
    runtimeRegistry.register(session);
    lifecycle.startListedVariant(session, firstListedVariant(session));
    return session;
  }

  private RecoveryResult recover(StreamSession session, String segmentName) {
    return lifecycle
        .recoverResolved(
            earliestArrivingSegmentRequestBuilder()
                .registration(session.getRegistration())
                .segmentName(segmentName)
                .build())
        .result();
  }

  private StreamSession suspendedSession() {
    var session = startedSession();
    session.setHandle(mintHandle(1L, TranscodeStatus.SUSPENDED));
    transcodeExecutor.markDead(session.getStreamSessionId());
    return session;
  }

  private static final class PositioningRaceGate {

    private final CountDownLatch blocked = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private final ReentrantLock lock = new PositioningLock();
    private volatile Thread positioningThread;

    private MutexFactory<StreamSessionRegistration> mutexFactory() {
      return new MutexFactory<>() {
        @Override
        public ReentrantLock getMutex(StreamSessionRegistration registration) {
          return lock;
        }
      };
    }

    private void blockAtLock(Runnable positioning) {
      positioningThread = Thread.currentThread();
      positioning.run();
    }

    private void awaitBlocked() throws InterruptedException {
      assertThat(blocked.await(5, TimeUnit.SECONDS))
          .as("positioning must reach the session mutex")
          .isTrue();
    }

    private void release() {
      released.countDown();
    }

    private final class PositioningLock extends ReentrantLock {

      @Override
      public void lock() {
        if (Thread.currentThread() == positioningThread) {
          blocked.countDown();
          try {
            assertThat(released.await(5, TimeUnit.SECONDS))
                .as("the positioning mutex gate must be released")
                .isTrue();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting at the positioning mutex", e);
          }
        }
        super.lock();
      }
    }
  }
}
