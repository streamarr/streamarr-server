package com.streamarr.server.transcode.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.EnumDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor.Type;
import com.streamarr.transcode.v1.CancelSubtitleExtractionCommand;
import com.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.ExtractedSubtitleTrack;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.ReportSubtitleExtractionAttemptRequest;
import com.streamarr.transcode.v1.ReportSubtitleExtractionAttemptResponse;
import com.streamarr.transcode.v1.StartSubtitleExtractionCommand;
import com.streamarr.transcode.v1.SubtitleDocumentFormat;
import com.streamarr.transcode.v1.SubtitleDocumentMetadata;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptEndedWithoutReport;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptReportMetadata;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptResult;
import com.streamarr.transcode.v1.SubtitleExtractionFailure;
import com.streamarr.transcode.v1.SubtitleExtractionRequest;
import com.streamarr.transcode.v1.SubtitleExtractionTrack;
import com.streamarr.transcode.v1.SubtitleExtractionTrack.TrackSourceCase;
import com.streamarr.transcode.v1.SubtitleFont;
import com.streamarr.transcode.v1.SubtitleFontFailure;
import com.streamarr.transcode.v1.SubtitleTrackFailure;
import com.streamarr.transcode.v1.SubtitleTrackResult;
import com.streamarr.transcode.v1.SubtitleTrackResults;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.VideoStreamCaptions;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import com.streamarr.transcode.v1.WorkerSessionAccepted;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Subtitle Extraction Worker Contract Tests")
class SubtitleExtractionWorkerContractTest {

  private static final String UUID_TYPE = Uuid.getDescriptor().getFullName();
  private static final String WORKER_IDENTITY_TYPE = WorkerIdentity.getDescriptor().getFullName();
  private static final String MEDIA_SOURCE_REF_TYPE = MediaSourceRef.getDescriptor().getFullName();

  // The track limit that issue #60 has the server state, and the largest message that the server
  // accepts in any call (ADR 0062).
  private static final int TRACK_LIMIT = 256;
  private static final int REQUEST_LIMIT_BYTES = 131_072;
  private static final long LARGEST_UINT64 = -1L;

  @Test
  @DisplayName(
      "Should keep the request and response types that workers build against when a worker makes"
          + " the subtitle extraction report call")
  void shouldKeepTheRequestAndResponseTypesThatWorkersBuildAgainstWhenWorkerMakesReportCall() {
    var declared =
        ReportSubtitleExtractionAttemptRequest.getDescriptor()
            .getFile()
            .findServiceByName("TranscodeWorkerService")
            .findMethodByName("ReportSubtitleExtractionAttempt");

    assertThat(declared.getInputType())
        .isEqualTo(ReportSubtitleExtractionAttemptRequest.getDescriptor());
    assertThat(declared.getOutputType())
        .isEqualTo(ReportSubtitleExtractionAttemptResponse.getDescriptor());
  }

  @Test
  @DisplayName(
      "Should keep the field numbers and types that workers build against when a worker"
          + " advertises subtitle extraction")
  void shouldKeepTheFieldNumbersAndTypesThatWorkersBuildAgainstWhenWorkerAdvertisesExtraction() {
    var versions =
        WorkerCapabilities.getDescriptor().findFieldByName("subtitle_extraction_versions");
    var capacity =
        WorkerRegistration.getDescriptor().findFieldByName("subtitle_extraction_capacity");

    assertThat(List.of(versions, capacity))
        .extracting(SubtitleExtractionWorkerContractTest::wireShape)
        .containsExactly(
            tuple("subtitle_extraction_versions", 8, "UINT32", "repeated"),
            tuple("subtitle_extraction_capacity", 8, "UINT32", "singular"));
  }

  @Test
  @DisplayName(
      "Should keep the field numbers and types that workers build against when the server states"
          + " the subtitle document, ASS document, PGS document and font length limits")
  void shouldKeepTheFieldNumbersAndTypesThatWorkersBuildAgainstWhenServerStatesLengthLimits() {
    assertThat(
            wireShapes(
                WorkerSessionAccepted.getDescriptor(),
                "subtitle_document_length_limit_bytes",
                "subtitle_font_length_limit_bytes",
                "subtitle_pgs_document_length_limit_bytes",
                "subtitle_ass_document_length_limit_bytes"))
        .containsExactly(
            tuple("subtitle_document_length_limit_bytes", 8, "UINT64", "optional"),
            tuple("subtitle_font_length_limit_bytes", 9, "UINT64", "optional"),
            tuple("subtitle_pgs_document_length_limit_bytes", 14, "UINT64", "optional"),
            tuple("subtitle_ass_document_length_limit_bytes", 15, "UINT64", "optional"));
  }

  @Test
  @DisplayName(
      "Should keep the field numbers and types that workers build against when the server states"
          + " the limits that bound a request of the report call")
  void shouldKeepTheFieldNumbersAndTypesThatWorkersBuildAgainstWhenServerStatesRequestLimits() {
    assertThat(
            wireShapes(
                WorkerSessionAccepted.getDescriptor(),
                "subtitle_extraction_track_limit",
                "subtitle_report_data_length_limit_bytes",
                "subtitle_font_file_name_length_limit_bytes",
                "subtitle_font_media_type_length_limit_bytes"))
        .containsExactly(
            tuple("subtitle_extraction_track_limit", 10, "UINT32", "singular"),
            tuple("subtitle_report_data_length_limit_bytes", 11, "UINT32", "singular"),
            tuple("subtitle_font_file_name_length_limit_bytes", 12, "UINT32", "singular"),
            tuple("subtitle_font_media_type_length_limit_bytes", 13, "UINT32", "singular"));
  }

  @Test
  @DisplayName(
      "Should hold no field of unbounded length beyond the four that a stated limit bounds when a"
          + " worker builds a request of the report call")
  void shouldHoldNoFieldOfUnboundedLengthBeyondTheFourThatAStatedLimitBoundsWhenWorkerReports() {
    assertThat(fieldsOfUnboundedLength(ReportSubtitleExtractionAttemptRequest.getDescriptor()))
        .containsExactlyInAnyOrder(
            "ReportSubtitleExtractionAttemptRequest.data",
            "SubtitleFont.file_name",
            "SubtitleFont.media_type",
            "SubtitleTrackResults.tracks");
  }

  @Test
  @DisplayName(
      "Should keep the field numbers and types that workers build against when the server starts"
          + " a subtitle extraction")
  void shouldKeepTheFieldNumbersAndTypesThatWorkersBuildAgainstWhenServerStartsAnExtraction() {
    var command =
        EstablishWorkerSessionResponse.getDescriptor().findFieldByName("start_subtitle_extraction");

    assertThat(wireShape(command))
        .isEqualTo(
            tuple(
                "start_subtitle_extraction",
                8,
                StartSubtitleExtractionCommand.getDescriptor().getFullName(),
                "oneof command"));
    assertThat(wireShapes(StartSubtitleExtractionCommand.getDescriptor()))
        .containsExactly(
            tuple("target", 1, WORKER_IDENTITY_TYPE, "singular"),
            tuple(
                "request", 2, SubtitleExtractionRequest.getDescriptor().getFullName(), "singular"));
    assertThat(wireShapes(SubtitleExtractionRequest.getDescriptor()))
        .containsExactly(
            tuple("subtitle_extraction_attempt_id", 1, UUID_TYPE, "singular"),
            tuple("subtitle_extraction_version", 2, "UINT32", "singular"),
            tuple("source", 3, MEDIA_SOURCE_REF_TYPE, "singular"),
            tuple("tracks", 4, SubtitleExtractionTrack.getDescriptor().getFullName(), "repeated"));
  }

  @Test
  @DisplayName(
      "Should keep the field numbers and types that workers build against when the server lists"
          + " the tracks to extract")
  void shouldKeepTheFieldNumbersAndTypesThatWorkersBuildAgainstWhenServerListsTracksToExtract() {
    assertThat(wireShapes(SubtitleExtractionTrack.getDescriptor()))
        .containsExactly(
            tuple("stream_index", 1, "UINT32", "oneof track_source"),
            tuple("subtitle_file", 2, MEDIA_SOURCE_REF_TYPE, "oneof track_source"),
            tuple(
                "video_stream_captions",
                5,
                VideoStreamCaptions.getDescriptor().getFullName(),
                "oneof track_source"),
            tuple("language", 3, "STRING", "optional"),
            tuple("right_to_left", 4, "BOOL", "singular"));
    assertThat(wireShapes(VideoStreamCaptions.getDescriptor()))
        .containsExactly(tuple("video_stream_index", 1, "UINT32", "optional"));
  }

  @Test
  @DisplayName(
      "Should tell the captions of video stream 0 apart from captions that name no video stream"
          + " when a worker reads a caption track")
  void shouldTellCaptionsOfVideoStreamZeroApartFromCaptionsThatNameNoStreamWhenWorkerReadsTrack()
      throws Exception {
    var request =
        SubtitleExtractionRequest.newBuilder()
            .addTracks(
                SubtitleExtractionTrack.newBuilder()
                    .setVideoStreamCaptions(
                        VideoStreamCaptions.newBuilder().setVideoStreamIndex(0)))
            .addTracks(
                SubtitleExtractionTrack.newBuilder()
                    .setVideoStreamCaptions(VideoStreamCaptions.getDefaultInstance()))
            .build();

    var decoded = SubtitleExtractionRequest.parseFrom(request.toByteArray()).getTracksList();

    assertThat(decoded)
        .extracting(
            SubtitleExtractionTrack::getTrackSourceCase,
            track -> track.getVideoStreamCaptions().hasVideoStreamIndex())
        .containsExactly(
            tuple(TrackSourceCase.VIDEO_STREAM_CAPTIONS, true),
            tuple(TrackSourceCase.VIDEO_STREAM_CAPTIONS, false));
    assertThat(decoded.getFirst().getVideoStreamCaptions().getVideoStreamIndex()).isZero();
  }

  @Test
  @DisplayName(
      "Should keep the field numbers and types that workers build against when the server cancels"
          + " a subtitle extraction")
  void shouldKeepTheFieldNumbersAndTypesThatWorkersBuildAgainstWhenServerCancelsAnExtraction() {
    var command =
        EstablishWorkerSessionResponse.getDescriptor()
            .findFieldByName("cancel_subtitle_extraction");
    var event =
        EstablishWorkerSessionRequest.getDescriptor()
            .findFieldByName("subtitle_extraction_attempt_ended_without_report");

    assertThat(List.of(command, event))
        .extracting(SubtitleExtractionWorkerContractTest::wireShape)
        .containsExactly(
            tuple(
                "cancel_subtitle_extraction",
                9,
                CancelSubtitleExtractionCommand.getDescriptor().getFullName(),
                "oneof command"),
            tuple(
                "subtitle_extraction_attempt_ended_without_report",
                13,
                SubtitleExtractionAttemptEndedWithoutReport.getDescriptor().getFullName(),
                "oneof event"));
    assertThat(wireShapes(CancelSubtitleExtractionCommand.getDescriptor()))
        .containsExactly(
            tuple("target", 1, WORKER_IDENTITY_TYPE, "singular"),
            tuple("subtitle_extraction_attempt_id", 2, UUID_TYPE, "singular"));
    assertThat(wireShapes(SubtitleExtractionAttemptEndedWithoutReport.getDescriptor()))
        .containsExactly(tuple("subtitle_extraction_attempt_id", 1, UUID_TYPE, "singular"));
  }

  @Test
  @DisplayName(
      "Should keep the field numbers and types that workers build against when publishing the"
          + " subtitle extraction report call")
  void shouldKeepTheFieldNumbersAndTypesThatWorkersBuildAgainstWhenPublishingExtractionReport() {
    assertThat(wireShapes(ReportSubtitleExtractionAttemptRequest.getDescriptor()))
        .containsExactly(
            tuple(
                "metadata",
                1,
                SubtitleExtractionAttemptReportMetadata.getDescriptor().getFullName(),
                "oneof frame"),
            tuple(
                "document",
                2,
                SubtitleDocumentMetadata.getDescriptor().getFullName(),
                "oneof frame"),
            tuple("data", 3, "BYTES", "oneof frame"),
            tuple(
                "result",
                4,
                SubtitleExtractionAttemptResult.getDescriptor().getFullName(),
                "oneof frame"),
            tuple("font", 5, SubtitleFont.getDescriptor().getFullName(), "oneof frame"));
    assertThat(wireShapes(SubtitleExtractionAttemptReportMetadata.getDescriptor()))
        .containsExactly(
            tuple("worker_session_id", 1, UUID_TYPE, "singular"),
            tuple("worker", 2, WORKER_IDENTITY_TYPE, "singular"),
            tuple("subtitle_extraction_attempt_id", 3, UUID_TYPE, "singular"));
    assertThat(wireShapes(SubtitleDocumentMetadata.getDescriptor()))
        .containsExactly(
            tuple("track_index", 1, "UINT32", "singular"),
            tuple("format", 2, SubtitleDocumentFormat.getDescriptor().getFullName(), "singular"),
            tuple("content_length_bytes", 3, "UINT64", "singular"));
    assertThat(wireShapes(ReportSubtitleExtractionAttemptResponse.getDescriptor()))
        .containsExactly(
            tuple("subtitle_extraction_attempt_id", 1, UUID_TYPE, "singular"),
            tuple("accepted_length_bytes", 2, "UINT64", "singular"));
  }

  @Test
  @DisplayName(
      "Should keep the field numbers and types that workers build against when a worker reports"
          + " each track's outcome")
  void shouldKeepTheFieldNumbersAndTypesThatWorkersBuildAgainstWhenWorkerReportsTrackOutcomes() {
    assertThat(wireShapes(SubtitleExtractionAttemptResult.getDescriptor()))
        .containsExactly(
            tuple("tracks", 1, SubtitleTrackResults.getDescriptor().getFullName(), "oneof outcome"),
            tuple(
                "failure",
                2,
                SubtitleExtractionFailure.getDescriptor().getFullName(),
                "oneof outcome"));
    assertThat(wireShapes(SubtitleTrackResults.getDescriptor()))
        .containsExactly(
            tuple("tracks", 1, SubtitleTrackResult.getDescriptor().getFullName(), "repeated"));
    assertThat(wireShapes(SubtitleTrackResult.getDescriptor()))
        .containsExactly(
            tuple(
                "extracted",
                1,
                ExtractedSubtitleTrack.getDescriptor().getFullName(),
                "oneof outcome"),
            tuple(
                "failure", 2, SubtitleTrackFailure.getDescriptor().getFullName(), "oneof outcome"));
  }

  @Test
  @DisplayName(
      "Should keep the field numbers and types that workers build against when a worker reports"
          + " an extracted track's cues and its lost lines by reason")
  void shouldKeepTheFieldNumbersAndTypesThatWorkersBuildAgainstWhenWorkerReportsLostLines() {
    assertThat(wireShapes(ExtractedSubtitleTrack.getDescriptor()))
        .containsExactly(
            tuple("cue_count", 1, "UINT64", "singular"),
            tuple("lost_not_utf8_line_count", 2, "UINT64", "singular"),
            tuple("lost_ass_drawing_line_count", 3, "UINT64", "singular"),
            tuple("lost_other_line_count", 4, "UINT64", "singular"));
  }

  @Test
  @DisplayName(
      "Should keep the failure values that workers build against when a track has no document")
  void shouldKeepTheFailureValuesThatWorkersBuildAgainstWhenATrackHasNoDocument() {
    assertThat(values(SubtitleTrackFailure.getDescriptor()))
        .containsExactly(
            tuple("SUBTITLE_TRACK_FAILURE_UNSPECIFIED", 0),
            tuple("SUBTITLE_TRACK_FAILURE_SOURCE_UNAVAILABLE", 1),
            tuple("SUBTITLE_TRACK_FAILURE_NOT_A_SUBTITLE_STREAM", 2),
            tuple("SUBTITLE_TRACK_FAILURE_IMAGE_SUBTITLE_CODEC", 3),
            tuple("SUBTITLE_TRACK_FAILURE_UNSUPPORTED_CODEC", 4),
            tuple("SUBTITLE_TRACK_FAILURE_EXTRACTION_FAILED", 5),
            tuple("SUBTITLE_TRACK_FAILURE_DOCUMENT_TOO_LARGE", 6));
  }

  @Test
  @DisplayName(
      "Should keep the failure values that workers build against when an extraction fails as a"
          + " whole")
  void shouldKeepTheFailureValuesThatWorkersBuildAgainstWhenAnExtractionFailsAsAWhole() {
    assertThat(values(SubtitleExtractionFailure.getDescriptor()))
        .containsExactly(
            tuple("SUBTITLE_EXTRACTION_FAILURE_UNSPECIFIED", 0),
            tuple("SUBTITLE_EXTRACTION_FAILURE_UNSUPPORTED_VERSION", 1),
            tuple("SUBTITLE_EXTRACTION_FAILURE_INVALID_REQUEST", 2),
            tuple("SUBTITLE_EXTRACTION_FAILURE_NO_FREE_CAPACITY", 3),
            tuple("SUBTITLE_EXTRACTION_FAILURE_EXECUTION_FAILED", 4));
  }

  @Test
  @DisplayName(
      "Should keep the format values that workers build against when a document starts in the"
          + " report call")
  void shouldKeepTheFormatValuesThatWorkersBuildAgainstWhenADocumentStartsInTheReportCall() {
    assertThat(values(SubtitleDocumentFormat.getDescriptor()))
        .containsExactly(
            tuple("SUBTITLE_DOCUMENT_FORMAT_UNSPECIFIED", 0),
            tuple("SUBTITLE_DOCUMENT_FORMAT_WEBVTT", 1),
            tuple("SUBTITLE_DOCUMENT_FORMAT_SUBRIP", 2),
            tuple("SUBTITLE_DOCUMENT_FORMAT_ASS", 3),
            tuple("SUBTITLE_DOCUMENT_FORMAT_PGS", 4));
  }

  @Test
  @DisplayName(
      "Should keep the field numbers and types that workers build against when a worker reports a"
          + " font of the media file")
  void shouldKeepTheFieldNumbersAndTypesThatWorkersBuildAgainstWhenWorkerReportsAFont() {
    assertThat(wireShapes(SubtitleFont.getDescriptor()))
        .containsExactly(
            tuple("stream_index", 1, "UINT32", "singular"),
            tuple("file_name", 2, "STRING", "optional"),
            tuple("media_type", 3, "STRING", "optional"),
            tuple("content_length_bytes", 4, "UINT64", "oneof outcome"),
            tuple(
                "failure", 5, SubtitleFontFailure.getDescriptor().getFullName(), "oneof outcome"));
  }

  @Test
  @DisplayName(
      "Should keep the failure values that workers build against when a report holds no data of a"
          + " font")
  void shouldKeepTheFailureValuesThatWorkersBuildAgainstWhenAReportHoldsNoDataOfAFont() {
    assertThat(values(SubtitleFontFailure.getDescriptor()))
        .containsExactly(
            tuple("SUBTITLE_FONT_FAILURE_UNSPECIFIED", 0),
            tuple("SUBTITLE_FONT_FAILURE_TOO_LARGE", 1),
            tuple("SUBTITLE_FONT_FAILURE_UNREADABLE", 2));
  }

  @Test
  @DisplayName(
      "Should fit the result in one request when every track of the largest request reports its"
          + " longest result")
  void shouldFitTheResultInOneRequestWhenEveryTrackOfTheLargestRequestReportsItsLongestResult() {
    var longestTrackResult =
        SubtitleTrackResult.newBuilder()
            .setExtracted(
                ExtractedSubtitleTrack.newBuilder()
                    .setCueCount(LARGEST_UINT64)
                    .setLostNotUtf8LineCount(LARGEST_UINT64)
                    .setLostAssDrawingLineCount(LARGEST_UINT64)
                    .setLostOtherLineCount(LARGEST_UINT64))
            .build();
    var result =
        SubtitleExtractionAttemptResult.newBuilder()
            .setTracks(
                SubtitleTrackResults.newBuilder()
                    .addAllTracks(Collections.nCopies(TRACK_LIMIT, longestTrackResult)));

    var request = ReportSubtitleExtractionAttemptRequest.newBuilder().setResult(result).build();

    assertThat(request.getSerializedSize()).isLessThanOrEqualTo(REQUEST_LIMIT_BYTES);
  }

  // A field's type bounds its length unless the field is text, bytes or a list. A message's length
  // is then bounded when each such field has a limit.
  private static Set<String> fieldsOfUnboundedLength(Descriptor message) {
    var unbounded = new TreeSet<String>();

    for (var field : message.getFields()) {
      if (field.isRepeated() || field.getType() == Type.STRING || field.getType() == Type.BYTES) {
        unbounded.add(message.getName() + "." + field.getName());
      }

      if (field.getType() == Type.MESSAGE) {
        unbounded.addAll(fieldsOfUnboundedLength(field.getMessageType()));
      }
    }

    return unbounded;
  }

  private static List<Tuple> wireShapes(Descriptor message) {
    return message.getFields().stream()
        .map(SubtitleExtractionWorkerContractTest::wireShape)
        .toList();
  }

  private static List<Tuple> wireShapes(Descriptor message, String... names) {
    return message.getFields().stream()
        .filter(field -> List.of(names).contains(field.getName()))
        .map(SubtitleExtractionWorkerContractTest::wireShape)
        .toList();
  }

  // Each tuple holds what a renamed, renumbered or retyped field changes on the wire: the field's
  // name, number, type and how often it occurs.
  private static Tuple wireShape(FieldDescriptor field) {
    return tuple(field.getName(), field.getNumber(), typeOf(field), occurrenceOf(field));
  }

  private static String typeOf(FieldDescriptor field) {
    return switch (field.getType()) {
      case MESSAGE -> field.getMessageType().getFullName();
      case ENUM -> field.getEnumType().getFullName();
      default -> field.getType().name();
    };
  }

  private static String occurrenceOf(FieldDescriptor field) {
    if (field.isRepeated()) {
      return "repeated";
    }

    var oneof = field.getRealContainingOneof();
    if (oneof != null) {
      return "oneof " + oneof.getName();
    }

    if (field.getType() != Type.MESSAGE && field.hasPresence()) {
      return "optional";
    }

    return "singular";
  }

  private static List<Tuple> values(EnumDescriptor type) {
    return type.getValues().stream()
        .map(value -> tuple(value.getName(), value.getNumber()))
        .toList();
  }
}
