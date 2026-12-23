package com.streamarr.server.services.streaming.events;

import com.streamarr.server.domain.streaming.SourceEndedEarly;
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A worker reports a job attempt started at {@code startSequenceNumber} completed at natural EOF or
 * the advertised media end, only after the server accepted its last segment. {@code streamEnds}
 * lists where a natural completion read each chosen stream's last sample; a planned one, none.
 */
@Builder
public record JobAttemptCompletedEvent(
    @NonNull StreamSessionRegistration registration,
    @NonNull UUID jobAttemptId,
    @NonNull String variantLabel,
    int startSequenceNumber,
    @NonNull Optional<SourceEndedEarly> sourceEndedEarly,
    @NonNull List<SourceStreamEnd> streamEnds) {

  public JobAttemptCompletedEvent {
    streamEnds = List.copyOf(streamEnds);
  }

  // Lombok skips its own builder() because this one exists.
  public static JobAttemptCompletedEventBuilder builder() {
    return new JobAttemptCompletedEventBuilder()
        .sourceEndedEarly(Optional.empty())
        .streamEnds(List.of());
  }

  public UUID streamSessionId() {
    return registration.streamSessionId();
  }
}
