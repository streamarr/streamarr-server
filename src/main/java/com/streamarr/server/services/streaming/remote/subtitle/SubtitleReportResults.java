package com.streamarr.server.services.streaming.remote.subtitle;

import com.streamarr.server.domain.subtitle.LostLineReason;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.domain.subtitle.SubtitleExtractionFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleFontFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleFontOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttemptEnd;
import com.streamarr.transcode.v1.ExtractedSubtitleTrack;
import com.streamarr.transcode.v1.SubtitleDocumentFormat;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptResult;
import com.streamarr.transcode.v1.SubtitleExtractionFailure;
import com.streamarr.transcode.v1.SubtitleFont;
import com.streamarr.transcode.v1.SubtitleFontFailure;
import com.streamarr.transcode.v1.SubtitleTrackFailure;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Reads the result of a subtitle extraction report against the attempt's tracks and the documents
 * and fonts that the report call delivered before the result (issue #60).
 */
final class SubtitleReportResults {

  private SubtitleReportResults() {}

  /**
   * The observer calls it while holding its monitor, so it never throws: every input gives a Kept
   * or a Broken. {@code tracks} are the attempt's tracks in the request's order, {@code documents}
   * the delivered document formats by track position, and {@code fonts} the font headers.
   */
  static SubtitleReportVerdict judge(
      SubtitleExtractionAttemptResult result,
      List<SubtitleExtractionTrack> tracks,
      ReportedDocuments documents,
      List<SubtitleFont> fonts) {
    return switch (result.getOutcomeCase()) {
      case OUTCOME_NOT_SET -> new SubtitleReportVerdict.Broken("A result states an outcome");
      case FAILURE -> attemptFailure(result.getFailure(), documents, fonts);
      case TRACKS -> trackResults(result.getTracks().getTracksList(), tracks, documents, fonts);
    };
  }

  private static SubtitleReportVerdict attemptFailure(
      SubtitleExtractionFailure failure, ReportedDocuments documents, List<SubtitleFont> fonts) {
    if (!documents.isEmpty() || !fonts.isEmpty()) {
      return new SubtitleReportVerdict.Broken("A failure report holds no document and no font");
    }

    return switch (failure) {
      case SUBTITLE_EXTRACTION_FAILURE_NO_FREE_CAPACITY ->
          new SubtitleReportVerdict.Kept(Optional.empty());
      case SUBTITLE_EXTRACTION_FAILURE_UNSUPPORTED_VERSION ->
          keptFailed(SubtitleExtractionFailureReason.UNSUPPORTED_VERSION);
      case SUBTITLE_EXTRACTION_FAILURE_INVALID_REQUEST ->
          keptFailed(SubtitleExtractionFailureReason.INVALID_REQUEST);
      case SUBTITLE_EXTRACTION_FAILURE_EXECUTION_FAILED,
          SUBTITLE_EXTRACTION_FAILURE_UNSPECIFIED,
          UNRECOGNIZED ->
          keptFailed(SubtitleExtractionFailureReason.EXECUTION_FAILED);
    };
  }

  private static SubtitleReportVerdict keptFailed(SubtitleExtractionFailureReason reason) {
    return new SubtitleReportVerdict.Kept(
        Optional.of(
            new SubtitleExtractionAttemptEnd.Reported(
                new SubtitleExtractionOutcome.Failed(reason))));
  }

  // The domain and the worker contract both name a track's result SubtitleTrackResult.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static SubtitleReportVerdict trackResults(
      List<com.streamarr.transcode.v1.SubtitleTrackResult> reported,
      List<SubtitleExtractionTrack> tracks,
      ReportedDocuments documents,
      List<SubtitleFont> fonts) {
    if (reported.size() != tracks.size()) {
      return new SubtitleReportVerdict.Broken(
          "A result holds one track result for each track of the request");
    }

    var trackResults = new ArrayList<SubtitleTrackResult>(tracks.size());
    for (var position = 0; position < reported.size(); position++) {
      var formats = documents.formatsOf(position);
      var rule = trackRule(reported.get(position), tracks.get(position), formats);
      if (rule.isPresent()) {
        return new SubtitleReportVerdict.Broken(rule.get());
      }

      trackResults.add(
          new SubtitleTrackResult(
              tracks.get(position), outcome(reported.get(position), documents, position)));
    }

    return new SubtitleReportVerdict.Kept(
        Optional.of(
            new SubtitleExtractionAttemptEnd.Reported(
                new SubtitleExtractionOutcome.Extracted(
                    trackResults, fonts.stream().map(SubtitleReportResults::font).toList()))));
  }

  // The domain and the worker contract both name a track's result SubtitleTrackResult.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static Optional<String> trackRule(
      com.streamarr.transcode.v1.SubtitleTrackResult result,
      SubtitleExtractionTrack track,
      Set<SubtitleDocumentFormat> formats) {
    return switch (result.getOutcomeCase()) {
      case OUTCOME_NOT_SET -> Optional.of("A track result states an outcome");
      case EXTRACTED ->
          extractedRule(
              result.getExtracted(),
              track.source() instanceof SubtitleTrackSource.InFilePgsStream,
              formats);
      case FAILURE -> failedTrackRule(formats);
    };
  }

  private static Optional<String> extractedRule(
      ExtractedSubtitleTrack track, boolean pgsTrack, Set<SubtitleDocumentFormat> formats) {
    if (holdsNegativeCount(track.getCueCount())
        || holdsNegativeCount(track.getLostNotUtf8LineCount())
        || holdsNegativeCount(track.getLostAssDrawingLineCount())
        || holdsNegativeCount(track.getLostOtherLineCount())) {
      return Optional.of(
          "An extracted track's cue count and lost-line counts hold no negative value");
    }

    // A PGS track keeps its SUP document alone, so it needs no WebVTT document.
    if (pgsTrack || formats.contains(SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_WEBVTT)) {
      return Optional.empty();
    }

    return Optional.of("An extracted track holds a WebVTT document");
  }

  private static Optional<String> failedTrackRule(Set<SubtitleDocumentFormat> formats) {
    if (!formats.isEmpty()) {
      return Optional.of("A failed track holds no document");
    }

    return Optional.empty();
  }

  // The contract's counts are unsigned: a count above Long.MAX_VALUE arrives negative.
  private static boolean holdsNegativeCount(long count) {
    return count < 0;
  }

  // The domain and the worker contract both name a track's result SubtitleTrackResult.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static SubtitleTrackOutcome outcome(
      com.streamarr.transcode.v1.SubtitleTrackResult result,
      ReportedDocuments documents,
      int position) {
    // A document without the WEBVTT signature is no WebVTT document: its track failed to extract.
    if (documents.lacksWebVttSignature(position)) {
      return new SubtitleTrackOutcome.Failed(SubtitleTrackFailureReason.EXTRACTION_FAILED);
    }

    if (result.hasExtracted()) {
      return extracted(result.getExtracted(), documents.formatsOf(position));
    }

    return new SubtitleTrackOutcome.Failed(trackFailure(result.getFailure()));
  }

  private static SubtitleTrackFailureReason trackFailure(SubtitleTrackFailure failure) {
    return switch (failure) {
      case SUBTITLE_TRACK_FAILURE_SOURCE_UNAVAILABLE ->
          SubtitleTrackFailureReason.SOURCE_UNAVAILABLE;
      case SUBTITLE_TRACK_FAILURE_NOT_A_SUBTITLE_STREAM ->
          SubtitleTrackFailureReason.NOT_A_SUBTITLE_STREAM;
      case SUBTITLE_TRACK_FAILURE_IMAGE_SUBTITLE_CODEC ->
          SubtitleTrackFailureReason.IMAGE_SUBTITLE_CODEC;
      case SUBTITLE_TRACK_FAILURE_UNSUPPORTED_CODEC -> SubtitleTrackFailureReason.UNSUPPORTED_CODEC;
      case SUBTITLE_TRACK_FAILURE_DOCUMENT_TOO_LARGE ->
          SubtitleTrackFailureReason.DOCUMENT_TOO_LARGE;
      case SUBTITLE_TRACK_FAILURE_EXTRACTION_FAILED,
          SUBTITLE_TRACK_FAILURE_UNSPECIFIED,
          UNRECOGNIZED ->
          SubtitleTrackFailureReason.EXTRACTION_FAILED;
    };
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

    if (formats.contains(SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_PGS)) {
      return Optional.of(OriginalDocumentFormat.PGS);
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
                : new SubtitleFontOutcome.Failed(fontFailure(font.getFailure())))
        .build();
  }

  private static SubtitleFontFailureReason fontFailure(SubtitleFontFailure failure) {
    return switch (failure) {
      case SUBTITLE_FONT_FAILURE_TOO_LARGE -> SubtitleFontFailureReason.TOO_LARGE;
      case SUBTITLE_FONT_FAILURE_UNREADABLE, SUBTITLE_FONT_FAILURE_UNSPECIFIED, UNRECOGNIZED ->
          SubtitleFontFailureReason.UNREADABLE;
    };
  }
}
