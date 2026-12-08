package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Cuts the WebVTT segments of a stream session's subtitle renditions from their stored WebVTT
 * documents, one per media segment of the session (ADR 0097). Serving one starts no job attempt.
 */
@Service
@RequiredArgsConstructor
public class SubtitleSegments {

  private final SubtitleDocumentStore documents;
  private final StreamingProperties properties;

  /**
   * The WebVTT segment of media segment {@code index} for the session's rendition of the track.
   * Empty when the session has no such rendition or media segment, or the document is missing.
   */
  public Optional<String> segment(StreamSession session, int trackNumber, int index) {
    throw new UnsupportedOperationException("Not implemented yet");
  }
}
