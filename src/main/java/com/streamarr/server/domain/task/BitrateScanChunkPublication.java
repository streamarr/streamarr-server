package com.streamarr.server.domain.task;

import com.streamarr.server.domain.streaming.FlacOutput;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/** One finished bitrate scan chunk to store for the file, with every measured stream. */
@Builder
public record BitrateScanChunkPublication(
    @NonNull UUID mediaFileId, @NonNull BitrateScanKey key, @NonNull StoredBitrateScanChunk chunk) {

  public boolean matchesMeasurementVersion() {
    var flac = key.measurementVersion() == FlacOutput.MEASUREMENT_VERSION;
    return !chunk.streams().isEmpty()
        && chunk.streams().stream().allMatch(stream -> stream.flacOutput().isPresent() == flac);
  }
}
