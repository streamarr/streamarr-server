package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.dispatched;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.streamarr.server.exceptions.ProbeExecutionException;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.VariantJob;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import lombok.NonNull;

final class ProbeTimeoutRace implements StreamObserver<EstablishWorkerSessionResponse> {
  enum Pause {
    READING_ID,
    CLASSIFYING
  }

  private static final Duration BOUND = Duration.ofSeconds(5);
  private final InProcessListener listener;
  private final ReportingWorker worker;
  private final CompletableFuture<VariantJob> start = new CompletableFuture<>();
  private final List<VariantJob> starts = new CopyOnWriteArrayList<>();
  private final CompletableFuture<Status.Code> error = new CompletableFuture<>();

  ProbeTimeoutRace(@NonNull InProcessListener listener) {
    this.listener = listener;
    var registration = registration().toBuilder().setBackgroundProbeCapacity(2);
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    worker = ReportingWorker.connect(listener, registration.build(), this);
  }

  @Override
  public void onNext(EstablishWorkerSessionResponse command) {
    if (command.hasStartVariant()) {
      starts.add(command.getStartVariant().getJob());
      start.complete(command.getStartVariant().getJob());
    }
  }

  @Override
  public void onError(Throwable failure) {
    error.complete(Status.fromThrowable(failure).getCode());
  }

  @Override
  public void onCompleted() {
    throw new AssertionError("Expected a probe timeout");
  }

  VariantJob job() throws Exception {
    return start.get(5, TimeUnit.SECONDS);
  }

  List<VariantJob> starts() {
    return List.copyOf(starts);
  }

  private Future<ProbeAttemptReport> probe() throws Exception {
    return dispatched(
        listener
            .sessions()
            .dispatchProbe(
                ProbeRequest.newBuilder()
                    .setProbeAttemptId(toProto(UUID.randomUUID()))
                    .setSource(job().getSource())
                    .setProbeVersion(1)
                    .build()));
  }

  PausedReport pauseMismatch(@NonNull Pause pause) throws Exception {
    return new PausedReport(pause, true);
  }

  /** Pauses the worker's mismatch report in its classification, with no probe timeout racing it. */
  PausedReport pauseMismatchClassification() throws Exception {
    return new PausedReport(Pause.CLASSIFYING, false);
  }

  final class PausedReport implements AutoCloseable {
    private final CountDownLatch paused = new CountDownLatch(1);
    private final CountDownLatch resume = new CountDownLatch(1);
    private final Optional<Future<ProbeAttemptReport>> witness;
    private final BoundedTask<Void> report;
    private final Optional<BoundedTask<Boolean>> cancel;

    private PausedReport(Pause pause, boolean racingAProbeTimeout) throws Exception {
      var failed = mock(JobAttemptFailed.class);
      var id = job().getJobAttemptId();
      when(failed.getJobAttemptId())
          .thenAnswer(
              _ -> {
                if (pause == Pause.READING_ID) {
                  pauseHere();
                }

                return id;
              });
      when(failed.getFailure())
          .thenAnswer(
              _ -> {
                if (pause == Pause.CLASSIFYING) {
                  pauseHere();
                }

                return JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH;
              });
      var cancelled = racingAProbeTimeout ? Optional.of(probe()) : Optional.<Future<?>>empty();
      witness = racingAProbeTimeout ? Optional.of(probe()) : Optional.empty();
      report = BoundedTask.start(() -> worker.reportFailed(failed));
      cancel =
          cancelled.map(
              probe ->
                  BoundedTask.start(
                      () -> {
                        assertThat(paused.await(5, TimeUnit.SECONDS)).isTrue();
                        return probe.cancel(true);
                      }));
    }

    private void pauseHere() throws InterruptedException {
      paused.countDown();
      assertThat(resume.await(15, TimeUnit.SECONDS)).isTrue();
    }

    void awaitPause() throws InterruptedException {
      assertThat(paused.await(5, TimeUnit.SECONDS)).isTrue();
    }

    void awaitDrain() {
      // The deadline fails the other probe only after draining the worker's variants.
      assertThat(witness.orElseThrow())
          .failsWithin(BOUND)
          .withThrowableOfType(ExecutionException.class)
          .withCauseInstanceOf(ProbeExecutionException.class);
    }

    void finish() throws Exception {
      resume.countDown();
      report.await(BOUND);
      if (cancel.isPresent()) {
        assertThat(cancel.get().await(BOUND)).isTrue();
        assertThat(error.get(5, TimeUnit.SECONDS)).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
      }
    }

    @Override
    public void close() {
      resume.countDown();
      report.close();
      cancel.ifPresent(BoundedTask::close);
    }
  }
}
