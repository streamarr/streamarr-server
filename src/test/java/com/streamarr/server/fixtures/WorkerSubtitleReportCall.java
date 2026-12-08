package com.streamarr.server.fixtures;

import com.google.protobuf.ByteString;
import com.streamarr.transcode.v1.ExtractedSubtitleTrack;
import com.streamarr.transcode.v1.ReportSubtitleExtractionAttemptRequest;
import com.streamarr.transcode.v1.ReportSubtitleExtractionAttemptResponse;
import com.streamarr.transcode.v1.SubtitleDocumentFormat;
import com.streamarr.transcode.v1.SubtitleDocumentMetadata;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptReportMetadata;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptResult;
import com.streamarr.transcode.v1.SubtitleExtractionFailure;
import com.streamarr.transcode.v1.SubtitleFont;
import com.streamarr.transcode.v1.SubtitleTrackFailure;
import com.streamarr.transcode.v1.SubtitleTrackResult;
import com.streamarr.transcode.v1.SubtitleTrackResults;
import com.streamarr.transcode.v1.TranscodeWorkerServiceGrpc;
import io.grpc.Channel;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * One subtitle extraction report call that the test sends request by request, as a worker does. The
 * answer completes with the server's answer, or exceptionally with the status that ended the call.
 */
public final class WorkerSubtitleReportCall {

  /** The data length limit that the server states when it accepts a worker session. */
  public static final int DATA_LENGTH_LIMIT_BYTES = 65_536;

  private final StreamObserver<ReportSubtitleExtractionAttemptRequest> requests;
  private final CompletableFuture<ReportSubtitleExtractionAttemptResponse> answer =
      new CompletableFuture<>();
  // gRPC calls the observer one callback at a time.
  private ReportSubtitleExtractionAttemptResponse received;

  private WorkerSubtitleReportCall(Channel channel) {
    requests =
        TranscodeWorkerServiceGrpc.newStub(channel)
            .reportSubtitleExtractionAttempt(
                new StreamObserver<>() {
                  @Override
                  public void onNext(ReportSubtitleExtractionAttemptResponse response) {
                    received = response;
                  }

                  // A response that a non-OK status follows is no answer.
                  @Override
                  public void onError(Throwable failure) {
                    answer.completeExceptionally(failure);
                  }

                  @Override
                  public void onCompleted() {
                    if (received == null) {
                      answer.completeExceptionally(
                          new IllegalStateException("The call ended OK without an answer"));
                      return;
                    }

                    answer.complete(received);
                  }
                });
  }

  /** Opens a report call and sends no request yet. */
  static WorkerSubtitleReportCall open(Channel channel) {
    return new WorkerSubtitleReportCall(channel);
  }

  /** Opens a report call whose first request carries the metadata. */
  static WorkerSubtitleReportCall open(
      Channel channel, SubtitleExtractionAttemptReportMetadata metadata) {
    return open(channel)
        .send(ReportSubtitleExtractionAttemptRequest.newBuilder().setMetadata(metadata).build());
  }

  public WorkerSubtitleReportCall send(ReportSubtitleExtractionAttemptRequest request) {
    requests.onNext(request);
    return this;
  }

  /** Sends the document's header and then its bytes, in chunks of at most the data limit. */
  public WorkerSubtitleReportCall document(
      int trackIndex, SubtitleDocumentFormat format, ByteString content) {
    header(documentHeader(trackIndex, format).setContentLengthBytes(content.size()));
    return chunks(content);
  }

  /** Sends a delivered font's header, which states the content's length, and then its bytes. */
  public WorkerSubtitleReportCall font(SubtitleFont.Builder header, ByteString content) {
    header(header.setContentLengthBytes(content.size()));
    return chunks(content);
  }

  /** Sends a header that describes a document or a font without sending its bytes. */
  public WorkerSubtitleReportCall header(SubtitleDocumentMetadata.Builder document) {
    return send(ReportSubtitleExtractionAttemptRequest.newBuilder().setDocument(document).build());
  }

  public WorkerSubtitleReportCall header(SubtitleFont.Builder font) {
    return send(ReportSubtitleExtractionAttemptRequest.newBuilder().setFont(font).build());
  }

  public WorkerSubtitleReportCall data(ByteString chunk) {
    return send(ReportSubtitleExtractionAttemptRequest.newBuilder().setData(chunk).build());
  }

  public WorkerSubtitleReportCall result(SubtitleExtractionAttemptResult.Builder result) {
    return send(ReportSubtitleExtractionAttemptRequest.newBuilder().setResult(result).build());
  }

  /** Sends the result and half-closes the call. */
  public CompletableFuture<ReportSubtitleExtractionAttemptResponse> finish(
      SubtitleExtractionAttemptResult.Builder result) {
    return result(result).halfClose();
  }

  public CompletableFuture<ReportSubtitleExtractionAttemptResponse> halfClose() {
    requests.onCompleted();
    return answer;
  }

  public CompletableFuture<ReportSubtitleExtractionAttemptResponse> answer() {
    return answer;
  }

  /** Cancels the call, as a worker that received a cancel command does. */
  public void cancel() {
    requests.onError(Status.CANCELLED.asRuntimeException());
  }

  public static SubtitleDocumentMetadata.Builder documentHeader(
      int trackIndex, SubtitleDocumentFormat format) {
    return SubtitleDocumentMetadata.newBuilder().setTrackIndex(trackIndex).setFormat(format);
  }

  /** A font's header without an outcome. */
  public static SubtitleFont.Builder fontHeader(int streamIndex) {
    return SubtitleFont.newBuilder().setStreamIndex(streamIndex);
  }

  public static SubtitleExtractionAttemptResult.Builder trackResults(
      SubtitleTrackResult.Builder... tracks) {
    return trackResults(List.of(tracks));
  }

  public static SubtitleExtractionAttemptResult.Builder trackResults(
      List<SubtitleTrackResult.Builder> tracks) {
    var results = SubtitleTrackResults.newBuilder();
    tracks.forEach(results::addTracks);
    return SubtitleExtractionAttemptResult.newBuilder().setTracks(results);
  }

  public static SubtitleTrackResult.Builder extractedTrack(ExtractedSubtitleTrack.Builder track) {
    return SubtitleTrackResult.newBuilder().setExtracted(track);
  }

  public static SubtitleTrackResult.Builder failedTrack(SubtitleTrackFailure failure) {
    return SubtitleTrackResult.newBuilder().setFailure(failure);
  }

  public static SubtitleExtractionAttemptResult.Builder attemptFailure(
      SubtitleExtractionFailure failure) {
    return SubtitleExtractionAttemptResult.newBuilder().setFailure(failure);
  }

  private WorkerSubtitleReportCall chunks(ByteString content) {
    for (var sent = 0; sent < content.size(); sent += DATA_LENGTH_LIMIT_BYTES) {
      data(content.substring(sent, Math.min(content.size(), sent + DATA_LENGTH_LIMIT_BYTES)));
    }

    return this;
  }
}
