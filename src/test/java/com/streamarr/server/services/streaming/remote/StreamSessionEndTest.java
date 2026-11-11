package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.startBlocked;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.variantJob;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.remote.PausingSegmentStore.PublicationPause;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.VariantJob;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Stream Session End Tests")
class StreamSessionEndTest {

  // Well inside the five seconds for which the store holds a publication.
  private static final Duration BOUND = Duration.ofSeconds(2);
  private static final String VARIANT = "720p";

  private final PausingSegmentStore store = new PausingSegmentStore(new FakeSegmentStore());
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final InProcessListener listener =
      InProcessListener.serving(
          InProcessListener.defaultSessions().segmentStore(store).eventPublisher(events));
  private final WorkerSessions sessions = listener.sessions();
  private final VariantJob job = variantJob();
  private final UUID streamSessionId = fromProto(job.getStreamSessionId());
  private final VariantJob otherJob = variantJob();

  enum WhileTheEndWaits {
    THE_WORKER_LEAVES(0) {
      @Override
      void happen(StreamSessionEndTest test, ReportingWorker worker, ReportingWorker other) {
        worker.disconnect();
      }
    },
    ANOTHER_WORKER_JOINS(2) {
      @Override
      void happen(StreamSessionEndTest test, ReportingWorker worker, ReportingWorker other) {
        test.connect();
      }
    },
    ANOTHER_WORKER_REPORTS_A_FAILURE(2) {
      @Override
      void happen(StreamSessionEndTest test, ReportingWorker worker, ReportingWorker other) {
        other.reportFailed(outputMismatch(test.otherJob));
      }
    };

    private final int freeJobSlotsAfterTheEnd;

    WhileTheEndWaits(int freeJobSlotsAfterTheEnd) {
      this.freeJobSlotsAfterTheEnd = freeJobSlotsAfterTheEnd;
    }

    abstract void happen(StreamSessionEndTest test, ReportingWorker worker, ReportingWorker other);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(WhileTheEndWaits.class)
  @DisplayName(
      "Should let workers leave, join and report failures when the end of a stream session waits"
          + " for a segment publication")
  void shouldLetWorkersLeaveJoinAndReportFailuresWhenTheEndOfAStreamSessionWaitsForAPublication(
      WhileTheEndWaits event) throws Exception {
    var worker = connectAndStart(job);
    var other = connectAndStart(otherJob);

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      executor.submit(() -> publishPausedSegment(worker));
      try {
        store.awaitPausedPublication();
        var end =
            startBlocked(
                new FutureTask<Void>(
                    () -> sessions.stopStreamSessionAndForgetFailures(reg(streamSessionId)), null));

        assertThat(executor.submit(() -> event.happen(this, worker, other)))
            .as("%s while the end waits", event)
            .succeedsWithin(BOUND);

        assertThat(end).as("the end still waits for the publication").isNotDone();
        store.releasePublication();
        assertThat(end).succeedsWithin(BOUND);
      } finally {
        store.releasePublication();
      }
    }

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID))
        .isEqualTo(event.freeJobSlotsAfterTheEnd);
  }

  @Test
  @DisplayName(
      "Should keep no failure of an ended stream session when its worker reports the failure while"
          + " the server stops the job attempt")
  void shouldKeepNoFailureOfAnEndedStreamSessionWhenItsWorkerReportsItWhileTheServerStopsIt() {
    var transport = new FailureAtStop();
    transport.worker = ReportingWorker.connect(listener, registration(), transport);
    start(job, transport.worker);

    sessions.stopStreamSessionAndForgetFailures(reg(streamSessionId));

    assertThat(events.getEventsOfType(TerminalTranscodeFailureEvent.class))
        .as("the server accepted the failure before the stop took effect")
        .hasSize(1);
    assertThat(sessions.terminalFailure(reg(streamSessionId), VARIANT)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep no failure of an ended stream session when it ends while the server classifies"
          + " the failure")
  void shouldKeepNoFailureOfAnEndedStreamSessionWhenItEndsWhileTheServerClassifiesTheFailure()
      throws Exception {
    var worker = connectAndStart(job);
    var classifying = new CountDownLatch(1);
    var classified = new CountDownLatch(1);
    var failed = mock(JobAttemptFailed.class);
    when(failed.getJobAttemptId()).thenReturn(job.getJobAttemptId());
    when(failed.getFailure())
        .thenAnswer(_ -> {
          classifying.countDown();
          assertThat(classified.await(5, TimeUnit.SECONDS)).isTrue();
          return JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH;
        });

    try (var report = BoundedTask.start(() -> worker.reportFailed(failed))) {
      assertThat(classifying.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
      try (var end =
          BoundedTask.start(
              () -> sessions.stopStreamSessionAndForgetFailures(reg(streamSessionId)))) {
        try {
          await().atMost(BOUND).until(() -> end.isBlockedOnAMonitor() || end.isDone());
        } finally {
          classified.countDown();
        }

        report.await(BOUND);
        end.await(BOUND);
      }
    }

    assertThat(events.getEventsOfType(TerminalTranscodeFailureEvent.class))
        .as("the server accepted the failure before the end")
        .hasSize(1);
    assertThat(sessions.terminalFailure(reg(streamSessionId), VARIANT)).isEmpty();
  }

  // A stream session that started again has a registration of its own for the same identifier.
  @Test
  @DisplayName(
      "Should keep the restarted stream session's job attempt running when the end of the earlier"
          + " start stops its own")
  void shouldKeepTheRestartsJobAttemptRunningWhenTheEndOfTheEarlierStartStopsItsOwn() {
    connectAndStart(job);
    var restart = startAgain();

    sessions.stopStreamSessionAndForgetFailures(reg(streamSessionId));

    assertThat(sessions.isRunning(reg(streamSessionId), VARIANT)).isFalse();
    assertThat(sessions.isRunning(restart, VARIANT)).isTrue();
  }

  @Test
  @DisplayName(
      "Should know no terminal failure of the restarted stream session when a job attempt of the"
          + " earlier start fails")
  void shouldKnowNoTerminalFailureOfTheRestartWhenAJobAttemptOfTheEarlierStartFails() {
    var worker = connectAndStart(job);
    var restart = startAgain();

    worker.reportFailed(outputMismatch(job));

    assertThat(sessions.terminalFailure(reg(streamSessionId), VARIANT)).isPresent();
    assertThat(sessions.terminalFailure(restart, VARIANT)).isEmpty();
  }

  // The worker of the restart runs a job attempt of the same stream session and variant.
  private StreamSessionRegistration startAgain() {
    var restart = StreamSessionRegistration.forStartOf(streamSessionId);
    var restartedJob =
        variantJob().toBuilder().setStreamSessionId(job.getStreamSessionId()).build();
    var dispatched =
        sessions.dispatchTo(
            connect().executionTarget(),
            new StreamSessionJob(restart, restartedJob),
            Optional.empty());
    assertThat(dispatched).isInstanceOf(JobDispatch.Dispatched.class);
    return restart;
  }

  private ReportingWorker connect() {
    return ReportingWorker.connect(listener, registration(UUID.randomUUID(), 1));
  }

  private ReportingWorker connectAndStart(VariantJob started) {
    var worker = connect();
    start(started, worker);
    return worker;
  }

  private void start(VariantJob started, ReportingWorker worker) {
    assertThat(sessions.dispatchTo(worker.executionTarget(), registered(started), Optional.empty()))
        .isInstanceOf(JobDispatch.Dispatched.class);
  }

  private void publishPausedSegment(ReportingWorker worker) {
    store.pauseNextPublication(PublicationPause.BEFORE_THE_SEGMENT_IS_READABLE);
    worker.upload(worker.segmentOf(job, "segment0.m4s"));
  }

  private static JobAttemptFailed outputMismatch(VariantJob failed) {
    return JobAttemptFailed.newBuilder()
        .setJobAttemptId(failed.getJobAttemptId())
        .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH)
        .build();
  }

  private final class FailureAtStop implements StreamObserver<EstablishWorkerSessionResponse> {

    private ReportingWorker worker;

    @Override
    public void onNext(EstablishWorkerSessionResponse command) {
      if (command.hasStopVariant()) {
        worker.reportFailed(outputMismatch(job));
      }
    }

    @Override
    public void onError(Throwable failure) {
      // The test keeps the worker connected.
    }

    @Override
    public void onCompleted() {
      // The test keeps the worker connected.
    }
  }
}
