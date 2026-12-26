package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.newStreamSessionCommandBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.PausingMutexFactory;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Stream Session Restart Tests")
class StreamSessionRestartTest {

  private MutexFactory<StreamSessionRegistration> sessionMutex = new MutexFactory<>();
  private StreamSessionServiceRig rig =
      StreamSessionServiceRig.builder().sessionMutex(sessionMutex).build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final FakeSegmentStore segmentStore = rig.segmentStore();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry = rig.runtimeRegistry();
  private StreamSessionService service = rig.service();
  private ProducerLifecycleService producerLifecycle = rig.producerLifecycle();

  @ParameterizedTest(name = "{0}")
  @MethodSource("endsOfAStart")
  @DisplayName(
      "Should keep the restarted stream session, its job and its segments when the ended start is"
          + " ended again")
  void shouldKeepTheRestartedStreamSessionItsJobAndItsSegmentsWhenTheEndedStartIsEndedAgain(
      EndOfAStart ending) {
    var ended = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    service.endStreamSession(ended.getRegistration());
    var restarted =
        defaultSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(ended.getStreamSessionId()))
            .build();
    service.startAgain(restarted);
    producerLifecycle.startListedVariant(restarted, firstListedVariant(restarted));
    segmentStore.addSegment(restarted.getRegistration(), "segment0.m4s", "data".getBytes());
    restarted.setLastAccessedAt(Instant.EPOCH);

    ending.end(service, ended.getRegistration());

    assertThat(service.findSession(restarted.getRegistration())).containsSame(restarted);
    assertThat(service.findSession(ended.getRegistration())).isEmpty();
    assertThat(
            transcodeExecutor.isRunning(
                restarted.getRegistration(), StreamSession.defaultVariant()))
        .isTrue();
    assertThat(segmentStore.segmentExists(restarted.getRegistration(), "segment0.m4s")).isTrue();
  }

  private static Stream<Named<EndOfAStart>> endsOfAStart() {
    return Stream.of(
        Named.of("end", StreamSessionService::endStreamSession),
        Named.of(
            "retention",
            (service, registration) ->
                service.endSessionIfLastAccessedBefore(registration, Instant.MAX, _ -> {})),
        Named.of(
            "disk pressure",
            (service, registration) ->
                service.evictSessionIfLastAccessedBefore(registration, Instant.MAX, _ -> {})));
  }

  private interface EndOfAStart {
    void end(StreamSessionService service, StreamSessionRegistration registration);
  }

  @Test
  @DisplayName("Should refuse registration when the stream session ID is still in use")
  void shouldRefuseRegistrationWhenTheStreamSessionIdIsStillInUse() {
    var commandBuilder =
        newStreamSessionCommandBuilder()
            .mediaFileId(seedMediaFile().getId())
            .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
            .options(defaultOptions());
    var command = commandBuilder.build();
    var first = accepted(service.createSession(command));
    var again =
        commandBuilder
            .registration(StreamSessionRegistration.forStartOf(first.getStreamSessionId()))
            .build();
    var started = transcodeExecutor.getStartedRequests().size();

    assertThatThrownBy(() -> service.createSession(again))
        .isInstanceOf(IllegalStateException.class);
    assertThat(transcodeExecutor.getStartedRequests()).hasSize(started);
    assertThat(transcodeExecutor.getRunningCount()).isOne();
    assertThat(runtimeRegistry.findById(first.getStreamSessionId())).containsSame(first);
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should register nothing when a stream session starts again while its stream session ID is"
          + " still in use")
  void shouldRegisterNothingWhenAStreamSessionStartsAgainWhileItsStreamSessionIdIsStillInUse(
      StreamDelivery delivery) {
    var first = defaultSessionBuilder().delivery(delivery).build();
    runtimeRegistry.register(first);

    assertThat(service.startAgain(restartOf(first))).isFalse();

    assertThat(runtimeRegistry.findById(first.getStreamSessionId())).containsSame(first);
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should start a stream session again at once when the cleanup of its earlier start has yet"
          + " to run")
  void shouldStartAStreamSessionAgainAtOnceWhenTheCleanupOfItsEarlierStartHasYetToRun(
      StreamDelivery delivery) {
    var first = defaultSessionBuilder().delivery(delivery).build();
    runtimeRegistry.register(first);
    assertThat(producerLifecycle.removeSession(first.getRegistration())).containsSame(first);
    var restarted = restartOf(first);

    assertThat(service.startAgain(restarted)).isTrue();

    assertThat(runtimeRegistry.findById(first.getStreamSessionId())).containsSame(restarted);
  }

  private static StreamSession restartOf(StreamSession earlier) {
    return defaultSessionBuilder()
        .registration(StreamSessionRegistration.forStartOf(earlier.getStreamSessionId()))
        .delivery(earlier.getDelivery())
        .build();
  }

  @Test
  @DisplayName(
      "Should accept one stream session when two creations with the same stream session ID contend"
          + " for its registration")
  void
      shouldAcceptOneStreamSessionWhenTwoCreationsWithTheSameStreamSessionIdContendForItsRegistration()
          throws Exception {
    var registry = new ParkingFirstRegistrationRegistry();
    var mutex = new ContendedLock();
    sessionMutex = mutex.factory();
    service = serviceWith(transcodeExecutor, registry);
    var commandBuilder =
        newStreamSessionCommandBuilder()
            .mediaFileId(seedMediaFile().getId())
            .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
            .options(defaultOptions());
    var command = commandBuilder.build();
    var id = command.registration().streamSessionId();
    var again = commandBuilder.registration(StreamSessionRegistration.forStartOf(id)).build();

    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<Outcome<StreamSession, CreateStreamSessionRejection>> parked;
      Future<Outcome<StreamSession, CreateStreamSessionRejection>> contending;
      try {
        parked = threads.submit(() -> service.createSession(command));
        assertThat(registry.parked.await(2, TimeUnit.SECONDS)).isTrue();
        contending = threads.submit(() -> service.createSession(again));
        // The parked creation holds the session mutex, so the other one waits for it there.
        assertThat(mutex.contended.await(2, TimeUnit.SECONDS)).isTrue();
      } finally {
        registry.release.countDown();
      }

      assertThat(accepted(parked.get(2, TimeUnit.SECONDS)))
          .isSameAs(registry.findById(id).orElseThrow());
      assertThatThrownBy(() -> contending.get(2, TimeUnit.SECONDS))
          .hasCauseInstanceOf(IllegalStateException.class);
    }

    assertThat(transcodeExecutor.getRunningCount()).isOne();
  }

  @Test
  @DisplayName("Should not restore the stream session when it ends during its first dispatch")
  void shouldNotRestoreTheStreamSessionWhenItEndsDuringItsFirstDispatch() {
    var closingExecutor =
        new FakeTranscodeExecutor() {
          @Override
          public TranscodeHandle start(TranscodeRequest request) {
            var handle = super.start(request);
            service.endStreamSession(request.registration());
            return handle;
          }
        };
    service = serviceWith(closingExecutor, runtimeRegistry);
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThatThrownBy(() -> service.createSession(command))
        .isInstanceOf(SessionNotFoundException.class);

    assertThat(service.getAllSessions()).isEmpty();
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(closingExecutor.getRunningCount()).isZero();
  }

  @Test
  @DisplayName("Should not start a producer when the stream session ends before its first dispatch")
  void shouldNotStartAProducerWhenTheStreamSessionEndsBeforeItsFirstDispatch() {
    var closingRegistry =
        new FakeRuntimeStreamSessionRegistry() {
          @Override
          public boolean register(StreamSession session) {
            var registered = super.register(session);
            service.endStreamSession(session.getRegistration());
            return registered;
          }
        };
    service = serviceWith(transcodeExecutor, closingRegistry);
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThatThrownBy(() -> service.createSession(command))
        .isInstanceOf(SessionNotFoundException.class);

    assertThat(service.getAllSessions()).isEmpty();
    assertThat(transcodeExecutor.getStartedRequests()).isEmpty();
    assertThat(transcodeExecutor.getRunningCount()).isZero();
  }

  // The upload budget chooses 720p, which finds no free job slot. The copy in its place needs
  // none (ADR 0104). A start holds its mutex to register and again for each dispatch, so the
  // stream session ends between the two dispatches.
  @Test
  @DisplayName(
      "Should start no variant when the stream session ends after its first dispatch is refused")
  void shouldStartNoVariantWhenTheStreamSessionEndsAfterItsFirstDispatchIsRefused() {
    var mutex = new PausingMutexFactory();
    sessionMutex = mutex;
    service = serviceWith(transcodeExecutor, runtimeRegistry);
    var playing = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(11);
    transcodeExecutor.limitJobSlots(0);
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    Runnable end = () -> service.endStreamSession(command.registration());
    mutex.afterThisThreadsNextUnlock(() -> mutex.afterThisThreadsNextUnlock(end));

    assertThatThrownBy(() -> service.createSession(command))
        .isInstanceOf(SessionNotFoundException.class);

    assertThat(transcodeExecutor.jobSlotRefusals()).isOne();
    assertThat(service.getAllSessions()).containsExactly(playing);
    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::registration)
        .containsExactly(playing.getRegistration());
  }

  @Test
  @DisplayName(
      "Should keep the restarted stream session when the start before it ends before its first"
          + " dispatch")
  void shouldKeepTheRestartedStreamSessionWhenTheStartBeforeItEndsBeforeItsFirstDispatch() {
    var mutex = new PausingMutexFactory();
    sessionMutex = mutex;
    service = serviceWith(transcodeExecutor, runtimeRegistry);
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var restarted =
        defaultSessionBuilder()
            .registration(
                StreamSessionRegistration.forStartOf(command.registration().streamSessionId()))
            .build();
    mutex.afterThisThreadsNextUnlock(() -> {
      service.endStreamSession(command.registration());
      assertThat(service.startAgain(restarted)).isTrue();
    });

    assertThatThrownBy(() -> service.createSession(command))
        .isInstanceOf(SessionNotFoundException.class);

    assertThat(service.getAllSessions()).containsExactly(restarted);
  }

  // The refused start holds its mutex to register and again to dispatch. The restart comes after
  // the
  // second time, just before the refused start removes its own stream session.
  @Test
  @DisplayName(
      "Should keep the restarted stream session when the start before it is refused for lack of"
          + " capacity")
  void shouldKeepTheRestartedStreamSessionWhenTheStartBeforeItIsRefusedForLackOfCapacity() {
    var mutexes = new PausingMutexFactory();
    sessionMutex = mutexes;
    var restarted = new AtomicReference<StreamSession>();
    var onNextRegistration = new AtomicReference<Consumer<StreamSession>>();
    onNextRegistration.set(session -> {
      transcodeExecutor.limitJobSlots(0);
      mutexes.afterThisThreadsNextUnlock(
          () -> mutexes.afterThisThreadsNextUnlock(() -> restarted.set(restart(session))));
    });
    var registry =
        new FakeRuntimeStreamSessionRegistry() {
          @Override
          public boolean register(StreamSession session) {
            Optional.ofNullable(onNextRegistration.getAndSet(null))
                .ifPresent(action -> action.accept(session));
            return super.register(session);
          }
        };
    service = serviceWith(transcodeExecutor, registry);
    probeResults.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
    var command =
        createStreamSessionCommand(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    var outcome = service.createSession(command);

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(new CreateStreamSessionRejection.TranscodeCapacityUnavailable()));
    assertThat(restarted.get()).isNotNull();
    assertThat(service.getAllSessions()).containsExactly(restarted.get());
  }

  private static StreamSession anotherStartOf(StreamSession session) {
    return defaultSessionBuilder()
        .registration(StreamSessionRegistration.forStartOf(session.getStreamSessionId()))
        .build();
  }

  private StreamSession restart(StreamSession session) {
    var restart = anotherStartOf(session);
    service.endStreamSession(session.getRegistration());
    assertThat(service.startAgain(restart)).isTrue();
    return restart;
  }

  // Holds the first registration, which runs under the session mutex, until the test releases it.
  private static final class ParkingFirstRegistrationRegistry
      extends FakeRuntimeStreamSessionRegistry {

    private final CountDownLatch parked = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @Override
    public boolean register(StreamSession session) {
      if (parked.getCount() > 0) {
        parked.countDown();
        awaitRelease();
      }

      return super.register(session);
    }

    private void awaitRelease() {
      try {
        if (!release.await(5, TimeUnit.SECONDS)) {
          throw new AssertionError("The test never released the parked registration");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError("Interrupted while the registration was parked", e);
      }
    }
  }

  // Signals when a thread waits for the session mutex while another thread holds it.
  private static final class ContendedLock extends ReentrantLock {

    private final CountDownLatch contended = new CountDownLatch(1);

    @Override
    public void lock() {
      if (tryLock()) {
        return;
      }

      contended.countDown();
      super.lock();
    }

    private MutexFactory<StreamSessionRegistration> factory() {
      return new MutexFactory<>() {
        @Override
        public ReentrantLock getMutex(StreamSessionRegistration registration) {
          return ContendedLock.this;
        }
      };
    }
  }

  // From then on, the methods that call the rig use the second service.
  private StreamSessionService serviceWith(
      FakeTranscodeExecutor executor, FakeRuntimeStreamSessionRegistry registry) {
    rig =
        rig.toBuilder()
            .transcodeExecutor(executor)
            .runtimeRegistry(registry)
            .sessionMutex(sessionMutex)
            .build();
    producerLifecycle = rig.producerLifecycle();
    return rig.service();
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private void setInternetUploadMegabitsPerSecond(int megabitsPerSecond) {
    rig.setInternetUploadMegabitsPerSecond(megabitsPerSecond);
  }
}
