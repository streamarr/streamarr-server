package com.streamarr.server.domain.task;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.domain.streaming.StreamMeasurements;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * What a packet scan learned about a source's keyframes, stream ends and stream sizes, with the
 * snapshot and probe version of the outcome that asked for it (ADR 0054).
 */
@Builder(toBuilder = true)
public record KeyframePacketScanPublication(
    @NonNull UUID mediaFileId,
    @NonNull SourceFileSnapshot snapshot,
    int probeVersion,
    @NonNull KeyframeKnowledge keyframes,
    @NonNull List<SourceStreamEnd> streamEnds,
    @NonNull Optional<StreamMeasurements> streamMeasurements) {

  public KeyframePacketScanPublication {
    streamEnds = List.copyOf(streamEnds);
    switch (keyframes) {
      case KeyframeKnowledge.Known _, KeyframeKnowledge.Unavailable _ -> {
        // A packet scan reports one of these.
      }
      case KeyframeKnowledge.PacketScanRequired _,
          KeyframeKnowledge.PacketScanRequiredWithKeptPositions _,
          KeyframeKnowledge.NotReported _ ->
          throw new IllegalArgumentException("A packet scan stores known or unavailable keyframes");
    }
  }

  // Lombok builder defaults: its generated setters assign them
  @SuppressWarnings({"java:S1068", "java:S9438"})
  public static class KeyframePacketScanPublicationBuilder {
    private List<SourceStreamEnd> streamEnds = List.of();
    private Optional<StreamMeasurements> streamMeasurements = Optional.empty();
  }
}
