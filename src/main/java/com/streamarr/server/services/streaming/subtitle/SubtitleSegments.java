package com.streamarr.server.services.streaming.subtitle;

import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.domain.streaming.MediaTimeRange;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.WebVttDocument;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.playlist.MediaSegmentTimelines;
import com.streamarr.server.services.subtitle.SubtitleAttemptFile;
import com.streamarr.server.services.subtitle.SubtitleAttemptFolder;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
    var rendition = session.findSubtitleRendition(trackNumber);
    if (rendition.isEmpty()) {
      return Optional.empty();
    }

    var timeline = MediaSegmentTimelines.of(session, properties);
    if (!timeline.advertises(index)) {
      return Optional.empty();
    }

    // The session reads the WebVTT document of the attempt it started with, never a later one.
    var folder =
        new SubtitleAttemptFolder(
            session.getMediaFileId(), session.getSubtitles().attemptId().orElseThrow());
    return documents
        .open(folder, new SubtitleAttemptFile.WebVttDocument(trackNumber))
        .map(stream -> cut(stream, timeline, index));
  }

  private static String cut(InputStream stream, MediaSegmentTimeline timeline, int index) {
    try (var document = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
      return WebVttDocument.segment(document, intervalOf(timeline, index));
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to read the track's WebVTT document", e);
    }
  }

  // Segment 0 opens at the media's start, and every later segment opens where the one before ends.
  private static MediaTimeRange intervalOf(MediaSegmentTimeline timeline, int index) {
    var start = index == 0 ? Duration.ZERO : timeline.mediaSegmentEnd(index - 1);
    return new MediaTimeRange(start, timeline.mediaSegmentEnd(index));
  }
}
