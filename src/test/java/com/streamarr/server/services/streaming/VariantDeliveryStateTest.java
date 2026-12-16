package com.streamarr.server.services.streaming;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Variant Delivery State Tests")
class VariantDeliveryStateTest {

  private static final Duration STALL = Duration.ofSeconds(10);
  private static final Duration STARTUP = Duration.ofSeconds(22);

  @Test
  @DisplayName(
      "Should keep the startup deadline and tried workers when a replacement repeats stored segments")
  void shouldKeepTheStartupDeadlineAndTriedWorkersWhenAReplacementRepeatsStoredSegments() {
    var state = new VariantDeliveryState();
    var refused = new ExecutionTargetId("refused");
    var handle = TranscodeHandle.remoteDispatch(UUID.randomUUID(), TranscodeStatus.ACTIVE, 40);
    var started = Instant.EPOCH.plusSeconds(30);
    state.markRefused(refused);
    state.trackReplacement(ExecutionTargetId.LOCAL, handle, 100, started);

    state.syncProgress(handle, index -> index < 100, started.plusSeconds(5));

    assertThat(state.runStart()).isEqualTo(40);
    assertThat(state.frontier()).isEqualTo(100);
    assertThat(state.attemptedTargets())
        .containsExactlyInAnyOrder(refused, ExecutionTargetId.LOCAL);
    assertThat(state.stallDeadline(STALL, STARTUP)).isEqualTo(started.plusSeconds(22));

    state.syncProgress(handle, index -> index <= 100, started.plusSeconds(9));

    assertThat(state.frontier()).isEqualTo(101);
    assertThat(state.attemptedTargets()).isEmpty();
    assertThat(state.stallDeadline(STALL, STARTUP)).isEqualTo(started.plusSeconds(19));
  }
}
