package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.variantJob;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Stream Session Job Tests")
class StreamSessionJobTest {

  @Test
  @DisplayName(
      "Should refuse a job when it runs for another stream session than the registration's")
  void shouldRefuseAJobWhenItRunsForAnotherStreamSessionThanTheRegistrations() {
    var registration = StreamSessionRegistration.forStartOf(UUID.randomUUID());
    var job = variantJob();

    assertThatIllegalArgumentException().isThrownBy(() -> new StreamSessionJob(registration, job));
  }
}
