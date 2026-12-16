package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.ReportingWorker.invalidMedia;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.v1.ProbeRequest;
import io.grpc.Status;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Probe Attempt Tests")
class ProbeAttemptsTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  @Test
  @DisplayName(
      "Should refuse a probe attempt on every worker while its report call is open and dispatch it"
          + " again once the report completes it")
  void shouldRefuseAProbeAttemptOnEveryWorkerWhileItsReportCallIsOpenAndDispatchItAgainLater()
      throws Exception {
    var worker = ReportingWorker.connectedTo(ProbeReportLimits.DEFAULT);
    var other = worker.anotherWorker();
    var probe = worker.dispatch();
    var report = invalidMedia(probe.request()).build();
    var bytes = report.toByteString();
    var call = worker.openReportCall();
    call.sendMetadata(worker.metadata(probe.request()).setReportLengthBytes(bytes.size()));

    assertThat(worker.tryDispatch(probe.request()))
        .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.ATTEMPT_IN_PROGRESS));
    assertThat(other.tryDispatch(sameAttemptOn(other, probe.request())))
        .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.ATTEMPT_IN_PROGRESS));
    call.sendData(bytes);
    call.halfClose();

    assertThat(call.answer()).succeedsWithin(BOUND);
    assertThat(probe.outcome().get(BOUND.toSeconds(), TimeUnit.SECONDS)).isEqualTo(report);
    assertThat(worker.tryDispatch(probe.request())).isInstanceOf(ProbeDispatch.Dispatched.class);
  }

  @Test
  @DisplayName(
      "Should keep the probe attempt that a reconnected worker runs pending when the replaced"
          + " session's open report call reports it")
  void shouldKeepTheAttemptThatAReconnectedWorkerRunsPendingWhenTheReplacedSessionReportsIt()
      throws Exception {
    var worker = ReportingWorker.connectedTo(ProbeReportLimits.DEFAULT);
    var probe = worker.dispatch();
    var report = invalidMedia(probe.request()).build();
    var bytes = report.toByteString();
    var staleCall = worker.openReportCall();
    staleCall.sendMetadata(worker.metadata(probe.request()).setReportLengthBytes(bytes.size()));
    worker.reconnect();
    var again = worker.tryDispatch(probe.request());

    staleCall.sendData(bytes);
    staleCall.halfClose();

    assertThat(staleCall.awaitRefusal()).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(probe.outcome()).failsWithin(BOUND);
    assertThat(again)
        .isInstanceOfSatisfying(
            ProbeDispatch.Dispatched.class,
            dispatched -> assertThat(dispatched.result()).isNotDone());
  }

  @Test
  @DisplayName(
      "Should dispatch a probe attempt again once its cancellation timed out and ignore the evicted"
          + " session's late end of it")
  void shouldDispatchAProbeAttemptAgainOnceItsCancellationTimedOutAndIgnoreTheEvictedSessionsEnd()
      throws Exception {
    var worker =
        ReportingWorker.connectedTo(
            WorkerSessionServerConfiguration.builder()
                .probeCancellationTimeout(Duration.ofMillis(50)));
    var other = worker.anotherWorker();
    var probe = worker.dispatch();

    assertThat(probe.outcome().cancel(true)).isTrue();
    assertThat(worker.sessionEnd().get(BOUND.toSeconds(), TimeUnit.SECONDS).getCode())
        .isEqualTo(Status.Code.DEADLINE_EXCEEDED);
    var again = other.tryDispatch(sameAttemptOn(other, probe.request()));
    worker.endWithoutReport(probe.request());

    assertThat(again)
        .isInstanceOfSatisfying(
            ProbeDispatch.Dispatched.class,
            dispatched -> assertThat(dispatched.result()).isNotDone());
    assertThat(other.canceledProbeAttempts()).isEmpty();
  }

  // The same probe attempt, for a source that the worker reads.
  private static ProbeRequest sameAttemptOn(ReportingWorker worker, ProbeRequest request) {
    return worker.probe().setProbeAttemptId(request.getProbeAttemptId()).build();
  }
}
