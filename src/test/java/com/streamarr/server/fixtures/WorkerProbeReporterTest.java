package com.streamarr.server.fixtures;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.ProbeAttemptResult;
import com.streamarr.transcode.v1.WorkerIdentity;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.MethodDescriptor;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Worker Probe Reporter Tests")
class WorkerProbeReporterTest {

  private final CountingChannel channel = new CountingChannel();
  private final WorkerProbeReporter reporter =
      WorkerProbeReporter.builder()
          .channel(channel)
          .workerSessionId(toProto(UUID.randomUUID()))
          .worker(WorkerIdentity.getDefaultInstance())
          .build();

  @ParameterizedTest
  @ValueSource(ints = {0, -1, Integer.MIN_VALUE})
  @DisplayName("Should refuse to open a report call when the message size is not positive")
  void shouldRefuseToOpenAReportCallWhenTheMessageSizeIsNotPositive(int messageBytes) {
    var report =
        ProbeAttemptReport.newBuilder()
            .setResult(
                ProbeAttemptResult.newBuilder().setProbeAttemptId(toProto(UUID.randomUUID())))
            .build();

    assertThatThrownBy(() -> reporter.report(report, messageBytes))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("The report message size");
    assertThat(channel.calls).hasValue(0);
  }

  private static final class CountingChannel extends Channel {
    private final AtomicInteger calls = new AtomicInteger();

    @Override
    public <Q, R> ClientCall<Q, R> newCall(MethodDescriptor<Q, R> method, CallOptions options) {
      calls.incrementAndGet();
      throw new UnsupportedOperationException("The test opens no call");
    }

    @Override
    public String authority() {
      return "worker-probe-reporter-test";
    }
  }
}
