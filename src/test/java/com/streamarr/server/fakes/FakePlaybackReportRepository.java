package com.streamarr.server.fakes;

import com.streamarr.server.domain.playbackreport.NewPlaybackReport;
import com.streamarr.server.domain.playbackreport.PlaybackReportSubmission;
import com.streamarr.server.domain.playbackreport.StoredPlaybackReport;
import com.streamarr.server.repositories.playbackreport.PlaybackReportRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Keeps shared playback reports in memory. */
public final class FakePlaybackReportRepository implements PlaybackReportRepository {

  private final Map<UUID, StoredPlaybackReport> reports = new LinkedHashMap<>();
  private final Map<PlaybackReportSubmission, UUID> idsBySubmission = new LinkedHashMap<>();

  /** The reports in the order they were stored. */
  public List<StoredPlaybackReport> storedReports() {
    return List.copyOf(reports.values());
  }

  @Override
  public UUID save(NewPlaybackReport report) {
    var id = UUID.randomUUID();
    var submission =
        PlaybackReportSubmission.builder()
            .profileId(report.profileId())
            .playbackSessionId(report.playbackSessionId())
            .submissionId(report.submissionId())
            .build();
    if (idsBySubmission.putIfAbsent(submission, id) != null) {
      throw new IllegalStateException("The submission is already stored.");
    }

    reports.put(
        id,
        StoredPlaybackReport.builder()
            .id(id)
            .sharedAt(report.sharedAt())
            .readAt(Optional.empty())
            .profileId(report.profileId())
            .profileName("Profile")
            .playbackSessionId(report.playbackSessionId())
            .streamSessionId(report.streamSessionId())
            .mediaFileId(Optional.of(report.mediaFileId()))
            .note(report.note())
            .decidedPlayback(report.decidedPlayback())
            .player(report.player())
            .capabilityDeclaration(report.capabilityDeclaration())
            .build());
    return id;
  }

  @Override
  public Optional<UUID> findIdOfSubmission(PlaybackReportSubmission submission) {
    return Optional.ofNullable(idsBySubmission.get(submission));
  }

  @Override
  public Optional<StoredPlaybackReport> findById(UUID id) {
    return Optional.ofNullable(reports.get(id));
  }
}
