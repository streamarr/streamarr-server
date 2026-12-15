package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;

import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportAdmission;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportLimits;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportSessions;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptReportMetadata;
import java.util.UUID;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
final class WorkerSubtitleReports implements SubtitleReportSessions {
  private final LiveWorkerConnectionRegistry registry;
  private final SubtitleExtractionAttempts subtitleExtractions;
  private final SubtitleReportLimits subtitleReportLimits;

  @Override
  public SubtitleReportLimits subtitleReportLimits() {
    return subtitleReportLimits;
  }

  /**
   * Decides whether a report call may report the subtitle extraction attempt that its metadata
   * names: an attempt of the authenticated worker's live session that no other call reports.
   */
  @Override
  public SubtitleReportAdmission admitSubtitleReport(
      UUID authenticatedWorkerId,
      SubtitleExtractionAttemptReportMetadata metadata,
      ReportCall reportCall) {
    var connection =
        registry.currentConnection(
            authenticatedWorkerId, metadata.getWorkerSessionId(), metadata.getWorker());
    if (connection.isEmpty()) {
      return new SubtitleReportAdmission.NotOwned();
    }

    return subtitleExtractions.admitReport(
        connection.orElseThrow().workerSessionId(),
        fromProto(metadata.getSubtitleExtractionAttemptId()),
        reportCall);
  }
}
