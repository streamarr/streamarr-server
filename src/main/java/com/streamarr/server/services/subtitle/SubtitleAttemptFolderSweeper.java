package com.streamarr.server.services.subtitle;

import com.streamarr.server.properties.SubtitleExtractionProperties;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import java.time.Clock;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes the attempt folders that no stored subtitle extraction accepted and no live stream
 * session reads, once the attempt that wrote one can no longer run.
 */
@Component
@Builder
public class SubtitleAttemptFolderSweeper {

  @NonNull private final SubtitleDocumentStore store;
  @NonNull private final SubtitleExtractionRepository repository;
  @NonNull private final SubtitleAttemptFoldersInUse foldersInUse;
  @NonNull private final SubtitleExtractionProperties extraction;
  @NonNull private final Clock clock;

  private final AtomicReference<Set<SubtitleAttemptFolder>> deletableAtLastSweep =
      new AtomicReference<>(Set.of());

  // A short initial delay: an instance restarted more often than the delay would never sweep.
  @Scheduled(initialDelayString = "PT5M", fixedDelayString = "${subtitle.sweep-interval:1h}")
  public void sweep() {
    throw new UnsupportedOperationException("Not implemented yet");
  }
}
