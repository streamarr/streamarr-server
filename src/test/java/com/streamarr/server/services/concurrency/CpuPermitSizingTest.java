package com.streamarr.server.services.concurrency;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("CPU Permit Sizing Tests")
class CpuPermitSizingTest {

  @Test
  @DisplayName("Should give one permit per processor when no count is configured")
  void shouldGiveOnePermitPerProcessorWhenNoCountIsConfigured() {
    var sizing = CpuPermitSizing.builder().availableProcessors(4).build();

    assertThat(sizing.count()).isEqualTo(4);
  }

  @Test
  @DisplayName("Should give one permit per processor when the configured count is negative")
  void shouldGiveOnePermitPerProcessorWhenTheConfiguredCountIsNegative() {
    var sizing = CpuPermitSizing.builder().configuredPermits(-1).availableProcessors(4).build();

    assertThat(sizing.count()).isEqualTo(4);
  }

  @Test
  @DisplayName("Should use the configured count when it is positive")
  void shouldUseTheConfiguredCountWhenItIsPositive() {
    var sizing = CpuPermitSizing.builder().configuredPermits(6).availableProcessors(16).build();

    assertThat(sizing.count()).isEqualTo(6);
  }
}
