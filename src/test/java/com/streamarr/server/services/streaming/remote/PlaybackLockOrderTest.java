package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.transcode.v1.VideoCodecFamily.VIDEO_CODEC_FAMILY_H264;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.exceptions.PlaybackLockOrderException;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.streaming.LeftVariantStop;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionRequest;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * One server with two viewers. A clock or the condition of a stop runs an action while the server
 * holds a lock, and the action calls a public method that takes another lock.
 */
@Tag("UnitTest")
@DisplayName("Playback Lock Order Tests")
class PlaybackLockOrderTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  private final CallbackClock lifecycleClock = new CallbackClock();
  private final CallbackClock playbackClock = new CallbackClock();
  private final CallbackClock pauseClock = new CallbackClock();
  private final FailingMutexes mutexes = new FailingMutexes();
  private final MeterRegistry meters = new SimpleMeterRegistry();
  private final FakeSegmentStore store = new FakeSegmentStore();
  private final FakeRuntimeStreamSessionRegistry streamSessions =
      new FakeRuntimeStreamSessionRegistry();
  private final FakeCreatingStreamingService streams =
      new FakeCreatingStreamingService(streamSessions);
  private final InProcessListener listener =
      InProcessListener.serving(
          InProcessListener.defaultSessions().segmentStore(store).meterRegistry(meters));
  private final WorkerSessions workerSessions = listener.sessions();
  private final PlaybackSessionService playback =
      playbackServiceBuilder(streams).clock(playbackClock).build();
  private final ProducerLifecycleService lifecycle =
      StreamingRigFixture.streamingRigBuilder()
          .transcodeExecutor(
              new RemoteTranscodeExecutor(workerSessions, SOURCE_NAMESPACE_ID, Path.of("/media")))
          .segmentStore(store)
          .properties(StreamingProperties.builder().build())
          .runtimeRegistry(streamSessions)
          .heldRequests(workerSessions.heldSegmentRequests())
          .sessionMutex(mutexes)
          .meterRegistry(meters)
          .clock(lifecycleClock)
          .jobAttemptPauserClock(pauseClock)
          .build()
          .lifecycle();
  private final Viewer viewer;
  private final Viewer other;

  PlaybackLockOrderTest() {
    ReportingWorker.connect(
        listener,
        registration(UUID.randomUUID(), softwareEncoder(VIDEO_CODEC_FAMILY_H264, "libx264"))
            .toBuilder()
            .setAvailableSlots(4)
            .build());
    var ladder = defaultLadderSessionBuilder().build();
    streams.shapeSessions(session ->
        session.transcodeDecision(ladder.getTranscodeDecision()).variants(ladder.getVariants()));
    viewer = startWatching();
    other = startWatching();
  }

  private record Viewer(
      PlaybackSessionRequest playback,
      StreamSessionRegistration registration,
      SegmentRequest request) {}

  private Viewer startWatching() {
    var command = startPlaybackBuilder().build();
    var started = playbackRequest(acceptedPlayback(playback.start(command)), command);
    var session =
        streamSessions.findAll().stream()
            .filter(found -> found.getPlaybackSessionId().equals(command.playbackSessionId()))
            .findFirst()
            .orElseThrow();
    lifecycle.startListedVariant(session, firstListedVariant(session));
    var registration = session.getRegistration();
    return new Viewer(
        started,
        registration,
        lifecycle.prepareRequestedVariant(registration, "480p", "480p/segment0.m4s"));
  }

  private UUID attemptIdOf(Viewer watching) {
    return streamSessions
        .find(watching.registration())
        .flatMap(session -> session.getVariantHandle("480p"))
        .orElseThrow()
        .attemptId();
  }

  /** The locks that a thread holds while an action runs, one or two. */
  private enum Held {
    STREAM_SESSION {
      @Override
      void whileHeld(PlaybackLockOrderTest server, Viewer viewer, Runnable action) {
        server.lifecycleClock.beforeNextRead(action);
        server.lifecycle.recoverResolved(viewer.request());
      }
    },
    PLAYBACK_SESSION {
      @Override
      void whileHeld(PlaybackLockOrderTest server, Viewer viewer, Runnable action) {
        server.playbackClock.beforeNextRead(action);
        server.playback.access(viewer.playback());
      }
    },
    PAUSES {
      @Override
      void whileHeld(PlaybackLockOrderTest server, Viewer viewer, Runnable action) {
        server.pauseClock.beforeNextRead(action);
        server.lifecycle.segmentRequestWaits(viewer.request());
      }
    },
    STREAM_SESSION_AND_PAUSES {
      @Override
      void whileHeld(PlaybackLockOrderTest server, Viewer viewer, Runnable action) {
        server.pauseClock.beforeNextRead(action);
        server.lifecycle.prepareRequestedVariant(
            viewer.registration(), "480p", "480p/segment1.m4s");
      }
    },
    WORKER_SESSIONS {
      @Override
      void whileHeld(PlaybackLockOrderTest server, Viewer viewer, Runnable action) {
        server.workerSessions.stopLeftVariant(
            LeftVariantStop.builder()
                .registration(viewer.registration())
                .leftLabel("480p")
                .attemptId(server.attemptIdOf(viewer))
                .roomStillNeeded(() -> {
                  action.run();
                  return false;
                })
                .build());
      }
    };

    abstract void whileHeld(PlaybackLockOrderTest server, Viewer viewer, Runnable action);
  }

  /** A lock that a public method takes, and what that method changes for the viewer under it. */
  private enum Wanted {
    STREAM_SESSION {
      @Override
      void take(PlaybackLockOrderTest server, Viewer viewer) {
        server.lifecycle.removeSession(viewer.registration());
      }

      @Override
      boolean tookEffect(State after, long pauseLockTaken) {
        return !after.streamSessionRegistered();
      }
    },
    PLAYBACK_SESSION {
      @Override
      void take(PlaybackLockOrderTest server, Viewer viewer) {
        server.playback.close(viewer.playback());
      }

      @Override
      boolean tookEffect(State after, long pauseLockTaken) {
        return !after.playbackSessionOpen();
      }
    },
    PAUSES {
      @Override
      void take(PlaybackLockOrderTest server, Viewer viewer) {
        server.lifecycle.segmentRequestEnded(viewer.request());
      }

      @Override
      boolean tookEffect(State after, long pauseLockTaken) {
        return pauseLockTaken == 1;
      }
    },
    WORKER_SESSIONS {
      @Override
      void take(PlaybackLockOrderTest server, Viewer viewer) {
        server.workerSessions.stopStreamSession(viewer.registration());
      }

      @Override
      boolean tookEffect(State after, long pauseLockTaken) {
        return !after.jobAttemptRunning();
      }
    };

    abstract void take(PlaybackLockOrderTest server, Viewer viewer);

    abstract boolean tookEffect(State after, long pauseLockTaken);

    Held asHeld() {
      return Held.valueOf(name());
    }
  }

  /** What a test can see of a viewer without the pause lock, which has a count of its own. */
  private record State(
      boolean streamSessionRegistered, boolean playbackSessionOpen, boolean jobAttemptRunning) {

    private static final State WATCHING = new State(true, true, true);
  }

  private State stateOf(Viewer watching) {
    return new State(
        streamSessions.find(watching.registration()).isPresent(),
        playback.holds(watching.playback().playbackSessionId()),
        workerSessions.isRunning(watching.registration(), "480p"));
  }

  /** Takes a lock for a viewer, and keeps the failure and the lock waits that this recorded. */
  private final class Attempt implements Runnable {

    private final String name;
    private final Wanted wanted;
    private final Viewer watching;
    private Throwable failure;
    private long pauseLockTaken;
    private long workerSessionsLockTaken;

    private Attempt(Wanted wanted, String circumstances, Viewer watching) {
      this.name = wanted + " " + circumstances;
      this.wanted = wanted;
      this.watching = watching;
    }

    @Override
    public void run() {
      var pausesBefore = waitsFor("pause_lock_wait");
      var workerSessionsBefore = waitsFor("worker_sessions_lock_wait");
      failure = catchThrowable(() -> wanted.take(PlaybackLockOrderTest.this, watching));
      pauseLockTaken = waitsFor("pause_lock_wait") - pausesBefore;
      workerSessionsLockTaken = waitsFor("worker_sessions_lock_wait") - workerSessionsBefore;
    }

    private long waitsFor(String lock) {
      return meters.get("streamarr.streaming." + lock).timer().count();
    }

    private void assertTaken() {
      assertThat(failure).as("failure to take %s", name).isNull();
      assertThat(wanted.tookEffect(stateOf(watching), pauseLockTaken))
          .as("effect of taking %s", name)
          .isTrue();
    }

    private void assertRefused() {
      assertThat(failure)
          .as("refusal of %s", name)
          .isInstanceOf(PlaybackLockOrderException.class)
          .hasMessageContaining("may not take " + wanted);
      assertThat(stateOf(watching))
          .as("viewer after the refusal of %s", name)
          .isEqualTo(State.WATCHING);
      assertThat(pauseLockTaken).as("pause locks taken by the refused %s", name).isZero();
      assertThat(workerSessionsLockTaken)
          .as("worker sessions locks taken by the refused %s", name)
          .isZero();
    }
  }

  /** Another thread that holds a lock, for the other viewer, until its release. */
  private final class Holder implements AutoCloseable {

    private final CountDownLatch holds = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private final BoundedTask<Void> task;

    private Holder(Held held) throws InterruptedException {
      task =
          BoundedTask.start(
              () -> held.whileHeld(PlaybackLockOrderTest.this, other, this::holdUntilReleased));
      assertThat(holds.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    }

    private void holdUntilReleased() {
      holds.countDown();
      try {
        released.await(2 * BOUND.toSeconds(), TimeUnit.SECONDS);
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }

    private void release() {
      released.countDown();
    }

    @Override
    public void close() throws Exception {
      release();
      task.await(BOUND);
    }
  }

  private static final class CallbackClock extends MutableClock {

    private static final Runnable NOTHING = () -> {};
    private final AtomicReference<Runnable> beforeNextRead = new AtomicReference<>(NOTHING);

    private void beforeNextRead(Runnable action) {
      beforeNextRead.set(action);
    }

    @Override
    public Instant instant() {
      beforeNextRead.getAndSet(NOTHING).run();
      return super.instant();
    }
  }

  private static final class FailingMutexes extends MutexFactory<StreamSessionRegistration> {

    private final AtomicReference<Error> nextFailure = new AtomicReference<>();

    private void failNextLock(Error failure) {
      nextFailure.set(failure);
    }

    @Override
    public ReentrantLock getMutex(StreamSessionRegistration registration) {
      var failure = nextFailure.getAndSet(null);
      if (failure == null) {
        return super.getMutex(registration);
      }

      return new ReentrantLock() {
        @Override
        public void lock() {
          throw failure;
        }
      };
    }
  }

  @ParameterizedTest(name = "{1} inside {0}")
  @CsvSource({
    "STREAM_SESSION, STREAM_SESSION",
    "PLAYBACK_SESSION, STREAM_SESSION",
    "PLAYBACK_SESSION, PLAYBACK_SESSION",
    "PLAYBACK_SESSION, PAUSES",
    "PLAYBACK_SESSION, WORKER_SESSIONS",
    "PAUSES, STREAM_SESSION",
    "PAUSES, PLAYBACK_SESSION",
    "PAUSES, WORKER_SESSIONS",
    "STREAM_SESSION_AND_PAUSES, STREAM_SESSION",
    "STREAM_SESSION_AND_PAUSES, PLAYBACK_SESSION",
    "STREAM_SESSION_AND_PAUSES, WORKER_SESSIONS",
    "WORKER_SESSIONS, STREAM_SESSION",
    "WORKER_SESSIONS, PLAYBACK_SESSION",
    "WORKER_SESSIONS, PAUSES"
  })
  @DisplayName(
      "Should refuse another lock without waiting for it and change nothing when the held lock"
          + " allows none inside")
  void shouldRefuseAnotherLockWithoutWaitingForItAndChangeNothingWhenTheHeldLockAllowsNoneInside(
      Held held, Wanted wanted) throws Exception {
    var attempt = new Attempt(wanted, "inside " + held, other);

    try (var holder = new Holder(wanted.asHeld())) {
      BoundedTask.runWithin(
          BOUND,
          () ->
              held.whileHeld(
                  this,
                  viewer,
                  () -> {
                    attempt.run();
                    holder.release();
                  }));
    }

    attempt.assertRefused();
  }

  @ParameterizedTest(name = "{1} inside {0}")
  @CsvSource({
    "STREAM_SESSION, PLAYBACK_SESSION",
    "STREAM_SESSION, PAUSES",
    "STREAM_SESSION, WORKER_SESSIONS"
  })
  @DisplayName("Should take another lock when the thread holds only a session mutex")
  void shouldTakeAnotherLockWhenTheThreadHoldsOnlyASessionMutex(Held held, Wanted wanted) {
    var attempt = new Attempt(wanted, "inside " + held, other);

    held.whileHeld(this, viewer, attempt);

    attempt.assertTaken();
  }

  @ParameterizedTest(name = "{1} inside {0}")
  @CsvSource({
    "STREAM_SESSION, STREAM_SESSION",
    "PLAYBACK_SESSION, PLAYBACK_SESSION",
    "PAUSES, PAUSES",
    "STREAM_SESSION_AND_PAUSES, PAUSES",
    "STREAM_SESSION_AND_PAUSES, STREAM_SESSION",
    "WORKER_SESSIONS, WORKER_SESSIONS"
  })
  @DisplayName("Should take a lock again when the thread already holds it")
  void shouldTakeALockAgainWhenTheThreadAlreadyHoldsIt(Held held, Wanted wanted) {
    var attempt = new Attempt(wanted, "again inside " + held, viewer);

    held.whileHeld(this, viewer, attempt);

    attempt.assertTaken();
  }

  @ParameterizedTest(name = "{2} inside {1} inside {0}")
  @CsvSource({
    "PLAYBACK_SESSION, PLAYBACK_SESSION, PAUSES",
    "PAUSES, PAUSES, WORKER_SESSIONS",
    "WORKER_SESSIONS, WORKER_SESSIONS, PAUSES",
    "STREAM_SESSION_AND_PAUSES, STREAM_SESSION, WORKER_SESSIONS"
  })
  @DisplayName("Should still refuse another lock when the thread took a lock again that it holds")
  void shouldStillRefuseAnotherLockWhenTheThreadTookALockAgainThatItHolds(
      Held held, Held heldAgain, Wanted wanted) {
    var attempt = new Attempt(wanted, "inside %s inside %s".formatted(heldAgain, held), other);

    held.whileHeld(this, viewer, () -> heldAgain.whileHeld(this, viewer, attempt));

    attempt.assertRefused();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Held.class)
  @DisplayName("Should take every lock when the thread was refused a lock before")
  void shouldTakeEveryLockWhenTheThreadWasRefusedALockBefore(Held held) throws Exception {
    var refused = new Attempt(Wanted.STREAM_SESSION, "inside " + held, other);

    held.whileHeld(this, viewer, refused);

    refused.assertRefused();
    assertThatThisThreadAndAnotherTakeEveryLockAfter("the refusal inside " + held);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Held.class)
  @DisplayName("Should take every lock when an action under a lock threw an exception before")
  void shouldTakeEveryLockWhenAnActionUnderALockThrewAnExceptionBefore(Held held) throws Exception {
    var failure = new IllegalArgumentException("The action failed");

    assertThatTheFailureLeaves(
        held,
        failure,
        () -> {
          throw failure;
        });

    assertThatThisThreadAndAnotherTakeEveryLockAfter("the exception inside " + held);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Held.class)
  @DisplayName("Should take every lock when an action under a lock threw an error before")
  void shouldTakeEveryLockWhenAnActionUnderALockThrewAnErrorBefore(Held held) throws Exception {
    var failure = new StackOverflowError("The action failed");

    assertThatTheFailureLeaves(
        held,
        failure,
        () -> {
          throw failure;
        });

    assertThatThisThreadAndAnotherTakeEveryLockAfter("the error inside " + held);
  }

  @Test
  @DisplayName("Should take every lock when the thread could not get a session mutex before")
  void shouldTakeEveryLockWhenTheThreadCouldNotGetASessionMutexBefore() throws Exception {
    var failure = new StackOverflowError("The mutex was not locked");
    mutexes.failNextLock(failure);

    assertThat(catchThrowable(() -> Wanted.STREAM_SESSION.take(this, viewer))).isSameAs(failure);

    assertThatThisThreadAndAnotherTakeEveryLockAfter("the failure to lock a mutex");
  }

  // A caller that hid the failure would let the lock's owner return normally.
  private void assertThatTheFailureLeaves(Held held, Throwable failure, Runnable failing) {
    assertThat(catchThrowable(() -> held.whileHeld(this, viewer, failing)))
        .as("failure that leaves the action under %s", held)
        .isSameAs(failure);
  }

  // The other thread takes the locks of the viewer for whom this thread held one.
  private void assertThatThisThreadAndAnotherTakeEveryLockAfter(String event) throws Exception {
    assertThatEveryLockIsTaken("on the same thread after " + event, other);
    BoundedTask.runWithin(
        BOUND, () -> assertThatEveryLockIsTaken("on another thread after " + event, viewer));
  }

  private void assertThatEveryLockIsTaken(String circumstances, Viewer watching) {
    assertThat(Wanted.values())
        .allSatisfy(wanted -> {
          var attempt = new Attempt(wanted, circumstances, watching);
          attempt.run();
          attempt.assertTaken();
        });
  }
}
