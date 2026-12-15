package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.ProbeRequest;
import io.grpc.Status;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
class ProbeAttemptsTest {

  private final ProbeAttempts attempts = new ProbeAttempts(new SimpleMeterRegistry());
  private final ProbeAttempts.Session first = attempts.openSession();
  private final ProbeAttempts.Session next = attempts.openSession();
  private final UUID id = UUID.randomUUID();

  private PendingProbe pending() {
    return new PendingProbe(ProbeRequest.newBuilder().setProbeAttemptId(toProto(id)).build());
  }

  @Test
  @DisplayName("Should keep a probe reserved across sessions while its report is open")
  void shouldKeepProbeReservedAcrossSessionsWhileReportIsOpen() {
    var probe = pending();
    assertThat(first.reserve(id, probe)).isTrue();
    var endings = new ArrayList<Status>();
    var admission = first.admitProbeReport(id, endings::add);

    assertThat(admission).isInstanceOf(ProbeReportAdmission.Admitted.class);
    assertThat(first.awaitingCancellation(id, probe)).isFalse();
    assertThat(first.runningKinds()).containsExactly(ProbeKind.BACKGROUND);
    assertThat(first.admitProbeReport(id, endings::add))
        .isInstanceOf(ProbeReportAdmission.AlreadyReported.class);
    assertThat(next.admitProbeReport(id, endings::add))
        .isInstanceOf(ProbeReportAdmission.NotOwned.class);
    assertThat(next.reserve(id, pending())).isFalse();

    var report = ProbeAttemptReport.getDefaultInstance();
    var admitted = (ProbeReportAdmission.Admitted) admission;
    assertThat(admitted.attempt().complete(report)).isTrue();
    assertThat(probe.result()).isCompletedWithValue(report);
    assertThat(endings).isEmpty();
    assertThat(first.runningKinds()).isEmpty();
    assertThat(next.reserve(id, pending())).isTrue();
  }

  @Test
  @DisplayName(
      "Should reject stale report completion and timeout after a new session reserves the ID")
  void shouldRejectStaleReportCompletionAndTimeoutAfterNewSessionReservesId() {
    var old = pending();
    assertThat(first.reserve(id, old)).isTrue();
    var endings = new ArrayList<Status>();
    var admitted = (ProbeReportAdmission.Admitted) first.admitProbeReport(id, endings::add);

    first.drain();
    var replacement = pending();
    assertThat(next.reserve(id, replacement)).isTrue();

    assertThat(admitted.attempt().complete(ProbeAttemptReport.getDefaultInstance())).isFalse();
    assertThat(first.claimTimeout(id, old)).isFalse();
    first.drain();
    assertThat(endings).extracting(Status::getCode).containsExactly(Status.Code.PERMISSION_DENIED);
    assertThat(old.result()).isCompletedExceptionally();
    assertThat(replacement.result()).isNotDone();
    assertThat(next.awaitingCancellation(id, replacement)).isTrue();
    assertThat(first.reserve(id, pending())).isFalse();
  }

  @Test
  @DisplayName("Should roll back only the failed probe send when another session takes over")
  void shouldRollBackOnlyFailedProbeSendWhenAnotherSessionTakesOver() {
    var failed = pending();
    assertThat(first.reserve(id, failed)).isTrue();
    first.undoSend(id, failed);
    var current = pending();
    assertThat(next.reserve(id, current)).isTrue();

    first.undoSend(id, failed);

    assertThat(first.runningKinds()).isEmpty();
    assertThat(first.reserve(id, pending())).isFalse();
    assertThat(next.endProbeWithoutReport(id)).isTrue();
    assertThat(next.claimTimeout(id, current)).isFalse();
    assertThat(current.result()).isCompletedExceptionally();
    assertThat(first.reserve(id, pending())).isTrue();
  }

  @Test
  @DisplayName("Should let only one cancellation timeout claim the probe")
  void shouldLetOnlyOneCancellationTimeoutClaimProbe() {
    var timedOut = pending();
    assertThat(first.reserve(id, timedOut)).isTrue();
    timedOut.result().cancel(false);

    assertThat(first.claimTimeout(id, timedOut)).isTrue();
    assertThat(first.claimTimeout(id, timedOut)).isFalse();
    assertThat(first.endProbeWithoutReport(id)).isFalse();
    assertThat(first.runningKinds()).isEmpty();
    assertThat(next.reserve(id, pending())).isTrue();
  }
}
