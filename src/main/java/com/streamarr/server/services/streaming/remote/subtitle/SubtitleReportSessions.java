package com.streamarr.server.services.streaming.remote.subtitle;

import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.services.subtitle.SubtitleAttemptFile;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttemptEnd;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptReportMetadata;
import io.grpc.Status;
import java.io.OutputStream;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletionStage;

public interface SubtitleReportSessions {

  SubtitleReportLimits subtitleReportLimits();

  SubtitleReportAdmission admitSubtitleReport(
      UUID authenticatedWorkerId,
      SubtitleExtractionAttemptReportMetadata metadata,
      ReportCall reportCall);

  interface Target {
    List<SubtitleExtractionTrack> tracks();

    OutputStream create(SubtitleAttemptFile file);
  }

  /** An attempt whose report call the server admitted. */
  interface ReportedAttempt {

    Target target();

    /**
     * Ends the attempt as its report call ends, which frees its unit. False when the attempt ended
     * first, which ends the call too.
     */
    boolean end(Optional<SubtitleExtractionAttemptEnd> end);
  }

  /** The admitted report call of an attempt, as the attempt's end sees it. */
  @FunctionalInterface
  interface ReportCall {

    /**
     * Ends the call with the status unless it has ended, and never waits. The stage completes once
     * the call can create and write no file of the attempt.
     */
    CompletionStage<Void> end(Status status);
  }
}
