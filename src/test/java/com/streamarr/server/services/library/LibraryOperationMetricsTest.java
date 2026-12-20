package com.streamarr.server.services.library;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.LibraryOperationConclusion;
import com.streamarr.server.domain.LibraryOperationKind;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Library operation metrics")
class LibraryOperationMetricsTest {

  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final LibraryOperationMetrics metrics = new LibraryOperationMetrics(meterRegistry);

  @Test
  @DisplayName("Should time the operation as zero when its duration is negative")
  void shouldTimeTheOperationAsZeroWhenItsDurationIsNegative() {
    metrics.timeOperation(
        LibraryOperationKind.SCAN, LibraryOperationConclusion.FINISHED, Duration.ofSeconds(-5));

    var duration = meterRegistry.get(LibraryOperationMetrics.DURATION).timer();
    assertThat(duration.count()).isOne();
    assertThat(duration.totalTime(TimeUnit.NANOSECONDS)).isZero();
  }

  @Test
  @DisplayName("Should time the operation with its duration when the duration is positive")
  void shouldTimeTheOperationWithItsDurationWhenTheDurationIsPositive() {
    metrics.timeOperation(
        LibraryOperationKind.SCAN, LibraryOperationConclusion.FINISHED, Duration.ofSeconds(5));

    var duration = meterRegistry.get(LibraryOperationMetrics.DURATION).timer();
    assertThat(duration.count()).isOne();
    assertThat(duration.totalTime(TimeUnit.SECONDS)).isEqualTo(5);
  }
}
