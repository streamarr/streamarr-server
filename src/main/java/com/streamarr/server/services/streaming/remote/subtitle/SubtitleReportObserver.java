package com.streamarr.server.services.streaming.remote.subtitle;

import com.google.protobuf.ByteString;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportSessions.ReportedAttempt;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import lombok.extern.slf4j.Slf4j;

/**
 * Reads one subtitle extraction report call (issue #60): the metadata, then each document and font
 * as a header and its chunks, then the result. Stores each document and delivered font as it
 * arrives, and ends the attempt when the call ends.
 */
@Slf4j
public final class SubtitleReportObserver
    implements StreamObserver<ReportSubtitleExtractionAttemptRequest> {

  private static final String UNFINISHED_FILE =
      "A header or the result comes only after every byte of the document or font before it";
  private static final Executor CLOSERS =
      command -> Thread.ofVirtual().name("worker-subtitle-report-close").start(command);

  private final UUID authenticatedWorkerId;
  private final SubtitleReportSessions workerConnections;
  private final SubtitleReportLimits limits;
  private final StreamObserver<ReportSubtitleExtractionAttemptResponse> call;
  private final Map<Integer, Set<SubtitleDocumentFormat>> documents = new HashMap<>();
  private final Map<Integer, SubtitleFont> fonts = new LinkedHashMap<>();
  private final Set<Integer> unsignedWebVttDocuments = new HashSet<>();

  // Unset until the metadata names an attempt that this call may report.
  private ReportedAttempt attempt;
  private Uuid attemptId;
  // The document or delivered font whose chunks come next, until its last byte.
  private OutputStream file;
  // The first bytes of that file when it is a WebVTT document; unset for any other file.
  private WebVttHead webVttHead;
  private long missingBytes;
  private long acceptedBytes;
  // Unset until the result arrives.
  private SubtitleReportVerdict.Kept kept;
  private final Object lock = new Object();
  // Guarded by lock. A callback runs while reading, and none starts once closing.
  private boolean reading;
  private boolean closing;
  private boolean answered;
  // Completes once the call reads no more and its file is closed.
  private final CompletableFuture<Void> closed = new CompletableFuture<>();

  public SubtitleReportObserver(
      UUID authenticatedWorkerId,
      SubtitleReportSessions workerConnections,
      StreamObserver<ReportSubtitleExtractionAttemptResponse> call) {
    this.authenticatedWorkerId = authenticatedWorkerId;
    this.workerConnections = workerConnections;
    this.call = call;
    limits = workerConnections.subtitleReportLimits();
  }

  @Override
  public void onNext(ReportSubtitleExtractionAttemptRequest request) {
    if (!enter()) {
      return;
    }

    try {
      read(request);
    } finally {
      leave();
    }
  }

  private void read(ReportSubtitleExtractionAttemptRequest request) {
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

    var track = tracks.get(position);
    var format = header.getFormat();
    var attemptFile = documentFile(track, format);
    if (attemptFile.isEmpty()) {
      breakRule(documentRuleOf(track));
      return;
    }

    if (!holdsAllowedLength(header.getContentLengthBytes(), lengthLimitOf(format))) {
      breakRule("A document holds at least 1 byte and at most its format's length limit");
      return;
    }

    var formats =
        documents.computeIfAbsent(position, _ -> EnumSet.noneOf(SubtitleDocumentFormat.class));
    if (formats.contains(format) || isSecondOriginal(format, formats)) {
      breakRule("A track has at most one WebVTT document and one original document");
      return;
    }

    formats.add(format);
    if (format == SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_WEBVTT) {
      webVttHead = new WebVttHead(position);
    }

    open(attemptFile.get(), header.getContentLengthBytes());
  }

  // A PGS track keeps its SUP document alone; every other track keeps text documents.
  private static String documentRuleOf(SubtitleExtractionTrack track) {
    if (isPgsTrack(track)) {
      return "A PGS track's document is its SUP document alone";
    }

    return "A document is a WebVTT, SubRip or ASS document";
  }

  private long lengthLimitOf(SubtitleDocumentFormat format) {
    return switch (format) {
      case SUBTITLE_DOCUMENT_FORMAT_ASS -> limits.assDocumentLengthLimitBytes();
      case SUBTITLE_DOCUMENT_FORMAT_PGS -> limits.pgsDocumentLengthLimitBytes();
      case SUBTITLE_DOCUMENT_FORMAT_WEBVTT,
          SUBTITLE_DOCUMENT_FORMAT_SUBRIP,
          SUBTITLE_DOCUMENT_FORMAT_UNSPECIFIED,
          UNRECOGNIZED ->
          limits.documentLengthLimitBytes();
    };
  }

  private static Optional<SubtitleAttemptFile> documentFile(
      SubtitleExtractionTrack track, SubtitleDocumentFormat format) {
    if (isPgsTrack(track)) {
      return supDocumentFile(track.trackNumber(), format);
    }

    return switch (format) {
      case SUBTITLE_DOCUMENT_FORMAT_WEBVTT ->
          Optional.of(new SubtitleAttemptFile.WebVttDocument(track.trackNumber()));
      case SUBTITLE_DOCUMENT_FORMAT_SUBRIP ->
          Optional.of(
              new SubtitleAttemptFile.OriginalDocument(
                  track.trackNumber(), OriginalDocumentFormat.SUBRIP));
      case SUBTITLE_DOCUMENT_FORMAT_ASS ->
          Optional.of(
              new SubtitleAttemptFile.OriginalDocument(
                  track.trackNumber(), OriginalDocumentFormat.ASS));
      case SUBTITLE_DOCUMENT_FORMAT_PGS, SUBTITLE_DOCUMENT_FORMAT_UNSPECIFIED, UNRECOGNIZED ->
          Optional.empty();
    };
  }

  private static Optional<SubtitleAttemptFile> supDocumentFile(
      int trackNumber, SubtitleDocumentFormat format) {
    if (format != SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_PGS) {
      return Optional.empty();
    }

    return Optional.of(
        new SubtitleAttemptFile.OriginalDocument(trackNumber, OriginalDocumentFormat.PGS));
  }

  private static boolean isPgsTrack(SubtitleExtractionTrack track) {
    return track.source() instanceof SubtitleTrackSource.InFilePgsStream;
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

    if (webVttHead != null) {
      webVttHead.read(chunk);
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
    readWebVttSignature();
    try {
      finished.close();
    } catch (IOException e) {
      failToStore(e);
    }
  }

  private void readWebVttSignature() {
    if (webVttHead != null && !webVttHead.opensWithTheSignature()) {
      unsignedWebVttDocuments.add(webVttHead.trackPosition());
    }

    webVttHead = null;
  }

  private void judge(SubtitleExtractionAttemptResult result) {
    if (file != null) {
      breakRule(UNFINISHED_FILE);
      return;
    }

    var verdict =
        SubtitleReportResults.judge(
            result,
            attempt.target().tracks(),
            new ReportedDocuments(documents, Set.copyOf(unsignedWebVttDocuments)),
            List.copyOf(fonts.values()));
    switch (verdict) {
      case SubtitleReportVerdict.Broken(var rule) -> breakRule(rule);
      case SubtitleReportVerdict.Kept reported -> kept = reported;
    }
  }

  @Override
  public void onCompleted() {
    if (!enter()) {
      return;
    }

    try {
      complete();
    } finally {
      leave();
    }
  }

  private void complete() {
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

    // No other end of the attempt answers the call once its report has ended the attempt.
    stopReading();
    call.onNext(
        ReportSubtitleExtractionAttemptResponse.newBuilder()
            .setSubtitleExtractionAttemptId(attemptId)
            .setAcceptedLengthBytes(acceptedBytes)
            .build());
    call.onCompleted();
  }

  // The worker cancelled the call, its connection was lost, or it sent a message above the limit
  // of one message. gRPC reports all three alike, and has ended the call.
  @Override
  public void onError(Throwable failure) {
    if (!enter()) {
      return;
    }

    try {
      log.warn("Subtitle report call from worker {} ended early", authenticatedWorkerId, failure);
      claimAnswer();
      stopReading();
      closeFile();
      endAttempt(Optional.of(new SubtitleExtractionAttemptEnd.EndedWithoutReport()));
    } finally {
      leave();
    }
  }

  // The attempt has already ended without this call. A running callback closes the file as it
  // leaves; otherwise a closer does, as no thread that ends an attempt may wait for the disk.
  private CompletionStage<Void> endForEndedAttempt(Status status) {
    boolean answer;
    boolean closeNow;
    synchronized (lock) {
      answer = !answered;
      answered = true;
      closeNow = !closing && !reading;
      closing = true;
    }

    if (answer) {
      call.onError(status.asRuntimeException());
    }

    if (closeNow) {
      CLOSERS.execute(this::closeAndFinish);
    }

    return closed;
  }

  private boolean enter() {
    synchronized (lock) {
      if (closing) {
        return false;
      }

      reading = true;
      return true;
    }
  }

  private void leave() {
    boolean finish;
    synchronized (lock) {
      reading = false;
      finish = closing;
    }

    if (finish) {
      closeAndFinish();
    }
  }

  private void stopReading() {
    synchronized (lock) {
      closing = true;
    }
  }

  // The call answers once: with its response, or with the status that ended it.
  private boolean claimAnswer() {
    synchronized (lock) {
      var claimed = !answered;
      answered = true;
      return claimed;
    }
  }

  // The execution deletes what the call wrote, with the attempt's folder, once the attempt ends.
  private void closeAndFinish() {
    closeFile();
    closed.complete(null);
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
    stopReading();
    closeFile();
    if (claimAnswer()) {
      call.onError(status.asRuntimeException());
    }
  }

  private void closeFile() {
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
