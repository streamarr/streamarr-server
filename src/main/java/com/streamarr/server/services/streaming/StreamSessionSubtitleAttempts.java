package com.streamarr.server.services.streaming;

import com.streamarr.server.services.subtitle.SubtitleAttemptFolder;
import com.streamarr.server.services.subtitle.SubtitleAttemptFoldersInUse;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** The attempt folders whose WebVTT documents the live stream sessions cut into segments. */
@Component
@RequiredArgsConstructor
public class StreamSessionSubtitleAttempts implements SubtitleAttemptFoldersInUse {

  private final RuntimeStreamSessionRegistry registry;

  @Override
  public Set<SubtitleAttemptFolder> attemptFoldersInUse() {
    throw new UnsupportedOperationException("Not implemented yet");
  }
}
