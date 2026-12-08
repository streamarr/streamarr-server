package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.services.probe.PersistedProbeReader;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Reads what a media file's subtitle extraction reads from the media file's stored probe. */
@Service
@RequiredArgsConstructor
public class SubtitleExtractionInputsReader {

  private final PersistedProbeReader probes;

  /**
   * The stored outcome's source snapshot, the current extraction version and each text subtitle
   * stream as a track numbered from 0 in stream order. Empty without a successful stored outcome.
   */
  public Optional<SubtitleExtractionInputs> inputsOf(UUID mediaFileId) {
    throw new UnsupportedOperationException("OpenCode implements this");
  }
}
