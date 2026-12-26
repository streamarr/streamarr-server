package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.choosingPauses;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.collecting;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.newViewerStatus;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.startBlocked;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.variantJob;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.GatedDispatchObserver;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptCompleted;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VideoCodecFamily;
import com.streamarr.transcode.v1.VideoEncodersChanged;
import io.grpc.Status;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Job Attempt Tests")
class JobAttemptsTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  @Test
  @DisplayName(
      "Should keep a job attempt on the first worker when another worker is offered the same"
          + " attempt")
  void shouldKeepAJobAttemptOnTheFirstWorkerWhenAnotherWorkerIsOfferedTheSameAttempt() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var owner = ReportingWorker.connect(listener, registration(UUID.randomUUID(), 2));
    var otherResponses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
    var other =
        ReportingWorker.connect(
            listener, registration(UUID.randomUUID(), 1), collecting(otherResponses));
    var job = variantJob();
    assertThat(sessions.dispatchTo(owner.executionTarget(), registered(job), Optional.empty()))
        .isInstanceOf(JobDispatch.Dispatched.class);

    assertThat(sessions.dispatchTo(other.executionTarget(), registered(job), Optional.empty()))
        .isInstanceOf(JobDispatch.Refused.class);
    assertThat(sessions.dispatchTo(owner.executionTarget(), registered(job), Optional.empty()))
        .isInstanceOf(JobDispatch.Refused.class);

    assertThat(otherResponses).noneMatch(EstablishWorkerSessionResponse::hasStartVariant);
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isEqualTo(2);
    owner.reportStopped(job.getJobAttemptId());
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "Should keep a job attempt on the worker it moved to when the first worker ends it again and"
          + " disconnects")
  void shouldKeepAJobAttemptOnTheWorkerItMovedToWhenTheFirstWorkerEndsItAgainAndDisconnects() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var first = ReportingWorker.connect(listener, registration(UUID.randomUUID(), 1));
    var next = ReportingWorker.connect(listener, registration(UUID.randomUUID(), 1));
    var job = variantJob();
    var stream = fromProto(job.getStreamSessionId());
    assertThat(sessions.dispatchTo(first.executionTarget(), registered(job), Optional.empty()))
        .isInstanceOf(JobDispatch.Dispatched.class);
    first.reportStopped(job.getJobAttemptId());
    assertThat(sessions.dispatchTo(next.executionTarget(), registered(job), Optional.empty()))
        .isInstanceOf(JobDispatch.Dispatched.class);

    first.reportStopped(job.getJobAttemptId());
    first.disconnect();

    assertThat(sessions.runningExecutionTarget(reg(stream), "720p"))
        .contains(next.executionTarget());
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isZero();
    next.reportStopped(job.getJobAttemptId());
    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
  }

  @Test
  @DisplayName(
      "Should refuse an admitted upload without storing it when its worker disconnects before the"
          + " publication")
  void shouldRefuseAnAdmittedUploadWithoutStoringItWhenItsWorkerDisconnectsBeforeThePublication() {
    var store = new ScriptedSegmentStore();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().segmentStore(store));
    var sessions = listener.sessions();
    var worker = ReportingWorker.connect(listener, registration());
    var job = variantJob();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    store.publishNextAs(() -> {
      throw new AssertionError("A disconnected worker's upload reached the segment store");
    });
    var upload = worker.startUpload(worker.segmentOf(job, SegmentNames.mediaSegmentName(0)));
    upload.sendData();
    assertThat(upload.isEnded()).isFalse();

    worker.disconnect();

    assertThat(upload.complete().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(sessions.isRunning(reg(fromProto(job.getStreamSessionId())), "720p")).isFalse();
  }

  @Test
  @DisplayName(
      "Should refuse an upload and announce no segment when its worker disconnects and its stream"
          + " session ends before the store publishes it")
  void
      shouldRefuseAnUploadAndAnnounceNoSegmentWhenItsWorkerDisconnectsAndItsSessionEndsBeforeTheStorePublishesIt() {
    var store = new ScriptedSegmentStore();
    var events = new CapturingEventPublisher();
    var listener =
        InProcessListener.serving(
            InProcessListener.defaultSessions().segmentStore(store).eventPublisher(events));
    var worker = ReportingWorker.connect(listener, registration());
    var job = variantJob();
    assertThat(listener.sessions().dispatch(registered(job), Optional.empty())).isPresent();
    store.publishNextAs(() -> {
      worker.disconnect();
      return SegmentPublication.STREAM_SESSION_ENDED;
    });

    var answer = worker.upload(worker.segmentOf(job, SegmentNames.mediaSegmentName(0)));

    assertThat(answer.getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(events.getEventsOfType(MediaSegmentPublishedEvent.class)).isEmpty();
    assertThat(events.getEventsOfType(MediaSegmentStoredEvent.class)).isEmpty();
  }

  @Test
  @DisplayName("Should stop a job attempt before its publication ends when it is stopped during it")
  void shouldStopAJobAttemptBeforeItsPublicationEndsWhenItIsStoppedDuringIt() throws Exception {
    var publishing = PublishingAttempt.dispatch();

    publishing.publishWhile(() -> {
      assertThat(
              publishing.sessions().stopVariant(reg(publishing.stream()), "720p", publishing.id()))
          .isTrue();
      publishing.assertStopped();
    });

    publishing.assertStopped();
  }

  @Test
  @DisplayName(
      "Should end a job attempt before its publication ends when its worker reports it failed"
          + " during it")
  void shouldEndAJobAttemptBeforeItsPublicationEndsWhenItsWorkerReportsItFailedDuringIt()
      throws Exception {
    var publishing = PublishingAttempt.dispatch();
    var failed =
        JobAttemptFailed.newBuilder().setJobAttemptId(publishing.job().getJobAttemptId()).build();

    publishing.publishWhile(() -> {
      publishing.worker().reportFailed(failed);
      publishing.assertEnded();
    });

    publishing.assertEnded();
  }

  @Test
  @DisplayName(
      "Should end a job attempt before its publication ends when its worker reports it completed"
          + " during it")
  void shouldEndAJobAttemptBeforeItsPublicationEndsWhenItsWorkerReportsItCompletedDuringIt()
      throws Exception {
    var publishing = PublishingAttempt.dispatch();
    var completed =
        JobAttemptCompleted.newBuilder()
            .setJobAttemptId(publishing.job().getJobAttemptId())
            .build();

    publishing.publishWhile(() -> {
      publishing.worker().reportCompleted(completed);
      publishing.assertEnded();
    });

    publishing.assertEnded();
  }

  @Test
  @DisplayName(
      "Should stop a job attempt before its publication ends when its stream session ends during"
          + " it")
  void shouldStopAJobAttemptBeforeItsPublicationEndsWhenItsStreamSessionEndsDuringIt()
      throws Exception {
    var publishing = PublishingAttempt.dispatch();

    publishing.publishWhile(() -> {
      publishing.sessions().stopStreamSessionAndForgetFailures(reg(publishing.stream()));
      publishing.assertStopped();
    });

    publishing.assertStopped();
  }

  enum EndDuringThePublication {
    THE_SERVER_STOPS_IT {
      @Override
      void happen(PublishingAttempt attempt) {
        attempt.sessions().stopVariant(reg(attempt.stream()), "720p", attempt.id());
      }
    },
    ITS_WORKER_REPORTS_A_FAILURE {
      @Override
      void happen(PublishingAttempt attempt) {
        attempt
            .worker()
            .reportFailed(
                JobAttemptFailed.newBuilder()
                    .setJobAttemptId(attempt.job().getJobAttemptId())
                    .build());
      }
    };

    abstract void happen(PublishingAttempt attempt);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(EndDuringThePublication.class)
  @DisplayName(
      "Should count no initialization segment mismatch when the job attempt ended while the server"
          + " compared its initialization segment")
  void shouldCountNoInitializationSegmentMismatchWhenTheJobAttemptEndedDuringTheComparison(
      EndDuringThePublication end) throws Exception {
    var publishing = PublishingAttempt.dispatch();

    var answer =
        publishing.uploadWhile(
            () -> end.happen(publishing),
            SegmentNames.INITIALIZATION_SEGMENT_NAME,
            SegmentPublication.INITIALIZATION_SEGMENT_DIFFERS);

    assertThat(answer.getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(InitializationSegmentMismatchMetric.count(publishing.meters())).isZero();
  }

  @Test
  @DisplayName(
      "Should start only one of two job attempts sent to one worker at once when it has one free"
          + " slot")
  void shouldStartOnlyOneOfTwoJobAttemptsSentToOneWorkerAtOnceWhenItHasOneFreeSlot()
      throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var gate = new GatedDispatchObserver();
    var target = ReportingWorker.connect(listener, registration(), gate).executionTarget();
    var first = variantJob();
    var second = variantJob();
    var competing =
        new FutureTask<>(() -> sessions.dispatchTo(target, registered(second), Optional.empty()));

    try (var sending =
        BoundedTask.start(() -> sessions.dispatchTo(target, registered(first), Optional.empty()))) {
      try {
        assertThat(gate.dispatchReached.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
        startBlocked(competing);
      } finally {
        gate.dispatchRelease.countDown();
      }

      assertThat(sending.await(BOUND)).isInstanceOf(JobDispatch.Dispatched.class);
      assertThat(competing.get(BOUND.toSeconds(), TimeUnit.SECONDS))
          .isInstanceOf(JobDispatch.Refused.class);
    }

    assertThat(gate.commands)
        .containsExactly(
            EstablishWorkerSessionResponse.CommandCase.SESSION_ACCEPTED,
            EstablishWorkerSessionResponse.CommandCase.START_VARIANT);
    assertThat(sessions.isRunning(reg(fromProto(first.getStreamSessionId())), "720p")).isTrue();
  }

  enum WhileTheStopWaits {
    NOTHING_ELSE_HAPPENS(true) {
      @Override
      void happen(ReportingWorker worker) {
        // The stop reaches the worker once the stream frees, and then the slot frees.
      }

      @Override
      List<String> variantCommands(UUID stopped, UUID next) {
        return List.of("start " + stopped, "stop " + stopped, "start " + next);
      }
    },
    // The drain ends the attempt before the stream frees, so the stop finds nothing to stop.
    THE_WORKER_DISCONNECTS(false) {
      @Override
      void happen(ReportingWorker worker) {
        worker.disconnect();
      }

      @Override
      List<String> variantCommands(UUID stopped, UUID next) {
        return List.of("start " + stopped);
      }
    };

    private final boolean stopsTheAttempt;

    WhileTheStopWaits(boolean stopsTheAttempt) {
      this.stopsTheAttempt = stopsTheAttempt;
    }

    abstract void happen(ReportingWorker worker);

    abstract List<String> variantCommands(UUID stopped, UUID next);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(WhileTheStopWaits.class)
  @DisplayName(
      "Should send a stop only to a running job attempt, before its slot frees, when the stop"
          + " waits for the worker's stream")
  void shouldSendAStopOnlyToARunningAttemptBeforeItsSlotFreesWhenTheStopWaitsForTheStream(
      WhileTheStopWaits event) throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var stream = new ParkedWorkerStream(EstablishWorkerSessionResponse::hasUpdateViewerStatus);
    var worker = ReportingWorker.connect(listener, choosingPauses(registration()), stream);
    var target = worker.executionTarget();
    var stopped = variantJob();
    var next = variantJob();
    var stoppedStream = fromProto(stopped.getStreamSessionId());
    assertThat(sessions.dispatchTo(target, registered(stopped), Optional.empty()))
        .isInstanceOf(JobDispatch.Dispatched.class);
    var stop =
        new FutureTask<>(() ->
            sessions.stopVariant(reg(stoppedStream), "720p", fromProto(stopped.getJobAttemptId())));

    try (var wake = sessions.heldSegmentRequests().nextWake(reg(stoppedStream), "720p");
        var writing =
            BoundedTask.start(() ->
                sessions.sendViewerStatus(
                    fromProto(stopped.getJobAttemptId()), newViewerStatus()))) {
      try {
        stream.awaitParked(BOUND);
        startBlocked(stop);
        assertThat(wake.await(Duration.ZERO))
            .as("a request woke before the stop was sent")
            .isFalse();
        assertThat(sessions.dispatchTo(target, registered(next), Optional.empty()))
            .isInstanceOf(JobDispatch.Refused.class);
        event.happen(worker);
      } finally {
        stream.release();
      }

      writing.await(BOUND);
      assertThat(stop.get(BOUND.toSeconds(), TimeUnit.SECONDS)).isEqualTo(event.stopsTheAttempt);
      assertThat(wake.await(BOUND)).isTrue();
    }

    assertThat(
            sessions.dispatchTo(target, registered(next), Optional.empty())
                instanceof JobDispatch.Dispatched)
        .as("the next job attempt started")
        .isEqualTo(event.stopsTheAttempt);
    assertThat(stream.variantCommands())
        .containsExactlyElementsOf(
            event.variantCommands(
                fromProto(stopped.getJobAttemptId()), fromProto(next.getJobAttemptId())));
  }

  @Test
  @DisplayName(
      "Should handle the worker's reports on its other job attempts, other workers and the running"
          + " check when a segment publication is in flight")
  void shouldHandleTheWorkersOtherReportsOtherWorkersAndTheRunningCheckWhenAPublicationIsInFlight()
      throws Exception {
    var store = new ScriptedSegmentStore();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().segmentStore(store));
    var sessions = listener.sessions();
    var worker = ReportingWorker.connect(listener, registration(UUID.randomUUID(), 5));
    var jobs = Stream.generate(LiveWorkerConnectionRegistryFixture::variantJob).limit(5).toList();
    jobs.forEach(
        job -> assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent());
    var publishing = jobs.get(0);
    var started = jobs.get(1);
    var failed = jobs.get(2);
    var completed = jobs.get(3);
    var stopped = jobs.get(4);

    try (var during = new DuringPublication()) {
      store.publishNextAs(() -> {
        during.run(
            "JOB_ATTEMPT_STARTED",
            () ->
                worker.reportStarted(
                    JobAttemptStarted.newBuilder()
                        .setJobAttemptId(started.getJobAttemptId())
                        .build()));
        during.run(
            "JOB_ATTEMPT_FAILED",
            () ->
                worker.reportFailed(
                    JobAttemptFailed.newBuilder()
                        .setJobAttemptId(failed.getJobAttemptId())
                        .build()));
        during.run(
            "JOB_ATTEMPT_COMPLETED",
            () ->
                worker.reportCompleted(
                    JobAttemptCompleted.newBuilder()
                        .setJobAttemptId(completed.getJobAttemptId())
                        .build()));
        during.run("JOB_ATTEMPT_STOPPED", () -> worker.reportStopped(stopped.getJobAttemptId()));
        during.run(
            "VIDEO_ENCODERS_CHANGED",
            () ->
                worker.reportVideoEncoders(
                    VideoEncodersChanged.newBuilder()
                        .addVideoEncoders(
                            softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_AV1, "libsvtav1"))
                        .build()));
        during.run(
            "another worker's registration and disconnect",
            () ->
                ReportingWorker.connect(listener, registration(UUID.randomUUID(), 1)).disconnect());
        during.run("the running check", () -> assertThat(isRunning(sessions, publishing)).isTrue());
        return SegmentPublication.PUBLISHED;
      });

      var upload = worker.upload(worker.segmentOf(publishing, SegmentNames.mediaSegmentName(0)));

      assertThat(during.stalled()).isEmpty();
      during.join();
      assertThat(upload.isOk()).isTrue();
    }

    assertThat(Stream.of(publishing, started)).allMatch(job -> isRunning(sessions, job));
    assertThat(Stream.of(failed, completed, stopped)).noneMatch(job -> isRunning(sessions, job));
    assertThat(
            sessions
                .verifiedVideoCodecFamiliesByWorker(SOURCE_NAMESPACE_ID)
                .getFirst()
                .codecFamilies())
        .containsExactly("av1");
  }

  @Test
  @DisplayName(
      "Should install a reconnecting worker's replacement without waiting, and still store the"
          + " segment, when its segment publication is in flight")
  void shouldInstallAReconnectingWorkersReplacementWithoutWaitingWhenItsPublicationIsInFlight()
      throws Exception {
    var store = new ScriptedSegmentStore();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().segmentStore(store));
    var worker = ReportingWorker.connect(listener, registration());
    var job = variantJob();
    assertThat(listener.sessions().dispatch(registered(job), Optional.empty())).isPresent();
    var replaced = worker.workerSessionId();

    try (var during = new DuringPublication()) {
      store.publishNextAs(() -> {
        during.run("the reconnect", worker::reconnect);
        return SegmentPublication.PUBLISHED;
      });

      var upload = worker.upload(worker.segmentOf(job, SegmentNames.mediaSegmentName(0)));

      assertThat(during.stalled()).isEmpty();
      during.join();
      assertThat(upload.isOk()).as("the publication stored the segment").isTrue();
    }

    assertThat(worker.workerSessionId()).isNotEqualTo(replaced);
    assertThat(worker.sessionEnd()).isNotDone();
    assertThat(isRunning(listener.sessions(), job)).isFalse();
  }

  private static boolean isRunning(WorkerSessions sessions, VariantJob job) {
    return sessions.isRunning(reg(fromProto(job.getStreamSessionId())), "720p");
  }

  // Runs each call on its own thread while the test's publication waits. After the first call that
  // misses the bound no other call runs, so the publication ends before the test joins the calls.
  private static final class DuringPublication implements AutoCloseable {
    private final List<FutureTask<Void>> calls = new CopyOnWriteArrayList<>();
    private final CompletableFuture<String> stalled = new CompletableFuture<>();

    void run(String call, BoundedTask.Action action) {
      if (stalled.isDone()) {
        return;
      }

      var running =
          new FutureTask<Void>(() -> {
            action.run();
            return null;
          });
      calls.add(running);
      Thread.startVirtualThread(running);
      try {
        running.get(BOUND.toSeconds(), TimeUnit.SECONDS);
      } catch (TimeoutException _) {
        stalled.complete(call);
      } catch (ExecutionException _) {
        // Joining the calls reports the failure.
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }

    Optional<String> stalled() {
      return Optional.ofNullable(stalled.getNow(null));
    }

    void join() throws Exception {
      for (var call : calls) {
        call.get(BOUND.toSeconds(), TimeUnit.SECONDS);
      }
    }

    @Override
    public void close() {
      calls.forEach(call -> call.cancel(true));
    }
  }

  // A job attempt running on a worker whose next segment publication the test scripts.
  @Builder
  private record PublishingAttempt(
      WorkerSessions sessions,
      ScriptedSegmentStore store,
      SimpleMeterRegistry meters,
      ReportingWorker worker,
      VariantJob job,
      List<EstablishWorkerSessionResponse> responses) {

    private static PublishingAttempt dispatch() {
      var store = new ScriptedSegmentStore();
      var meters = new SimpleMeterRegistry();
      var listener =
          InProcessListener.serving(
              InProcessListener.defaultSessions().segmentStore(store).meterRegistry(meters));
      var responses = new CopyOnWriteArrayList<EstablishWorkerSessionResponse>();
      var worker = ReportingWorker.connect(listener, registration(), collecting(responses));
      var job = variantJob();
      assertThat(listener.sessions().dispatch(registered(job), Optional.empty())).isPresent();
      return PublishingAttempt.builder()
          .sessions(listener.sessions())
          .store(store)
          .meters(meters)
          .worker(worker)
          .job(job)
          .responses(responses)
          .build();
    }

    private UUID stream() {
      return fromProto(job.getStreamSessionId());
    }

    private UUID id() {
      return fromProto(job.getJobAttemptId());
    }

    private void assertStopped() {
      assertThat(responses.getLast().getStopVariant().getJobAttemptId())
          .isEqualTo(job.getJobAttemptId());
      assertEnded();
    }

    private void assertEnded() {
      assertThat(sessions.isRunning(reg(stream()), "720p")).isFalse();
      assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isOne();
    }

    private void publishWhile(BoundedTask.Action action) throws Exception {
      var answer =
          uploadWhile(action, SegmentNames.mediaSegmentName(0), SegmentPublication.PUBLISHED);

      assertThat(answer.isOk()).as("the publication stored the segment").isTrue();
    }

    // Runs the action inside the attempt's segment publication, which ends only after the action.
    private Status uploadWhile(
        BoundedTask.Action action, String segmentName, SegmentPublication outcome)
        throws Exception {
      try (var during = new DuringPublication()) {
        store.publishNextAs(() -> {
          during.run("the stop or end of the job attempt", action);
          return outcome;
        });

        var answer = worker.upload(worker.segmentOf(job, segmentName));

        assertThat(during.stalled()).isEmpty();
        during.join();
        return answer;
      }
    }
  }
}
