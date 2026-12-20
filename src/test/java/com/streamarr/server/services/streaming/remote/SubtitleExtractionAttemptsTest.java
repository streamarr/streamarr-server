package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.probedWith;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.subtitleStream;
import static com.streamarr.server.fixtures.WorkerSubtitleReportCall.documentHeader;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_WEBVTT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.google.protobuf.ByteString;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.subtitle.SubtitleExtractionFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeSubtitleExtractionRepository;
import com.streamarr.server.properties.SubtitleProperties;
import com.streamarr.server.services.events.streaming.WorkerCapacityGrantedEvent;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.probe.PersistedProbeReader;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportAdmission;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportSessions;
import com.streamarr.server.services.subtitle.SubtitleAttemptFile;
import com.streamarr.server.services.subtitle.SubtitleAttemptFolder;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttempt;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttemptEnd;
import com.streamarr.server.services.subtitle.SubtitleExtractionCapacity;
import com.streamarr.server.services.subtitle.SubtitleExtractionExecution;
import com.streamarr.server.services.subtitle.SubtitleExtractionInputsReader;
import com.streamarr.server.services.subtitle.SubtitleExtractionResult;
import com.streamarr.server.services.subtitle.SubtitleExtractor;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.ReportSubtitleExtractionAttemptRequest;
import com.streamarr.transcode.v1.ReportSubtitleExtractionAttemptResponse;
import com.streamarr.transcode.v1.StartSubtitleExtractionCommand;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptReportMetadata;
import com.streamarr.transcode.v1.SubtitleExtractionRequest;
import com.streamarr.transcode.v1.SubtitleExtractionTrack;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("UnitTest")
@DisplayName("Subtitle extraction attempts")
class SubtitleExtractionAttemptsTest {

  private static final UUID WORKER_SESSION_ID = UUID.randomUUID();
  // The attempts visit worker sessions in hash order: this ID hashes to 0 and the next one to 1.
  private static final UUID FIRST_VISITED_SESSION = new UUID(0, 0);
  private static final UUID LATER_VISITED_SESSION = new UUID(0, 1);
  private static final Duration NO_TIMEOUT_IN_THE_TEST = Duration.ofHours(1);
  private static final Duration BOUND = Duration.ofSeconds(5);
  // A report call that has nothing left to write.
  private static final CompletionStage<Void> CLOSED = CompletableFuture.completedFuture(null);
  // No test of these attempts reports one, so the store never writes.
  private static final SubtitleReportTarget UNREPORTED =
      new SubtitleReportTarget(
          List.of(),
          new SubtitleDocumentStore(
              new SubtitleProperties(null, Duration.ofHours(1)),
              new FakeServerSettingsRepository()),
          new SubtitleAttemptFolder(UUID.randomUUID(), UUID.randomUUID()));

  private final List<EstablishWorkerSessionResponse> commands = new CopyOnWriteArrayList<>();
  private final SubtitleExtractionAttempts attempts =
      new SubtitleExtractionAttempts(NO_TIMEOUT_IN_THE_TEST);

  @Test
  @DisplayName(
      "Should keep the attempt running when its worker session ends an attempt that it does not"
          + " run")
  void shouldKeepTheAttemptRunningWhenItsWorkerSessionEndsAnAttemptThatItDoesNotRun() {
    attempts.connect(WORKER_SESSION_ID, registration(1), commands::add);
    attempts.start(request(UUID.randomUUID()).build(), UNREPORTED).orElseThrow();

    assertThat(attempts.endWithoutReport(WORKER_SESSION_ID, UUID.randomUUID())).isFalse();
    assertThat(currentCapacity())
        .isEqualTo(SubtitleExtractionCapacity.builder().waitedAttempts(1).build());
  }

  @Test
  @DisplayName("Should keep the attempt running when another worker session ends it")
  void shouldKeepTheAttemptRunningWhenAnotherWorkerSessionEndsIt() {
    var attemptId = UUID.randomUUID();
    attempts.connect(WORKER_SESSION_ID, registration(1), commands::add);
    attempts.start(request(attemptId).build(), UNREPORTED).orElseThrow();

    assertThat(attempts.endWithoutReport(UUID.randomUUID(), attemptId)).isFalse();
    assertThat(currentCapacity())
        .isEqualTo(SubtitleExtractionCapacity.builder().waitedAttempts(1).build());
  }

  @Test
  @DisplayName("Should send no second start command when an attempt with the same id still runs")
  void shouldSendNoSecondStartCommandWhenAnAttemptWithTheSameIdStillRuns() {
    var request = request(UUID.randomUUID()).build();
    attempts.connect(WORKER_SESSION_ID, registration(2), commands::add);
    attempts.start(request, UNREPORTED).orElseThrow();

    assertThat(attempts.start(request, UNREPORTED)).isEmpty();
    assertThat(commands).hasSize(1);
    assertThat(currentCapacity())
        .isEqualTo(SubtitleExtractionCapacity.builder().freeUnits(1).waitedAttempts(1).build());
  }

  @Test
  @DisplayName(
      "Should start no attempt when no worker session runs the attempt's subtitle extraction"
          + " version")
  void shouldStartNoAttemptWhenNoWorkerSessionRunsTheAttemptsSubtitleExtractionVersion() {
    attempts.connect(WORKER_SESSION_ID, registration(1), commands::add);

    var started =
        attempts.start(
            request(UUID.randomUUID())
                .setSubtitleExtractionVersion(SubtitleExtractionVersion.TEXT_SUBTITLES + 1)
                .build(),
            UNREPORTED);

    assertThat(started).isEmpty();
    assertThat(commands).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start no attempt when no worker session holds the attempt's source namespace")
  void shouldStartNoAttemptWhenNoWorkerSessionHoldsTheAttemptsSourceNamespace() {
    attempts.connect(WORKER_SESSION_ID, registration(1), commands::add);

    var started =
        attempts.start(
            request(UUID.randomUUID())
                .setSource(source().setSourceNamespaceId(toProto(UUID.randomUUID())))
                .build(),
            UNREPORTED);

    assertThat(started).isEmpty();
    assertThat(commands).isEmpty();
  }

  @Test
  @DisplayName(
      "Should leave every running attempt untaken and free its units when its worker session ends")
  void shouldLeaveEveryRunningAttemptUntakenAndFreeItsUnitsWhenItsWorkerSessionEnds()
      throws Exception {
    var attemptId = UUID.randomUUID();
    attempts.connect(WORKER_SESSION_ID, registration(1), commands::add);
    var running = attempts.start(request(attemptId).build(), UNREPORTED).orElseThrow();

    attempts.disconnect(WORKER_SESSION_ID);

    assertThat(running.awaitEnd()).isEmpty();
    assertThat(currentCapacity()).isEqualTo(SubtitleExtractionCapacity.NONE);
    assertThat(attempts.endWithoutReport(WORKER_SESSION_ID, attemptId)).isFalse();
  }

  @Test
  @DisplayName(
      "Should keep the unit of a timed-out attempt taken without counting the attempt as waited")
  void shouldKeepTheUnitOfATimedOutAttemptTakenWithoutCountingTheAttemptAsWaited()
      throws Exception {
    var timingOut = new SubtitleExtractionAttempts(Duration.ofNanos(1));
    timingOut.connect(WORKER_SESSION_ID, registration(2), commands::add);
    var running = timingOut.start(request(UUID.randomUUID()).build(), UNREPORTED).orElseThrow();

    assertThat(running.awaitEnd()).contains(new SubtitleExtractionAttemptEnd.EndedWithoutReport());
    assertThat(timingOut.capacity(SOURCE_NAMESPACE_ID, SubtitleExtractionVersion.TEXT_SUBTITLES))
        .isEqualTo(SubtitleExtractionCapacity.builder().freeUnits(1).build());
  }

  // The execution has ended by then, so no check that its end prompted saw the unit free.
  @Test
  @DisplayName(
      "Should report freed subtitle extraction capacity when the worker ends an attempt that the"
          + " server stopped waiting for")
  void shouldReportFreedSubtitleExtractionCapacityWhenTheWorkerEndsAnAttemptNoLongerWaitedFor() {
    var events = new CapturingEventPublisher();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().eventPublisher(events));
    var sessions = listener.sessions();
    var worker = ReportingWorker.connect(listener, registration(1), controlStream(commands::add));
    var attemptId = UUID.randomUUID();
    sessions
        .startSubtitleExtraction(request(attemptId).build(), UNREPORTED)
        .orElseThrow()
        .stopWaiting();
    assertThat(capacityOf(sessions)).isEqualTo(SubtitleExtractionCapacity.NONE);
    events.clear();

    worker.endSubtitleExtractionWithoutReport(attemptId);

    assertThat(capacityOf(sessions))
        .isEqualTo(SubtitleExtractionCapacity.builder().freeUnits(1).build());
    assertThat(events.getEventsOfType(WorkerCapacityGrantedEvent.class))
        .containsExactly(
            new WorkerCapacityGrantedEvent(
                Set.of(WorkerCapacityGrantedEvent.Kind.SUBTITLE_EXTRACTION)));
  }

  @Test
  @DisplayName(
      "Should leave the attempt untaken, send no other worker session the start and free the unit"
          + " when the first session cannot receive the start command")
  void shouldLeaveTheAttemptUntakenAndSendNoOtherSessionTheStartWhenTheFirstCannotReceiveIt() {
    attempts.connect(FIRST_VISITED_SESSION, registration(1), _ -> false);
    attempts.connect(LATER_VISITED_SESSION, registration(1), commands::add);

    assertThat(attempts.start(request(UUID.randomUUID()).build(), UNREPORTED)).isEmpty();
    assertThat(commands).isEmpty();
    assertThat(currentCapacity())
        .isEqualTo(SubtitleExtractionCapacity.builder().freeUnits(2).build());
  }

  @Test
  @DisplayName(
      "Should leave the attempt untaken and free the unit when the worker's control stream is"
          + " gone before its disconnect")
  void shouldLeaveTheAttemptUntakenAndFreeTheUnitWhenTheControlStreamIsGoneBeforeItsDisconnect() {
    var listener =
        InProcessListener.serving(
            InProcessListener.defaultSessions()
                .configuration(
                    WorkerSessionServerConfiguration.builder()
                        .subtitleExtractionTimeout(Duration.ofNanos(1))
                        .build()));
    var sessions = listener.sessions();
    var registration = registration(1);
    ReportingWorker.connect(listener, registration, controlStream(_ -> false));

    assertThat(sessions.startSubtitleExtraction(request(UUID.randomUUID()).build(), UNREPORTED))
        .isEmpty();
    assertThat(capacityOf(sessions))
        .isEqualTo(SubtitleExtractionCapacity.builder().freeUnits(1).build());
  }

  @Test
  @DisplayName(
      "Should withhold the worker session's capacity when its acceptance is still being sent")
  void shouldWithholdTheWorkerSessionsCapacityWhenItsAcceptanceIsStillBeingSent() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration(1);
    var capacityAtAcceptance = new CopyOnWriteArrayList<SubtitleExtractionCapacity>();

    ReportingWorker.connect(
        listener, registration, onAcceptance(() -> capacityAtAcceptance.add(capacityOf(sessions))));

    assertThat(capacityAtAcceptance).containsExactly(SubtitleExtractionCapacity.NONE);
    assertThat(capacityOf(sessions))
        .isEqualTo(SubtitleExtractionCapacity.builder().freeUnits(1).build());
  }

  @Test
  @DisplayName(
      "Should leave an attempt untaken when it starts while the worker session's acceptance is"
          + " being sent")
  void shouldLeaveAnAttemptUntakenWhenItStartsWhileTheSessionsAcceptanceIsSent() throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration(1);
    var worker = new HeldAcceptance();

    var starting =
        new FutureTask<>(
            () -> sessions.startSubtitleExtraction(request(UUID.randomUUID()).build(), UNREPORTED));

    try (var registering =
        BoundedTask.start(() -> ReportingWorker.connect(listener, registration, worker))) {
      try {
        worker.awaitArrival();
        Thread.startVirtualThread(starting);
        assertThat(starting.get(BOUND.toNanos(), TimeUnit.NANOSECONDS)).isEmpty();
      } finally {
        worker.released.countDown();
      }

      registering.await(BOUND);
    }

    assertThat(sessions.startSubtitleExtraction(request(UUID.randomUUID()).build(), UNREPORTED))
        .isPresent();
    assertThat(worker.received)
        .containsExactly(
            EstablishWorkerSessionResponse.CommandCase.SESSION_ACCEPTED,
            EstablishWorkerSessionResponse.CommandCase.START_SUBTITLE_EXTRACTION);
  }

  @Test
  @DisplayName(
      "Should never offer the worker session's capacity when the session's acceptance cannot"
          + " reach the worker")
  void shouldNeverOfferTheWorkerSessionsCapacityWhenTheSessionsAcceptanceCannotReachTheWorker() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration(1);
    var capacityAtAcceptance = new CopyOnWriteArrayList<SubtitleExtractionCapacity>();
    var cancelledCall = cancelledAtAcceptance(sessions, capacityAtAcceptance);

    assertThatThrownBy(() -> ReportingWorker.connect(listener, registration, cancelledCall))
        .isInstanceOf(StatusRuntimeException.class);

    assertThat(capacityAtAcceptance)
        .as("Capacity while the acceptance was being sent")
        .containsExactly(SubtitleExtractionCapacity.NONE);
    assertThat(capacityOf(sessions)).isEqualTo(SubtitleExtractionCapacity.NONE);
  }

  @Test
  @DisplayName(
      "Should keep the connected worker session's capacity and running attempt when its"
          + " replacement's acceptance cannot reach the worker")
  void shouldKeepTheConnectedSessionsCapacityAndRunningAttemptWhenItsReplacementCannotBeAccepted()
      throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration(2);
    var workerId = workerId(registration);
    var connected = ReportingWorker.connect(listener, registration, controlStream(commands::add));
    var attemptId = UUID.randomUUID();
    var running =
        sessions.startSubtitleExtraction(request(attemptId).build(), UNREPORTED).orElseThrow();
    var capacityAtAcceptance = new CopyOnWriteArrayList<SubtitleExtractionCapacity>();
    var cancelledCall = cancelledAtAcceptance(sessions, capacityAtAcceptance);

    assertThatThrownBy(() -> ReportingWorker.connect(listener, registration, cancelledCall))
        .isInstanceOf(StatusRuntimeException.class);

    assertThat(capacityAtAcceptance)
        .as("Capacity while the replacement's acceptance was being sent")
        .containsExactly(
            SubtitleExtractionCapacity.builder().freeUnits(1).waitedAttempts(1).build());
    assertThat(capacityOf(sessions))
        .isEqualTo(SubtitleExtractionCapacity.builder().freeUnits(1).waitedAttempts(1).build());
    connected.endSubtitleExtractionWithoutReport(attemptId);
    try (var end = BoundedTask.start(running::awaitEnd)) {
      assertThat(end.await(BOUND))
          .as("The connected session still runs the attempt")
          .contains(new SubtitleExtractionAttemptEnd.EndedWithoutReport());
    }
  }

  @Test
  @DisplayName(
      "Should leave the attempt untaken once its early report call can write no more, send no"
          + " other worker session the start and leave no file after the execution when the send"
          + " fails")
  void shouldLeaveTheAttemptUntakenOnceItsEarlyReportCallCanWriteNoMoreWhenTheSendFails(
      @TempDir Path folder) throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var send = new HeldSend(false);
    var starts = new CopyOnWriteArrayList<StartSubtitleExtractionCommand>();
    // Either session may get the start first. Its send is held and fails; any later one succeeds.
    Predicate<EstablishWorkerSessionResponse> firstSendHeld =
        command -> {
          starts.add(command.getStartSubtitleExtraction());
          return starts.size() > 1 || send.test(command);
        };
    var first = registration(1);
    var second = registration(1);
    var workers =
        Map.of(
            first.getWorker(),
            ReportingWorker.connect(listener, first, controlStream(firstSendHeld)),
            second.getWorker(),
            ReportingWorker.connect(listener, second, controlStream(firstSendHeld)));
    var registrations = Map.of(first.getWorker(), first, second.getWorker(), second);
    var storage = Files.createDirectories(folder.resolve("subtitles"));
    var creation =
        new HeldCreation(new SubtitleProperties(storage.toString(), Duration.ofHours(1)));
    var extractor = new AttemptsExtractor(sessions, creation, storage);
    var document = ByteString.copyFromUtf8("WEBVTT\n");
    var header =
        ReportSubtitleExtractionAttemptRequest.newBuilder()
            .setDocument(
                documentHeader(0, SUBTITLE_DOCUMENT_FORMAT_WEBVTT)
                    .setContentLengthBytes(document.size()))
            .build();
    var earlyAnswer = new ReportAnswer();
    var execution = executionOver(extractor, creation, folder.resolve("film.mkv"));

    try (var executing = BoundedTask.start(execution)) {
      assertThat(send.entered.await(BOUND.toNanos(), TimeUnit.NANOSECONDS)).isTrue();
      var held = starts.getFirst();
      var early = workers.get(held.getTarget()).openSubtitleReportCall(earlyAnswer);
      early.onNext(
          metadata(
              registrations.get(held.getTarget()),
              workers.get(held.getTarget()).workerSessionId(),
              held.getRequest()));
      try (var writing = BoundedTask.start(() -> early.onNext(header))) {
        assertThat(creation.entered.await(BOUND.toNanos(), TimeUnit.NANOSECONDS)).isTrue();
        send.released.countDown();
        assertThat(earlyAnswer.ended)
            .succeedsWithin(BOUND)
            .extracting(Status::getCode)
            .isEqualTo(Status.Code.PERMISSION_DENIED);
        // The early call's closing stage is the observer's own, so only the thread shows the wait.
        await().atMost(BOUND).until(executing::isWaiting);

        creation.released.countDown();
        writing.await(BOUND);
      }

      assertThat(executing.await(BOUND)).isEqualTo(new SubtitleExtractionResult.Deferred());
      early.onNext(ReportSubtitleExtractionAttemptRequest.newBuilder().setData(document).build());
    }

    assertThat(extractor.filesWhenStartReturned.join()).hasSize(1);
    assertThat(starts).hasSize(1);
    assertThat(storedFiles(storage)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should end the worker session's attempts without waiting when a start command's send is"
          + " held")
  void shouldEndTheWorkerSessionsAttemptsWithoutWaitingWhenAStartCommandsSendIsHeld()
      throws Exception {
    var send = new HeldSend(true);
    attempts.connect(WORKER_SESSION_ID, registration(1), send);

    try (var start =
        BoundedTask.start(() -> attempts.start(request(UUID.randomUUID()).build(), UNREPORTED))) {
      assertThat(send.entered.await(BOUND.toNanos(), TimeUnit.NANOSECONDS)).isTrue();

      BoundedTask.runWithin(BOUND, () -> attempts.disconnect(WORKER_SESSION_ID));
      send.released.countDown();

      assertThat(start.await(BOUND).orElseThrow().awaitEnd()).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should end the attempt with its report when the worker reports it while the start"
          + " command's send is held")
  void shouldEndTheAttemptWithItsReportWhenTheWorkerReportsItWhileTheStartCommandsSendIsHeld()
      throws Exception {
    var attemptId = UUID.randomUUID();
    var send = new HeldSend(true);
    attempts.connect(WORKER_SESSION_ID, registration(1), send);
    var reported =
        new SubtitleExtractionAttemptEnd.Reported(
            new SubtitleExtractionOutcome.Failed(SubtitleExtractionFailureReason.EXECUTION_FAILED));

    try (var start =
        BoundedTask.start(() -> attempts.start(request(attemptId).build(), UNREPORTED))) {
      assertThat(send.entered.await(BOUND.toNanos(), TimeUnit.NANOSECONDS)).isTrue();

      var admission = attempts.admitReport(WORKER_SESSION_ID, attemptId, _ -> CLOSED);

      assertThat(admission)
          .isInstanceOfSatisfying(
              SubtitleReportAdmission.Admitted.class,
              admitted -> assertThat(admitted.attempt().end(Optional.of(reported))).isTrue());
      send.released.countDown();
      assertThat(start.await(BOUND).orElseThrow().awaitEnd()).contains(reported);
    }
  }

  @Test
  @DisplayName(
      "Should end the report call with CANCELLED and refuse its report when the server stops"
          + " waiting for the attempt")
  void shouldEndTheReportCallWithCancelledAndRefuseItsReportWhenTheServerStopsWaiting()
      throws Exception {
    var attemptId = UUID.randomUUID();
    attempts.connect(WORKER_SESSION_ID, registration(1), commands::add);
    var running = attempts.start(request(attemptId).build(), UNREPORTED).orElseThrow();
    var callEnds = new CopyOnWriteArrayList<Status>();
    var admission =
        attempts.admitReport(
            WORKER_SESSION_ID,
            attemptId,
            status -> {
              callEnds.add(status);
              return CLOSED;
            });

    running.stopWaiting();

    assertThat(callEnds).extracting(Status::getCode).containsExactly(Status.Code.CANCELLED);
    assertThat(admission)
        .isInstanceOfSatisfying(
            SubtitleReportAdmission.Admitted.class,
            admitted ->
                assertThat(
                        admitted
                            .attempt()
                            .end(
                                Optional.of(new SubtitleExtractionAttemptEnd.EndedWithoutReport())))
                    .isFalse());
    assertThat(running.awaitEnd()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep the attempt waited and its unit taken until its open report call can write no"
          + " more when the server stops waiting")
  void shouldKeepTheAttemptWaitedUntilItsOpenReportCallCanWriteNoMoreWhenTheServerStopsWaiting()
      throws Exception {
    var attemptId = UUID.randomUUID();
    attempts.connect(WORKER_SESSION_ID, registration(1), commands::add);
    var running = attempts.start(request(attemptId).build(), UNREPORTED).orElseThrow();
    var call = new ClosingReportCall();
    attempts.admitReport(WORKER_SESSION_ID, attemptId, call);

    try (var stopping = BoundedTask.start(running::stopWaiting)) {
      assertThat(call.ended)
          .succeedsWithin(BOUND)
          .extracting(Status::getCode)
          .isEqualTo(Status.Code.CANCELLED);
      assertThat(currentCapacity())
          .isEqualTo(SubtitleExtractionCapacity.builder().waitedAttempts(1).build());

      call.closed.complete(null);
      stopping.await(BOUND);
    }

    assertThat(running.awaitEnd()).isEmpty();
    assertThat(currentCapacity())
        .isEqualTo(SubtitleExtractionCapacity.builder().freeUnits(1).build());
  }

  @Test
  @DisplayName(
      "Should stop waiting only once the open report call can write no more when the worker has"
          + " ended the attempt without a report")
  void shouldStopWaitingOnlyOnceTheOpenReportCallCanWriteNoMoreWhenTheWorkerHasEndedTheAttempt()
      throws Exception {
    var attemptId = UUID.randomUUID();
    attempts.connect(WORKER_SESSION_ID, registration(1), commands::add);
    var running = attempts.start(request(attemptId).build(), UNREPORTED).orElseThrow();
    var call = new ClosingReportCall();
    attempts.admitReport(WORKER_SESSION_ID, attemptId, call);
    BoundedTask.runWithin(
        BOUND, () -> assertThat(attempts.endWithoutReport(WORKER_SESSION_ID, attemptId)).isTrue());

    try (var stopping =
        BoundedTask.start(() -> {
          running.stopWaiting();
          return call.closed.isDone();
        })) {
      assertThat(call.awaitWaiter()).isTrue();
      call.closed.complete(null);

      assertThat(stopping.await(BOUND)).isTrue();
    }

    assertThat(call.ended)
        .isCompletedWithValueMatching(status -> status.getCode() == Status.Code.PERMISSION_DENIED);
    assertThat(running.awaitEnd()).contains(new SubtitleExtractionAttemptEnd.EndedWithoutReport());
  }

  @Test
  @DisplayName(
      "Should refuse the report call when it names a worker session that the attempts do not"
          + " connect")
  void shouldRefuseTheReportCallWhenItNamesAWorkerSessionThatTheAttemptsDoNotConnect() {
    var attemptId = UUID.randomUUID();
    attempts.connect(WORKER_SESSION_ID, registration(1), commands::add);
    attempts.start(request(attemptId).build(), UNREPORTED).orElseThrow();

    var admission = attempts.admitReport(UUID.randomUUID(), attemptId, _ -> CLOSED);

    assertThat(admission).isEqualTo(new SubtitleReportAdmission.NotOwned());
  }

  @Test
  @DisplayName(
      "Should start no attempt on a worker session that ended while another session's start"
          + " command was held")
  void shouldStartNoAttemptOnAWorkerSessionThatEndedWhileAnotherSessionsStartCommandWasHeld()
      throws Exception {
    var send = new HeldSend(false);
    attempts.connect(FIRST_VISITED_SESSION, registration(1), send);
    attempts.connect(LATER_VISITED_SESSION, registration(1), commands::add);

    try (var start =
        BoundedTask.start(() -> attempts.start(request(UUID.randomUUID()).build(), UNREPORTED))) {
      assertThat(send.entered.await(BOUND.toNanos(), TimeUnit.NANOSECONDS)).isTrue();
      attempts.disconnect(LATER_VISITED_SESSION);
      send.released.countDown();

      assertThat(start.await(BOUND)).isEmpty();
    }

    assertThat(commands).isEmpty();
  }

  @Test
  @DisplayName(
      "Should send no cancel when the server stops waiting for an attempt that its worker ended")
  void shouldSendNoCancelWhenTheServerStopsWaitingForAnAttemptThatItsWorkerEnded()
      throws Exception {
    var attemptId = UUID.randomUUID();
    attempts.connect(WORKER_SESSION_ID, registration(1), commands::add);
    var running = attempts.start(request(attemptId).build(), UNREPORTED).orElseThrow();
    attempts.endWithoutReport(WORKER_SESSION_ID, attemptId);

    running.stopWaiting();

    assertThat(running.awaitEnd()).contains(new SubtitleExtractionAttemptEnd.EndedWithoutReport());
    assertThat(commands).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should tell the worker to cancel once when the server stops waiting for an attempt that"
          + " reached its timeout")
  void shouldTellTheWorkerToCancelOnceWhenTheServerStopsWaitingForAnAttemptThatReachedItsTimeout()
      throws Exception {
    var sent = new LinkedBlockingQueue<EstablishWorkerSessionResponse>();
    var timingOut = new SubtitleExtractionAttempts(Duration.ofNanos(1));
    timingOut.connect(WORKER_SESSION_ID, registration(1), sent::add);
    var running = timingOut.start(request(UUID.randomUUID()).build(), UNREPORTED).orElseThrow();
    assertThat(sent.poll(BOUND.toNanos(), TimeUnit.NANOSECONDS))
        .matches(EstablishWorkerSessionResponse::hasStartSubtitleExtraction);
    assertThat(sent.poll(BOUND.toNanos(), TimeUnit.NANOSECONDS))
        .matches(EstablishWorkerSessionResponse::hasCancelSubtitleExtraction);

    running.stopWaiting();

    assertThat(sent).isEmpty();
  }

  private SubtitleExtractionCapacity currentCapacity() {
    return attempts.capacity(SOURCE_NAMESPACE_ID, SubtitleExtractionVersion.TEXT_SUBTITLES);
  }

  private static WorkerRegistration registration(int subtitleExtractionCapacity) {
    return WorkerRegistration.newBuilder()
        .setWorker(
            WorkerIdentity.newBuilder()
                .setWorkerId(toProto(UUID.randomUUID()))
                .setBootId(toProto(UUID.randomUUID())))
        .setSubtitleExtractionCapacity(subtitleExtractionCapacity)
        .setCapabilities(
            WorkerCapabilities.newBuilder()
                .addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID))
                .addSubtitleExtractionVersions(SubtitleExtractionVersion.TEXT_SUBTITLES))
        .build();
  }

  // Holds the first command's send until the test releases it, then reports it sent or not.
  private static final class HeldSend implements Predicate<EstablishWorkerSessionResponse> {

    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private final boolean sent;

    private HeldSend(boolean sent) {
      this.sent = sent;
    }

    @Override
    public boolean test(EstablishWorkerSessionResponse command) {
      entered.countDown();
      try {
        released.await();
        return sent;
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
  }

  // Records how the attempt ended it, and can write no more once the test closes it.
  private static final class ClosingReportCall implements SubtitleReportSessions.ReportCall {

    private final CompletableFuture<Status> ended = new CompletableFuture<>();
    private final CountDownLatch waited = new CountDownLatch(1);
    private final CompletableFuture<Void> closed = new ClosingStage<>(waited);

    @Override
    public CompletionStage<Void> end(Status status) {
      ended.complete(status);
      return closed;
    }

    private boolean awaitWaiter() throws InterruptedException {
      return waited.await(BOUND.toNanos(), TimeUnit.NANOSECONDS);
    }
  }

  // Counts down the latch as a thread joins this stage or a stage that depends on it.
  private static final class ClosingStage<T> extends CompletableFuture<T> {

    private final CountDownLatch waited;

    private ClosingStage(CountDownLatch waited) {
      this.waited = waited;
    }

    @Override
    public <U> CompletableFuture<U> newIncompleteFuture() {
      return new ClosingStage<>(waited);
    }

    @Override
    public T join() {
      waited.countDown();
      return super.join();
    }
  }

  // Holds the first file's creation until the test releases it, then creates every file.
  private static final class HeldCreation extends SubtitleDocumentStore {

    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);

    private HeldCreation(SubtitleProperties properties) {
      super(properties, new FakeServerSettingsRepository());
    }

    @Override
    public OutputStream create(SubtitleAttemptFolder folder, SubtitleAttemptFile file) {
      entered.countDown();
      try {
        released.await();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
        throw new UncheckedIOException(
            new InterruptedIOException("The creation was interrupted while held"));
      }

      return super.create(folder, file);
    }
  }

  // Runs an attempt on the server's attempts as RemoteSubtitleExtractor runs it.
  // It records the stored files when the start returns, and runs no attempt to its end.
  private static final class AttemptsExtractor implements SubtitleExtractor {

    private final WorkerSessions sessions;
    private final SubtitleDocumentStore store;
    private final Path storage;
    private final CompletableFuture<List<Path>> filesWhenStartReturned = new CompletableFuture<>();

    private AttemptsExtractor(WorkerSessions sessions, SubtitleDocumentStore store, Path storage) {
      this.sessions = sessions;
      this.store = store;
      this.storage = storage;
    }

    @Override
    public boolean hasFreeCapacity() {
      return sessions
              .subtitleExtractionCapacity(
                  SOURCE_NAMESPACE_ID, SubtitleExtractionVersion.TEXT_SUBTITLES)
              .freeUnits()
          > 0;
    }

    @Override
    public Optional<SubtitleExtractionAttemptEnd> extract(SubtitleExtractionAttempt attempt) {
      var started =
          sessions.startSubtitleExtraction(
              request(attempt.attemptId()).build(),
              new SubtitleReportTarget(attempt.inputs().tracks(), store, attempt.folder()));
      try {
        filesWhenStartReturned.complete(storedFiles(storage));
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }

      assertThat(started).as("No worker session takes the attempt").isEmpty();
      return Optional.empty();
    }
  }

  // An execution of a probed source file whose one SubRip stream the attempt extracts.
  private static Callable<SubtitleExtractionResult> executionOver(
      SubtitleExtractor extractor, SubtitleDocumentStore store, Path source) throws IOException {
    Files.writeString(source, "media bytes");
    var snapshot = SourceFileSnapshot.of(Files.readAttributes(source, BasicFileAttributes.class));
    var mediaFileId = UUID.randomUUID();
    var outcomes = new FakeMediaFileContainerInfoRepository();
    assertThat(
            outcomes.publish(probedWith(mediaFileId, snapshot, subtitleStream(2, "subrip", "eng"))))
        .isTrue();
    var execution =
        SubtitleExtractionExecution.builder()
            .inputs(
                new SubtitleExtractionInputsReader(
                    new PersistedProbeReader(outcomes), FileSystems.getDefault()))
            .extractor(extractor)
            .store(store)
            .repository(new FakeSubtitleExtractionRepository())
            .fileSystem(FileSystems.getDefault())
            .build();
    var request =
        SubtitleExtractionTaskRequest.builder()
            .mediaFileId(mediaFileId)
            .filepathUri(FilepathCodec.encode(source))
            .snapshot(snapshot)
            .build();
    return () -> execution.execute(request);
  }

  // The server's side of a report call, which records the status that ends the call.
  private static final class ReportAnswer
      implements StreamObserver<ReportSubtitleExtractionAttemptResponse> {

    private final CompletableFuture<Status> ended = new CompletableFuture<>();

    @Override
    public void onNext(ReportSubtitleExtractionAttemptResponse response) {
      // The tests read only how the call ends.
    }

    @Override
    public void onError(Throwable error) {
      ended.complete(Status.fromThrowable(error));
    }

    @Override
    public void onCompleted() {
      ended.complete(Status.OK);
    }
  }

  // The first request of a report call of the worker session's attempt.
  private static ReportSubtitleExtractionAttemptRequest metadata(
      WorkerRegistration registration, UUID workerSessionId, SubtitleExtractionRequest request) {
    return ReportSubtitleExtractionAttemptRequest.newBuilder()
        .setMetadata(
            SubtitleExtractionAttemptReportMetadata.newBuilder()
                .setWorkerSessionId(toProto(workerSessionId))
                .setWorker(registration.getWorker())
                .setSubtitleExtractionAttemptId(request.getSubtitleExtractionAttemptId()))
        .build();
  }

  private static UUID workerId(WorkerRegistration registration) {
    return fromProto(registration.getWorker().getWorkerId());
  }

  private static List<Path> storedFiles(Path storage) throws IOException {
    try (var files = Files.walk(storage)) {
      return files.filter(Files::isRegularFile).toList();
    }
  }

  // A worker's call that accepts its session and fails each command that sends refuses, as the
  // call of a worker that died fails every send before the registry processes its disconnect.
  private static StreamObserver<EstablishWorkerSessionResponse> controlStream(
      Predicate<EstablishWorkerSessionResponse> sends) {
    return new StreamObserver<>() {
      @Override
      public void onNext(EstablishWorkerSessionResponse response) {
        if (!response.hasSessionAccepted() && !sends.test(response)) {
          throw Status.CANCELLED.withDescription("call already cancelled").asRuntimeException();
        }
      }

      @Override
      public void onError(Throwable error) {
        // The tests observe only the commands that the server sends.
      }

      @Override
      public void onCompleted() {
        // The tests observe only the commands that the server sends.
      }
    };
  }

  // A worker's call that runs the action as the session's acceptance arrives.
  private static StreamObserver<EstablishWorkerSessionResponse> onAcceptance(Runnable action) {
    return new StreamObserver<>() {
      @Override
      public void onNext(EstablishWorkerSessionResponse response) {
        if (response.hasSessionAccepted()) {
          action.run();
        }
      }

      @Override
      public void onError(Throwable error) {
        // The tests observe the server as the acceptance arrives.
      }

      @Override
      public void onCompleted() {
        // The tests observe the server as the acceptance arrives.
      }
    };
  }

  // A worker's call that is cancelled as the session's acceptance arrives, after it reads the
  // capacity that the server offers at that moment.
  private static StreamObserver<EstablishWorkerSessionResponse> cancelledAtAcceptance(
      WorkerSessions sessions, List<SubtitleExtractionCapacity> capacityAtAcceptance) {
    return onAcceptance(() -> {
      capacityAtAcceptance.add(capacityOf(sessions));
      throw Status.CANCELLED.withDescription("call already cancelled").asRuntimeException();
    });
  }

  // A worker's call that holds the session's acceptance until the test releases it, and receives
  // the acceptance and every later command in the order that they reach it.
  private static final class HeldAcceptance
      implements StreamObserver<EstablishWorkerSessionResponse> {

    private final CountDownLatch arrived = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private final List<EstablishWorkerSessionResponse.CommandCase> received =
        new CopyOnWriteArrayList<>();

    private void awaitArrival() throws InterruptedException {
      assertThat(arrived.await(BOUND.toNanos(), TimeUnit.NANOSECONDS))
          .as("The session's acceptance reached the worker")
          .isTrue();
    }

    @Override
    public void onNext(EstablishWorkerSessionResponse response) {
      if (response.hasSessionAccepted()) {
        arrived.countDown();
        awaitRelease();
      }

      received.add(response.getCommandCase());
    }

    private void awaitRelease() {
      try {
        assertThat(released.await(BOUND.toNanos(), TimeUnit.NANOSECONDS)).isTrue();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }

    @Override
    public void onError(Throwable error) {
      // The test observes only the commands that the server sends.
    }

    @Override
    public void onCompleted() {
      // The test observes only the commands that the server sends.
    }
  }

  private static SubtitleExtractionCapacity capacityOf(WorkerSessions sessions) {
    return sessions.subtitleExtractionCapacity(
        SOURCE_NAMESPACE_ID, SubtitleExtractionVersion.TEXT_SUBTITLES);
  }

  private static SubtitleExtractionRequest.Builder request(UUID attemptId) {
    return SubtitleExtractionRequest.newBuilder()
        .setSubtitleExtractionAttemptId(toProto(attemptId))
        .setSubtitleExtractionVersion(SubtitleExtractionVersion.TEXT_SUBTITLES)
        .setSource(source())
        .addTracks(SubtitleExtractionTrack.newBuilder().setStreamIndex(2));
  }

  private static MediaSourceRef.Builder source() {
    return MediaSourceRef.newBuilder()
        .setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID))
        .setRelativeKey("film.mkv");
  }
}
