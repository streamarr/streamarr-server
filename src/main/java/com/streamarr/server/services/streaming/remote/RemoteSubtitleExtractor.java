package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.services.subtitle.SubtitleExtractionAttempt;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttemptEnd;
import com.streamarr.server.services.subtitle.SubtitleExtractor;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * Sends subtitle extraction attempts to the workers that advertise the current subtitle extraction
 * version, hold the source namespace and have a free unit.
 */
@Builder
public final class RemoteSubtitleExtractor implements SubtitleExtractor {

  @NonNull private final WorkerSessionServer server;
  @NonNull private final UUID sourceNamespaceId;
  @NonNull private final Path sourceRoot;

  @Override
  public boolean hasFreeCapacity() {
    throw new UnsupportedOperationException("Slice 5a sends subtitle extraction attempts");
  }

  @Override
  public Optional<SubtitleExtractionAttemptEnd> extract(SubtitleExtractionAttempt attempt) {
    throw new UnsupportedOperationException("Slice 5a sends subtitle extraction attempts");
  }
}
