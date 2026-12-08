package com.streamarr.server.domain.streaming;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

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
    int timeBaseNumerator,
    int timeBaseDenominator,
    @NonNull List<KeyframePosition> keyframes,
    @NonNull Optional<KeyframePosition> end,
    boolean firstChunk) {

  public BitrateScanChunkRequest {
    measuredStreamIndexes = List.copyOf(measuredStreamIndexes);
    keyframes = List.copyOf(keyframes);
  }
}
