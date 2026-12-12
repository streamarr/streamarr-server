package com.streamarr.server.services.streaming.subtitle;

import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.subtitle.SubtitleAttemptFolder;
import com.streamarr.server.services.subtitle.SubtitleAttemptFoldersInUse;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** The attempt folders of the subtitle extraction attempts that the live stream sessions name. */
@Component
@RequiredArgsConstructor
public class StreamSessionSubtitleAttempts implements SubtitleAttemptFoldersInUse {

  private final RuntimeStreamSessionRegistry registry;

  @Override
  public Set<SubtitleAttemptFolder> attemptFoldersInUse() {
    return registry.findAll().stream()
        .flatMap(
            session ->
                session.getSubtitles().attemptId().stream()
                    .map(
                        attemptId ->
                            new SubtitleAttemptFolder(session.getMediaFileId(), attemptId)))
        .collect(Collectors.toUnmodifiableSet());
  }
}
