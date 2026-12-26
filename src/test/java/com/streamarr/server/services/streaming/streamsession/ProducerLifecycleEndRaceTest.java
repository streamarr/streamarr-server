package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.JobAttemptPauserFixture.jobAttemptPauserBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultVariantBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.UnservedSegmentsFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.concurrency.MutexFactory;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Producer Lifecycle End Race Tests")
class ProducerLifecycleEndRaceTest {

  @Test
  @DisplayName(
      "Should not leave a producer running when the stream session ends during initial startup")
  void shouldNotLeaveProducerRunningWhenTheStreamSessionEndsDuringInitialStartup()
      throws Exception {
    var raceGate = new EndRaceGate();
    var transcodeExecutor = new StartGatingExecutor(raceGate);
    var runtimeRegistry = new FakeRuntimeStreamSessionRegistry();
    var lifecycle = lifecycleWith(transcodeExecutor, raceGate.mutexFactory(), runtimeRegistry);
    var session =
        defaultSessionBuilder()
            .variants(
                List.of(
                    defaultVariantBuilder()
                        .width(1920)
                        .height(1080)
                        .videoBitrate(5_000_000L)
                        .label("1080p")
                        .build(),
                    defaultVariantBuilder()
                        .width(1280)
                        .height(720)
                        .videoBitrate(3_000_000L)
                        .label("720p")
                        .build()))
            .build();
    runtimeRegistry.register(session);

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var start =
          executor.submit(() -> lifecycle.startListedVariant(session, firstListedVariant(session)));
      transcodeExecutor.awaitStart();

      var end =
          executor.submit(() -> raceGate.runEnd(() -> end(lifecycle, session.getRegistration())));
      raceGate.awaitEndReady();

      transcodeExecutor.releaseStart();
      start.get(5, TimeUnit.SECONDS);
      end.get(5, TimeUnit.SECONDS);
    }

    assertThat(transcodeExecutor.isRunning(session.getRegistration(), "1080p"))
        .as("an ended stream session must not retain an orphaned producer")
        .isFalse();
  }

  private static void end(
      ProducerLifecycleService lifecycle, StreamSessionRegistration registration) {
    lifecycle.removeSession(registration);
    lifecycle.stopEndedStreamSession(registration);
  }

  private static ProducerLifecycleService lifecycleWith(
      FakeTranscodeExecutor transcodeExecutor,
      MutexFactory<StreamSessionRegistration> sessionMutex,
      FakeRuntimeStreamSessionRegistry runtimeRegistry) {
    return ProducerLifecycleService.builder()
        .connectedWorkers(transcodeExecutor)
        .jobAttemptControl(transcodeExecutor)
        .unservedSegments(UnservedSegmentsFixture.unservedSegments())
        .eventPublisher(new CapturingEventPublisher())
        .segmentStore(new FakeSegmentStore())
        .properties(
            StreamingProperties.builder()
                .targetSegmentDuration(Duration.ofSeconds(6))
                .sessionTimeout(Duration.ofSeconds(60))
                .build())
        .runtimeRegistry(runtimeRegistry)
        .sessionMutex(sessionMutex)
        .jobAttemptPauser(
            jobAttemptPauserBuilder()
                .jobAttemptControl(transcodeExecutor)
                .pauseCommands(transcodeExecutor)
                .runtimeRegistry(runtimeRegistry)
                .properties(StreamingProperties.builder().build())
                .build())
        .build();
  }

  private static final class StartGatingExecutor extends FakeTranscodeExecutor {

    private final EndRaceGate raceGate;
    private final CountDownLatch reachedStart = new CountDownLatch(1);
    private final CountDownLatch releaseStart = new CountDownLatch(1);
    private final AtomicInteger starts = new AtomicInteger();

    private StartGatingExecutor(EndRaceGate raceGate) {
      this.raceGate = raceGate;
    }

    @Override
    public TranscodeHandle start(TranscodeRequest request) {
      if (starts.incrementAndGet() == 1) {
        reachedStart.countDown();
        awaitRelease();
      }

      return super.start(request);
    }

    @Override
    public void stop(StreamSessionRegistration registration) {
      super.stop(registration);
      raceGate.endStoppedProducers();
    }

    private void awaitStart() throws InterruptedException {
      assertThat(reachedStart.await(5, TimeUnit.SECONDS))
          .as("initial startup must reach the first-listed variant's start")
          .isTrue();
    }

    private void releaseStart() {
      releaseStart.countDown();
    }

    private void awaitRelease() {
      try {
        if (!releaseStart.await(10, TimeUnit.SECONDS)) {
          throw new IllegalStateException("Start gate was never released");
        }
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Signals when the end has either stopped the old producers or queued behind startup. */
  private static final class EndRaceGate {

    private final CountDownLatch endReady = new CountDownLatch(1);
    private final EndAwareLock lock = new EndAwareLock();
    private volatile Thread endThread;

    private MutexFactory<StreamSessionRegistration> mutexFactory() {
      return new MutexFactory<>() {
        @Override
        public ReentrantLock getMutex(StreamSessionRegistration registration) {
          return lock;
        }
      };
    }

    private void runEnd(Runnable end) {
      endThread = Thread.currentThread();
      end.run();
    }

    private void endStoppedProducers() {
      endReady.countDown();
    }

    private void awaitEndReady() throws InterruptedException {
      assertThat(endReady.await(5, TimeUnit.SECONDS))
          .as("the end must stop existing producers or queue behind startup")
          .isTrue();
    }

    private final class EndAwareLock extends ReentrantLock {

      @Override
      public void lock() {
        if (Thread.currentThread() != endThread) {
          super.lock();
          return;
        }

        if (tryLock()) {
          return;
        }

        endReady.countDown();
        super.lock();
      }
    }
  }
}
