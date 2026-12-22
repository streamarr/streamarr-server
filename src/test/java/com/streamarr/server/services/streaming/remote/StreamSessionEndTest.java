package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.startBlocked;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.variantJob;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.playlist.SegmentNames;
import com.streamarr.server.services.streaming.remote.PausingSegmentStore.PublicationPause;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.VariantJob;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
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
        var end = startBlocked(endOfStreamSession());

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

    sessions.destroyStreamSession(streamSessionId);

    assertThat(events.getEventsOfType(TerminalTranscodeFailureEvent.class))
        .as("the server accepted the failure before the stop took effect")
        .hasSize(1);
    assertThat(sessions.terminalFailure(streamSessionId)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep no failure of an ended stream session when its failure report and its end wait"
          + " for the same segment publication")
  void shouldKeepNoFailureOfAnEndedStreamSessionWhenItsReportAndItsEndWaitForTheSamePublication()
      throws Exception {
    var worker = connectAndStart(job);

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      executor.submit(() -> publishPausedSegment(worker));
      try {
        store.awaitPausedPublication();
        var report =
            startBlocked(
                new FutureTask<Void>(() -> worker.reportFailed(outputMismatch(job)), null));
        var end = startBlocked(endOfStreamSession());

        store.releasePublication();

        assertThat(report).succeedsWithin(BOUND);
        assertThat(end).succeedsWithin(BOUND);
      } finally {
        store.releasePublication();
      }
    }

    assertThat(sessions.isRunning(streamSessionId, "720p")).isFalse();
    assertThat(sessions.terminalFailure(streamSessionId)).isEmpty();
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
    assertThat(sessions.dispatchTo(worker.executionTarget(), started, Optional.empty()))
        .isInstanceOf(JobDispatch.Dispatched.class);
  }

  private void publishPausedSegment(ReportingWorker worker) {
    store.pauseNextPublication(PublicationPause.BEFORE_THE_SEGMENT_IS_READABLE);
    worker.upload(worker.segmentOf(job, SegmentNames.mediaSegmentName(0)));
  }

  private FutureTask<Void> endOfStreamSession() {
    return new FutureTask<>(() -> sessions.destroyStreamSession(streamSessionId), null);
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
