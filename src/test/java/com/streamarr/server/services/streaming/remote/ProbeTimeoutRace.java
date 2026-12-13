package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.WORKER_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.dispatched;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistry.ReportedJobAttemptEnd;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.VariantJob;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import lombok.NonNull;

final class ProbeTimeoutRace implements StreamObserver<EstablishWorkerSessionResponse> {
  enum Pause {
    READING_ID,
    CLASSIFYING
  }

  private static final Duration BOUND = Duration.ofSeconds(5);
  private final LiveWorkerConnectionRegistry registry;
  private final UUID session;
  private final CompletableFuture<VariantJob> start = new CompletableFuture<>();
  private final CompletableFuture<Status.Code> error = new CompletableFuture<>();

  ProbeTimeoutRace(@NonNull LiveWorkerConnectionRegistry registry) {
    this.registry = registry;
    var worker = registration().toBuilder().setBackgroundProbeCapacity(2);
    worker.getCapabilitiesBuilder().addProbeVersions(1);
    session = registry.register(WORKER_ID, worker.build(), this);
  }

  @Override
  public void onNext(EstablishWorkerSessionResponse command) {
    if (command.hasStartVariant()) {
      assertThat(start.complete(command.getStartVariant().getJob())).isTrue();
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

  private Future<ProbeAttemptReport> probe() throws Exception {
    return dispatched(
        registry.dispatchProbe(
            ProbeRequest.newBuilder()
                .setProbeAttemptId(toProto(UUID.randomUUID()))
                .setSource(job().getSource())
                .setProbeVersion(1)
                .build()));
  }

  PausedReport pauseMismatch(@NonNull Pause pause) throws Exception {
    return new PausedReport(pause);
  }

  final class PausedReport implements AutoCloseable {
    private final CountDownLatch paused = new CountDownLatch(1);
    private final CountDownLatch resume = new CountDownLatch(1);
    private final Future<ProbeAttemptReport> witness;
    private final BoundedTask<ReportedJobAttemptEnd> report;
    private final BoundedTask<Boolean> cancel;

    private PausedReport(Pause pause) throws Exception {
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
      var cancelled = probe();
      witness = probe();
      report = BoundedTask.start(() -> registry.failJobAttempt(WORKER_ID, session, failed));
      cancel =
          BoundedTask.start(
              () -> {
                assertThat(paused.await(5, TimeUnit.SECONDS)).isTrue();
                return cancelled.cancel(true);
              });
    }

    private void pauseHere() throws InterruptedException {
      paused.countDown();
      assertThat(resume.await(15, TimeUnit.SECONDS)).isTrue();
    }

    void awaitDrain() {
      // The deadline settles the other probe only after draining the worker's variants.
      await().atMost(BOUND).until(witness::isDone);
    }

    ReportedJobAttemptEnd finish() throws Exception {
      resume.countDown();
      var end = report.await(BOUND);
      assertThat(cancel.await(BOUND)).isTrue();
      assertThat(error.get(5, TimeUnit.SECONDS)).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
      return end;
    }

    @Override
    public void close() {
      resume.countDown();
      report.close();
      cancel.close();
    }
  }
}
