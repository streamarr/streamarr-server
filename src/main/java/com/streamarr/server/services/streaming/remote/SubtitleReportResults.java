package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.subtitle.LostLineReason;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleFontFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleFontOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttemptEnd;
import com.streamarr.transcode.v1.ExtractedSubtitleTrack;
import com.streamarr.transcode.v1.SubtitleDocumentFormat;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptResult;
import com.streamarr.transcode.v1.SubtitleFont;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * Reads the result of a subtitle extraction report against the attempt's tracks and the documents
 * and fonts that the report call delivered before the result (issue #60).
 */
final class SubtitleReportResults {

  private SubtitleReportResults() {}

  /**
   * {@code tracks} are the attempt's tracks in the request's order, {@code documents} the formats
   * of the delivered documents by the position of their track, and {@code fonts} the font headers.
   */
  static SubtitleReportVerdict judge(
      SubtitleExtractionAttemptResult result,
      List<SubtitleExtractionTrack> tracks,
      Map<Integer, Set<SubtitleDocumentFormat>> documents,
      List<SubtitleFont> fonts) {
    var reported = result.getTracks().getTracksList();
    var trackResults =
        IntStream.range(0, tracks.size())
            .mapToObj(
                position ->
                    new SubtitleTrackResult(
                        tracks.get(position),
                        outcome(
                            reported.get(position), documents.getOrDefault(position, Set.of()))))
            .toList();
    return new SubtitleReportVerdict.Kept(
        Optional.of(
            new SubtitleExtractionAttemptEnd.Reported(
                new SubtitleExtractionOutcome.Extracted(
                    trackResults, fonts.stream().map(SubtitleReportResults::font).toList()))));
  }

  // The domain and the worker contract both name a track's result SubtitleTrackResult.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static SubtitleTrackOutcome outcome(
      com.streamarr.transcode.v1.SubtitleTrackResult result, Set<SubtitleDocumentFormat> formats) {
    if (result.hasExtracted()) {
      return extracted(result.getExtracted(), formats);
    }

    return new SubtitleTrackOutcome.Failed(
        switch (result.getFailure()) {
          case SUBTITLE_TRACK_FAILURE_SOURCE_UNAVAILABLE ->
              SubtitleTrackFailureReason.SOURCE_UNAVAILABLE;
          case SUBTITLE_TRACK_FAILURE_NOT_A_SUBTITLE_STREAM ->
              SubtitleTrackFailureReason.NOT_A_SUBTITLE_STREAM;
          case SUBTITLE_TRACK_FAILURE_IMAGE_SUBTITLE_CODEC ->
              SubtitleTrackFailureReason.IMAGE_SUBTITLE_CODEC;
          case SUBTITLE_TRACK_FAILURE_UNSUPPORTED_CODEC ->
              SubtitleTrackFailureReason.UNSUPPORTED_CODEC;
          case SUBTITLE_TRACK_FAILURE_EXTRACTION_FAILED ->
              SubtitleTrackFailureReason.EXTRACTION_FAILED;
          case SUBTITLE_TRACK_FAILURE_DOCUMENT_TOO_LARGE ->
              SubtitleTrackFailureReason.DOCUMENT_TOO_LARGE;
          default -> throw new UnsupportedOperationException("Not read yet");
        });
  }

  private static SubtitleTrackOutcome.Extracted extracted(
      ExtractedSubtitleTrack track, Set<SubtitleDocumentFormat> formats) {
    return SubtitleTrackOutcome.Extracted.builder()
        .cueCount(track.getCueCount())
        .lostLines(
            Map.of(
                LostLineReason.NOT_UTF8, track.getLostNotUtf8LineCount(),
                LostLineReason.ASS_DRAWING, track.getLostAssDrawingLineCount(),
                LostLineReason.OTHER, track.getLostOtherLineCount()))
        .originalDocument(originalDocument(formats))
        .build();
  }

  private static Optional<OriginalDocumentFormat> originalDocument(
      Set<SubtitleDocumentFormat> formats) {
    if (formats.contains(SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_SUBRIP)) {
      return Optional.of(OriginalDocumentFormat.SUBRIP);
    }

    if (formats.contains(SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_ASS)) {
      return Optional.of(OriginalDocumentFormat.ASS);
    }

    return Optional.empty();
  }

  // The domain and the worker contract both name a font SubtitleFont.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.server.domain.subtitle.SubtitleFont font(SubtitleFont font) {
    return com.streamarr.server.domain.subtitle.SubtitleFont.builder()
        .streamIndex(font.getStreamIndex())
        .fileName(font.hasFileName() ? Optional.of(font.getFileName()) : Optional.empty())
        .mediaType(font.hasMediaType() ? Optional.of(font.getMediaType()) : Optional.empty())
        .outcome(
            font.hasContentLengthBytes()
                ? new SubtitleFontOutcome.Delivered(font.getContentLengthBytes())
                : new SubtitleFontOutcome.Failed(
                    switch (font.getFailure()) {
                      case SUBTITLE_FONT_FAILURE_TOO_LARGE -> SubtitleFontFailureReason.TOO_LARGE;
                      case SUBTITLE_FONT_FAILURE_UNREADABLE -> SubtitleFontFailureReason.UNREADABLE;
                      default -> throw new UnsupportedOperationException("Not read yet");
                    }))
        .build();
  }
}
