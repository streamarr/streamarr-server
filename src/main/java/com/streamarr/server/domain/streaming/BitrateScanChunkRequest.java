package com.streamarr.server.domain.streaming;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;
import lombok.Singular;

/**
 * One chunk of a file's bitrate scan (ADR 0054). {@code end} is the next chunk's first keyframe,
 * empty for the last chunk; times count time-base ticks on the stored keyframe positions' timeline.
 */
@Builder
public record BitrateScanChunkRequest(
    @NonNull Path sourcePath,
    @NonNull UUID attemptId,
    int measurementVersion,
    int chosenVideoStreamIndex,
    @NonNull List<Integer> measuredStreamIndexes,
    @Singular("flacOutput") @NonNull Map<Integer, FlacOutput> flacOutputsByStreamIndex,
    int timeBaseNumerator,
    int timeBaseDenominator,
    @NonNull List<KeyframePosition> keyframes,
    @NonNull Optional<KeyframePosition> end,
    boolean firstChunk) {

  public BitrateScanChunkRequest {
    measuredStreamIndexes = List.copyOf(measuredStreamIndexes);
    keyframes = List.copyOf(keyframes);
    flacOutputsByStreamIndex = Map.copyOf(flacOutputsByStreamIndex);
    var measuresFlac = measurementVersion == FlacOutput.MEASUREMENT_VERSION;
    if (measuresFlac && (flacOutputsByStreamIndex.isEmpty() || !measuredStreamIndexes.isEmpty())) {
      throw new IllegalArgumentException("A FLAC chunk measures only the requested FLAC outputs");
    }

    if (!measuresFlac && !flacOutputsByStreamIndex.isEmpty()) {
      throw new IllegalArgumentException("A packet chunk cannot request FLAC outputs");
    }

    if (flacOutputsByStreamIndex.keySet().stream()
        .anyMatch(index -> index < 0 || index == chosenVideoStreamIndex)) {
      throw new IllegalArgumentException("A FLAC output needs a source audio stream index");
    }
  }
}
