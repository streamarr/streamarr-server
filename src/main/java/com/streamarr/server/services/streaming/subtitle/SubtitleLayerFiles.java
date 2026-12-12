package com.streamarr.server.services.streaming.subtitle;

import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.PlaybackRequest;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.subtitle.SubtitleAttemptFile;
import com.streamarr.server.services.subtitle.SubtitleAttemptFolder;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Opens the files that a client's subtitle layer reads from a stream session of either delivery: a
 * text subtitle track's original document, a PGS track's SUP document, and the media file's fonts
 * (ADR 0112).
 */
@Service
@RequiredArgsConstructor
public class SubtitleLayerFiles {

  private final StreamingService streamingService;
  private final SubtitleDocumentStore documents;

  /**
   * Opens the original document of the stream session's subtitle track — a text track's rendition
   * or a PGS track's kept SUP document — checking playback authority and touching the session as
   * each stream request does. Empty when that check fails or the session serves no document.
   */
  public Optional<OpenedOriginalDocument> openOriginalDocument(
      @NonNull UUID streamSessionId, @NonNull AuthenticatedIdentity identity, int trackNumber) {
    return accessSession(streamSessionId, identity)
        .flatMap(session -> openOriginalDocument(session, trackNumber));
  }

  /**
   * Opens the font that the stream session's subtitle extraction attempt delivered from the
   * attachment stream with this index, behind the same check. Empty when it serves no such font.
   */
  public Optional<OpenedFont> openFont(
      @NonNull UUID streamSessionId, @NonNull AuthenticatedIdentity identity, int attachmentIndex) {
    return accessSession(streamSessionId, identity)
        .flatMap(session -> openFont(session, attachmentIndex));
  }

  private Optional<OpenedOriginalDocument> openOriginalDocument(
      StreamSession session, int trackNumber) {
    return openRenditionDocument(session, trackNumber)
        .or(() -> openPgsDocument(session, trackNumber));
  }

  private Optional<OpenedOriginalDocument> openRenditionDocument(
      StreamSession session, int trackNumber) {
    return session
        .findSubtitleRendition(trackNumber)
        .flatMap(SubtitleRendition::originalDocument)
        .flatMap(
            format ->
                open(session, new SubtitleAttemptFile.OriginalDocument(trackNumber, format))
                    .map(file -> new OpenedOriginalDocument(format, file)));
  }

  // A PGS track keeps its SUP document but no rendition, so the session's kept documents name it.
  private Optional<OpenedOriginalDocument> openPgsDocument(StreamSession session, int trackNumber) {
    return session
        .getSubtitles()
        .findPgsDocument(trackNumber)
        .map(
            document ->
                new SubtitleAttemptFile.OriginalDocument(
                    document.trackNumber(), OriginalDocumentFormat.PGS))
        .flatMap(document -> open(session, document))
        .map(file -> new OpenedOriginalDocument(OriginalDocumentFormat.PGS, file));
  }

  private Optional<OpenedFont> openFont(StreamSession session, int attachmentIndex) {
    return session
        .getSubtitles()
        .findFont(attachmentIndex)
        .flatMap(
            font ->
                open(session, new SubtitleAttemptFile.Font(attachmentIndex))
                    .map(file -> new OpenedFont(font.mediaType(), file)));
  }

  // The file comes from the folder of the attempt that the stream session started with.
  private Optional<SubtitleLayerFile> open(StreamSession session, SubtitleAttemptFile file) {
    return session
        .getSubtitles()
        .attemptId()
        .map(attemptId -> new SubtitleAttemptFolder(session.getMediaFileId(), attemptId))
        .flatMap(folder -> documents.openFile(folder, file))
        .map(SubtitleLayerFile::of);
  }

  // A subtitle layer's files belong to a stream session of either delivery.
  private Optional<StreamSession> accessSession(
      UUID streamSessionId, AuthenticatedIdentity identity) {
    return Stream.of(StreamDelivery.values())
        .map(
            delivery ->
                PlaybackRequest.builder()
                    .streamSessionId(streamSessionId)
                    .identity(identity)
                    .delivery(delivery)
                    .build())
        .flatMap(request -> streamingService.accessSession(request).stream())
        .findFirst();
  }

  /** A subtitle track's original document or PGS SUP document, opened, and its format. */
  public record OpenedOriginalDocument(
      @NonNull OriginalDocumentFormat format, @NonNull SubtitleLayerFile file) {}

  /** A font, opened for one request, and the media type that the media file states for it. */
  public record OpenedFont(@NonNull Optional<String> mediaType, @NonNull SubtitleLayerFile file) {}
}
