package com.streamarr.server.services.streaming.remote;

import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Worker Session Server Tests")
class WorkerSessionServerTest {

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = " ")
  @DisplayName("Should reject listener configuration when its address is missing")
  void shouldRejectListenerConfigurationWhenItsAddressIsMissing(String address) {
    var defaults = WorkerSessionServerConfiguration.builder().port(0).build();
    var probeTimeout = defaults.probeTimeout();
    var keyframeScanTimeout = defaults.keyframeScanTimeout();
    var bitrateScanChunkTimeout = defaults.bitrateScanChunkTimeout();
    var cancellationTimeout = defaults.probeCancellationTimeout();
    var startReportTimeout = defaults.startReportTimeout();
    var keepalive = defaults.keepalive();
    var probeReportLimits = defaults.probeReportLimits();
    var subtitleExtractionTimeout = defaults.subtitleExtractionTimeout();
    var subtitleReportLimits = defaults.subtitleReportLimits();

    assertThatThrownBy(
            () ->
                new WorkerSessionServerConfiguration(
                    address,
                    0,
                    probeTimeout,
                    keyframeScanTimeout,
                    bitrateScanChunkTimeout,
                    cancellationTimeout,
                    startReportTimeout,
                    keepalive,
                    probeReportLimits,
                    subtitleExtractionTimeout,
                    subtitleReportLimits))
        .hasMessageContaining("address");
  }

  @Test
  @DisplayName("Should reject a worker session server when its configuration is missing")
  void shouldRejectWorkerSessionServerWhenItsConfigurationIsMissing() {
    assertThatNullPointerException()
        .isThrownBy(() -> new WorkerSessionServer(null))
        .withMessageContaining("configuration");
  }

  @Test
  @DisplayName("Should close idempotently when the server was never started")
  void shouldCloseIdempotentlyWhenTheServerWasNeverStarted() {
    var server = new WorkerSessionServer(WorkerSessionServerConfiguration.builder().build());

    assertThatNoException()
        .isThrownBy(
            () -> {
              server.close();
              server.close();
            });
  }
}
