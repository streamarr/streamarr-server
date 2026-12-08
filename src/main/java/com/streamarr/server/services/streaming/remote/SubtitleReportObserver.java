package com.streamarr.server.services.streaming.remote;

import com.google.protobuf.ByteString;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.services.subtitle.SubtitleAttemptFile;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttemptEnd;
import com.streamarr.transcode.v1.ReportSubtitleExtractionAttemptRequest;
import com.streamarr.transcode.v1.ReportSubtitleExtractionAttemptResponse;
import com.streamarr.transcode.v1.SubtitleDocumentFormat;
import com.streamarr.transcode.v1.SubtitleDocumentMetadata;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptResult;
import com.streamarr.transcode.v1.SubtitleFont;
import com.streamarr.transcode.v1.Uuid;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import lombok.extern.slf4j.Slf4j;

/**
 * Reads one subtitle extraction report call (issue #60): the metadata, then each document and font
 * as a header and its chunks, then the result. Stores each document and delivered font as it
 * arrives, and ends the attempt when the call ends.
 */
@Slf4j
final class SubtitleReportObserver
    implements StreamObserver<ReportSubtitleExtractionAttemptRequest> {

  private static final String UNFINISHED_FILE =
      "A header or the result comes only after every byte of the document or font before it";

  private final UUID authenticatedWorkerId;
  private final LiveWorkerConnectionRegistry workerConnections;
  private final SubtitleReportLimits limits;
  private final StreamObserver<ReportSubtitleExtractionAttemptResponse> call;
  private final Map<Integer, Set<SubtitleDocumentFormat>> documents = new HashMap<>();
  private final Map<Integer, SubtitleFont> fonts = new LinkedHashMap<>();

  // Unset until the metadata names an attempt that this call may report.
  private SubtitleExtractionAttempts.ReportedAttempt attempt;
  private Uuid attemptId;
  // The document or delivered font whose chunks come next, until its last byte.
  private OutputStream file;
  private long missingBytes;
  private long acceptedBytes;
  // Unset until the result arrives.
  private SubtitleReportVerdict.Kept kept;
  private boolean closed;

  SubtitleReportObserver(
      UUID authenticatedWorkerId,
      LiveWorkerConnectionRegistry workerConnections,
      StreamObserver<ReportSubtitleExtractionAttemptResponse> call) {
    this.authenticatedWorkerId = authenticatedWorkerId;
    this.workerConnections = workerConnections;
    this.call = call;
    limits = workerConnections.subtitleReportLimits();
  }

  @Override
  public synchronized void onNext(ReportSubtitleExtractionAttemptRequest request) {
    if (closed) {
      return;
    }

    if (attempt == null) {
      admit(request);
      return;
    }

    if (kept != null) {
      breakRule("A report call sends nothing after its result");
      return;
    }

    switch (request.getFrameCase()) {
      case DOCUMENT -> openDocument(request.getDocument());
      case FONT -> openFont(request.getFont());
      case DATA -> write(request.getData());
      case RESULT -> judge(request.getResult());
      case METADATA -> breakRule("A report call sends its metadata once");
      case FRAME_NOT_SET -> breakRule("Every request of a report call holds a frame");
    }
  }

  private void admit(ReportSubtitleExtractionAttemptRequest request) {
    if (!request.hasMetadata()) {
      end(Status.INVALID_ARGUMENT.withDescription("Subtitle report metadata must come first"));
      return;
    }

    var metadata = request.getMetadata();
    var admission =
        workerConnections.admitSubtitleReport(
            authenticatedWorkerId, metadata, this::endForEndedAttempt);
    switch (admission) {
      case SubtitleReportAdmission.NotOwned _ ->
          end(
              Status.PERMISSION_DENIED.withDescription(
                  "Subtitle report names no subtitle extraction attempt of the worker's live"
                      + " session"));
      case SubtitleReportAdmission.AlreadyReported _ ->
          end(
              Status.ALREADY_EXISTS.withDescription(
                  "Another report call already reports the subtitle extraction attempt"));
      case SubtitleReportAdmission.Cancelled _ ->
          end(Status.CANCELLED.withDescription("Server cancelled the subtitle extraction attempt"));
      case SubtitleReportAdmission.Admitted(var admitted) -> {
        attempt = admitted;
        attemptId = metadata.getSubtitleExtractionAttemptId();
      }
    }
  }

  private void openDocument(SubtitleDocumentMetadata header) {
    if (file != null) {
      breakRule(UNFINISHED_FILE);
      return;
    }

    var tracks = attempt.target().tracks();
    var position = header.getTrackIndex();
    if (Integer.toUnsignedLong(position) >= tracks.size()) {
      breakRule("A document names a track of the request by its position");
      return;
    }

    var format = header.getFormat();
    var attemptFile = documentFile(tracks.get(position).trackNumber(), format);
    if (attemptFile.isEmpty()) {
      breakRule("A document is a WebVTT, SubRip or ASS document");
      return;
    }

    if (!holdsAllowedLength(header.getContentLengthBytes(), limits.documentLengthLimitBytes())) {
      breakRule("A document holds at least 1 byte and at most the document length limit");
      return;
    }

    var formats =
        documents.computeIfAbsent(position, _ -> EnumSet.noneOf(SubtitleDocumentFormat.class));
    if (formats.contains(format) || isSecondOriginal(format, formats)) {
      breakRule("A track has at most one WebVTT document and one original document");
      return;
    }

    formats.add(format);
    open(attemptFile.get(), header.getContentLengthBytes());
  }

  private static Optional<SubtitleAttemptFile> documentFile(
      int trackNumber, SubtitleDocumentFormat format) {
    return switch (format) {
      case SUBTITLE_DOCUMENT_FORMAT_WEBVTT ->
          Optional.of(new SubtitleAttemptFile.WebVttDocument(trackNumber));
      case SUBTITLE_DOCUMENT_FORMAT_SUBRIP ->
          Optional.of(
              new SubtitleAttemptFile.OriginalDocument(trackNumber, OriginalDocumentFormat.SUBRIP));
      case SUBTITLE_DOCUMENT_FORMAT_ASS ->
          Optional.of(
              new SubtitleAttemptFile.OriginalDocument(trackNumber, OriginalDocumentFormat.ASS));
      case SUBTITLE_DOCUMENT_FORMAT_UNSPECIFIED, UNRECOGNIZED -> Optional.empty();
    };
  }

  private static boolean isSecondOriginal(
      SubtitleDocumentFormat format, Set<SubtitleDocumentFormat> formats) {
    return isOriginal(format) && formats.stream().anyMatch(SubtitleReportObserver::isOriginal);
  }

  private static boolean isOriginal(SubtitleDocumentFormat format) {
    return format != SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_WEBVTT;
  }

  private void openFont(SubtitleFont header) {
    if (file != null) {
      breakRule(UNFINISHED_FILE);
      return;
    }

    var streamIndex = header.getStreamIndex();
    if (fonts.containsKey(streamIndex)) {
      breakRule("A report holds at most one font of each attachment stream");
      return;
    }

    if (header.getFileNameBytes().size() > SubtitleReportLimits.FONT_FILE_NAME_LENGTH_LIMIT_BYTES
        || header.getMediaTypeBytes().size()
            > SubtitleReportLimits.FONT_MEDIA_TYPE_LENGTH_LIMIT_BYTES) {
      breakRule("A font's file name and media type each hold at most 512 bytes of UTF-8");
      return;
    }

    switch (header.getOutcomeCase()) {
      case CONTENT_LENGTH_BYTES -> {
        if (!holdsAllowedLength(header.getContentLengthBytes(), limits.fontLengthLimitBytes())) {
          breakRule("A delivered font holds at least 1 byte and at most the font length limit");
          return;
        }

        fonts.put(streamIndex, header);
        open(new SubtitleAttemptFile.Font(streamIndex), header.getContentLengthBytes());
      }
      case FAILURE -> fonts.put(streamIndex, header);
      case OUTCOME_NOT_SET -> breakRule("A font is either delivered or failed");
    }
  }

  // The contract's lengths are unsigned.
  private static boolean holdsAllowedLength(long lengthBytes, long limitBytes) {
    return lengthBytes != 0 && Long.compareUnsigned(lengthBytes, limitBytes) <= 0;
  }

  private void open(SubtitleAttemptFile attemptFile, long lengthBytes) {
    try {
      file = attempt.target().create(attemptFile);
    } catch (UncheckedIOException e) {
      failToStore(e);
      return;
    }

    missingBytes = lengthBytes;
  }

  private void write(ByteString chunk) {
    if (file == null) {
      breakRule("A chunk follows the header of a document or of a delivered font");
      return;
    }

    if (chunk.isEmpty() || chunk.size() > SubtitleReportLimits.DATA_LENGTH_LIMIT_BYTES) {
      breakRule("A chunk holds at least 1 byte and at most the data length limit");
      return;
    }

    if (chunk.size() > missingBytes) {
      breakRule("A document or font holds no more bytes than its header states");
      return;
    }

    try {
      chunk.writeTo(file);
    } catch (IOException e) {
      failToStore(e);
      return;
    }

    missingBytes -= chunk.size();
    acceptedBytes += chunk.size();
    if (missingBytes == 0) {
      finishFile();
    }
  }

  private void finishFile() {
    var finished = file;
    file = null;
    try {
      finished.close();
    } catch (IOException e) {
      failToStore(e);
    }
  }

  private void judge(SubtitleExtractionAttemptResult result) {
    if (file != null) {
      breakRule(UNFINISHED_FILE);
      return;
    }

    var verdict =
        SubtitleReportResults.judge(
            result, attempt.target().tracks(), documents, List.copyOf(fonts.values()));
    switch (verdict) {
      case SubtitleReportVerdict.Broken(var rule) -> breakRule(rule);
      case SubtitleReportVerdict.Kept reported -> kept = reported;
    }
  }

  @Override
  public synchronized void onCompleted() {
    if (closed) {
      return;
    }

    if (attempt == null) {
      end(Status.INVALID_ARGUMENT.withDescription("Subtitle report metadata is required"));
      return;
    }

    if (kept == null) {
      breakRule("A report call ends with its result");
      return;
    }

    // An attempt that ended first ends this call too, with the status of its end.
    if (!attempt.end(kept.end())) {
      return;
    }

    closed = true;
    call.onNext(
        ReportSubtitleExtractionAttemptResponse.newBuilder()
            .setSubtitleExtractionAttemptId(attemptId)
            .setAcceptedLengthBytes(acceptedBytes)
            .build());
    call.onCompleted();
  }

  // The worker cancelled the call, its connection was lost, or it sent a message above the limit
  // of one message. gRPC reports all three alike.
  @Override
  public synchronized void onError(Throwable failure) {
    if (closed) {
      return;
    }

    log.warn("Subtitle report call from worker {} ended early", authenticatedWorkerId, failure);
    close();
    endAttempt(Optional.of(new SubtitleExtractionAttemptEnd.EndedWithoutReport()));
  }

  // The attempt has already ended without this call. The call has closed its file on return.
  private synchronized CompletionStage<Void> endForEndedAttempt(Status status) {
    if (!closed) {
      end(status);
    }

    return CompletableFuture.completedFuture(null);
  }

  private void breakRule(String rule) {
    end(Status.INVALID_ARGUMENT.withDescription(rule));
    endAttempt(Optional.of(new SubtitleExtractionAttemptEnd.EndedWithoutReport()));
  }

  // The server's own failure never counts against the media file, so the attempt stays untaken.
  private void failToStore(Exception failure) {
    log.error("Failed to store the subtitle report of attempt {}", attemptId, failure);
    end(Status.INTERNAL.withDescription("Server failed to store the subtitle report"));
    endAttempt(Optional.empty());
  }

  // Runs after the call closed its file, so the attempt's end never races a write.
  private void endAttempt(Optional<SubtitleExtractionAttemptEnd> end) {
    if (attempt != null) {
      attempt.end(end);
    }
  }

  private void end(Status status) {
    log.warn(
        "Ending subtitle report call from worker {}: {}",
        authenticatedWorkerId,
        status.getDescription());
    close();
    call.onError(status.asRuntimeException());
  }

  private void close() {
    closed = true;
    if (file == null) {
      return;
    }

    try {
      file.close();
    } catch (IOException e) {
      log.debug("Failed to close an unfinished file of subtitle report {}", attemptId, e);
    }

    file = null;
  }
}
