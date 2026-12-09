package com.streamarr.server.services.streaming;

import com.streamarr.server.services.subtitle.SubtitleAttemptFolder;
import com.streamarr.server.services.subtitle.SubtitleAttemptFoldersInUse;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** The attempt folders whose WebVTT documents the live stream sessions cut into segments. */
@Component
@RequiredArgsConstructor
public class StreamSessionSubtitleAttempts implements SubtitleAttemptFoldersInUse {

  private final RuntimeStreamSessionRegistry registry;

  @Override
  public Set<SubtitleAttemptFolder> attemptFoldersInUse() {
    return registry.findAll().stream()
        .flatMap(
            session ->
                session.getSubtitleRenditions().stream()
                    .map(
                        rendition ->
                            new SubtitleAttemptFolder(
                                session.getMediaFileId(), rendition.attemptId())))
        .collect(Collectors.toUnmodifiableSet());
  }
}
