package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Opens the files that a client's subtitle layer reads from a stream session of either delivery: a
 * text subtitle track's original document and the media file's fonts (ADR 0112).
 */
@Service
@RequiredArgsConstructor
public class SubtitleLayerFiles {

  private final StreamingService streamingService;
  private final SubtitleDocumentStore documents;

  /**
   * Opens the original document of the stream session's text subtitle track, checking playback
   * authority and touching the session as each stream request does. Empty when that check fails or
   * the session serves no original document of the track.
   */
  public Optional<OpenedOriginalDocument> openOriginalDocument(
      @NonNull UUID streamSessionId, @NonNull AuthenticatedIdentity identity, int trackNumber) {
    return Optional.empty();
  }

  /**
   * Opens the font that the stream session's subtitle extraction attempt delivered from the
   * attachment stream with this index, behind the same check. Empty when it serves no such font.
   */
  public Optional<OpenedFont> openFont(
      @NonNull UUID streamSessionId, @NonNull AuthenticatedIdentity identity, int attachmentIndex) {
    return Optional.empty();
  }

  /** A text subtitle track's original document, opened for one request, and its format. */
  public record OpenedOriginalDocument(
      @NonNull OriginalDocumentFormat format, @NonNull SubtitleLayerFile file) {}

  /** A font, opened for one request, and the media type that the media file states for it. */
  public record OpenedFont(@NonNull Optional<String> mediaType, @NonNull SubtitleLayerFile file) {}
}
