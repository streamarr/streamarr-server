package com.streamarr.server.services.concurrency;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.concurrency.CpuPermitCount.DecidedBy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

@Tag("UnitTest")
@DisplayName("CPU Permit Sizing Tests")
class CpuPermitSizingTest {

  @Nested
  @DisplayName("Default Count")
  class DefaultCount {

    @Test
    @DisplayName("Should give two permits when sixteen processors share a 1 GiB heap")
    void shouldGiveTwoPermitsWhenSixteenProcessorsShareAOneGibHeap() {
      var sizing =
          CpuPermitSizing.builder()
              .availableProcessors(16)
              .maxHeap(DataSize.ofGigabytes(1))
              .build();

      assertThat(sizing.count()).isEqualTo(new CpuPermitCount(2, DecidedBy.HEAP));
    }

    @Test
    @DisplayName("Should give one permit per processor when sixteen processors share a 16 GiB heap")
    void shouldGiveOnePermitPerProcessorWhenSixteenProcessorsShareASixteenGibHeap() {
      var sizing =
          CpuPermitSizing.builder()
              .availableProcessors(16)
              .maxHeap(DataSize.ofGigabytes(16))
              .build();

      assertThat(sizing.count()).isEqualTo(new CpuPermitCount(16, DecidedBy.PROCESSORS));
    }

    @Test
    @DisplayName("Should give one permit per processor when four processors share a 64 GiB heap")
    void shouldGiveOnePermitPerProcessorWhenFourProcessorsShareASixtyFourGibHeap() {
      var sizing =
          CpuPermitSizing.builder()
              .availableProcessors(4)
              .maxHeap(DataSize.ofGigabytes(64))
              .build();

      assertThat(sizing.count()).isEqualTo(new CpuPermitCount(4, DecidedBy.PROCESSORS));
    }

    @Test
    @DisplayName("Should give one permit when eight processors share a 256 MiB heap")
    void shouldGiveOnePermitWhenEightProcessorsShareA256MibHeap() {
      var sizing =
          CpuPermitSizing.builder()
              .availableProcessors(8)
              .maxHeap(DataSize.ofMegabytes(256))
              .build();

      assertThat(sizing.count()).isEqualTo(new CpuPermitCount(1, DecidedBy.HEAP));
    }

    @Test
    @DisplayName(
        "Should give one permit per processor when the heap holds exactly 512 MiB for each")
    void shouldGiveOnePermitPerProcessorWhenTheHeapHoldsExactly512MibForEach() {
      var sizing =
          CpuPermitSizing.builder()
              .availableProcessors(16)
              .maxHeap(DataSize.ofGigabytes(8))
              .build();

      assertThat(sizing.count()).isEqualTo(new CpuPermitCount(16, DecidedBy.PROCESSORS));
    }

    @Test
    @DisplayName("Should give one permit fewer when the heap is one byte short of 512 MiB for each")
    void shouldGiveOnePermitFewerWhenTheHeapIsOneByteShortOf512MibForEach() {
      var sizing =
          CpuPermitSizing.builder()
              .availableProcessors(16)
              .maxHeap(DataSize.ofBytes(DataSize.ofGigabytes(8).toBytes() - 1))
              .build();

      assertThat(sizing.count()).isEqualTo(new CpuPermitCount(15, DecidedBy.HEAP));
    }

    @Test
    @DisplayName("Should give one permit per processor when the JVM reports no heap limit")
    void shouldGiveOnePermitPerProcessorWhenTheJvmReportsNoHeapLimit() {
      var sizing =
          CpuPermitSizing.builder()
              .availableProcessors(16)
              .maxHeap(DataSize.ofBytes(Long.MAX_VALUE))
              .build();

      assertThat(sizing.count()).isEqualTo(new CpuPermitCount(16, DecidedBy.PROCESSORS));
    }

    @Test
    @DisplayName("Should size the permits from the heap when the configured count is negative")
    void shouldSizeThePermitsFromTheHeapWhenTheConfiguredCountIsNegative() {
      var sizing =
          CpuPermitSizing.builder()
              .configuredPermits(-1)
              .availableProcessors(16)
              .maxHeap(DataSize.ofGigabytes(1))
              .build();

      assertThat(sizing.count()).isEqualTo(new CpuPermitCount(2, DecidedBy.HEAP));
    }
  }

  @Nested
  @DisplayName("Configured Count")
  class ConfiguredCount {

    @Test
    @DisplayName("Should use the configured count when the heap would give fewer permits")
    void shouldUseTheConfiguredCountWhenTheHeapWouldGiveFewerPermits() {
      var sizing =
          CpuPermitSizing.builder()
              .configuredPermits(6)
              .availableProcessors(16)
              .maxHeap(DataSize.ofGigabytes(1))
              .build();

      assertThat(sizing.count()).isEqualTo(new CpuPermitCount(6, DecidedBy.SETTING));
    }

    @Test
    @DisplayName("Should use a configured count of one when the default would give two permits")
    void shouldUseAConfiguredCountOfOneWhenTheDefaultWouldGiveTwoPermits() {
      var sizing =
          CpuPermitSizing.builder()
              .configuredPermits(1)
              .availableProcessors(16)
              .maxHeap(DataSize.ofGigabytes(1))
              .build();

      assertThat(sizing.count()).isEqualTo(new CpuPermitCount(1, DecidedBy.SETTING));
    }

    @Test
    @DisplayName("Should use the configured count when it exceeds the processors")
    void shouldUseTheConfiguredCountWhenItExceedsTheProcessors() {
      var sizing =
          CpuPermitSizing.builder()
              .configuredPermits(8)
              .availableProcessors(4)
              .maxHeap(DataSize.ofGigabytes(64))
              .build();

      assertThat(sizing.count()).isEqualTo(new CpuPermitCount(8, DecidedBy.SETTING));
    }
  }
}
