package com.streamarr.server.fakes;

import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.pagination.SortValue;
import com.streamarr.server.domain.playbackreport.NewPlaybackReport;
import com.streamarr.server.domain.playbackreport.PlaybackReportSubmission;
import com.streamarr.server.domain.playbackreport.ReportedMedia;
import com.streamarr.server.domain.playbackreport.StoredPlaybackReport;
import com.streamarr.server.repositories.playbackreport.PlaybackReportRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Keeps shared playback reports in memory. */
public final class FakePlaybackReportRepository implements PlaybackReportRepository {

  private final Map<UUID, StoredPlaybackReport> reports = new LinkedHashMap<>();
  private final Map<PlaybackReportSubmission, UUID> idsBySubmission = new LinkedHashMap<>();
  private final Map<UUID, ReportedMedia> mediaByFileId = new HashMap<>();

  /** Matches the media file to a movie or episode. */
  public void match(UUID mediaFileId, ReportedMedia media) {
    mediaByFileId.put(mediaFileId, media);
  }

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
  public int countSharedSince(UUID profileId, Instant since) {
    return (int)
        reports.values().stream()
            .filter(report -> report.profileId().equals(profileId))
            .filter(report -> report.sharedAt().isAfter(since))
            .count();
  }

  @Override
  public Optional<StoredPlaybackReport> findById(UUID id) {
    return Optional.ofNullable(reports.get(id));
  }

  @Override
  public List<UUID> lockIdsByProfileId(UUID profileId) {
    return reports.values().stream()
        .filter(report -> report.profileId().equals(profileId))
        .map(StoredPlaybackReport::id)
        .toList();
  }

  @Override
  public Optional<ReportedMedia> findMediaOf(UUID mediaFileId) {
    return Optional.ofNullable(mediaByFileId.get(mediaFileId));
  }

  @Override
  public List<Row<StoredPlaybackReport>> rowsWithIds(Collection<UUID> ids) {
    return ids.stream()
        .map(reports::get)
        .filter(Objects::nonNull)
        .map(FakePlaybackReportRepository::rowOf)
        .toList();
  }

  @Override
  public List<Row<StoredPlaybackReport>> rowsBeyond(Seek seek) {
    var rows = reports.values().stream().map(FakePlaybackReportRepository::rowOf).toList();
    return InMemoryKeyset.rowsBeyond(rows, seek);
  }

  private static Row<StoredPlaybackReport> rowOf(StoredPlaybackReport report) {
    return new Row<>(report, new Position(new SortValue.OfInstant(report.sharedAt()), report.id()));
  }

  @Override
  public List<UUID> deleteSharedBefore(Instant cutoff, int limit, Duration lockWaitLimit) {
    var deleted =
        reports.values().stream()
            .filter(report -> report.sharedAt().isBefore(cutoff))
            .sorted(
                Comparator.comparing(StoredPlaybackReport::sharedAt)
                    .thenComparing(report -> report.id().toString()))
            .map(StoredPlaybackReport::id)
            .limit(limit)
            .toList();
    deleted.forEach(reports::remove);
    return deleted;
  }

  @Override
  public int countUnread() {
    return (int) reports.values().stream().filter(report -> report.readAt().isEmpty()).count();
  }

  @Override
  public boolean markRead(UUID id, Instant readAt) {
    var report = reports.get(id);
    if (report == null || report.readAt().isPresent()) {
      return false;
    }

    reports.put(id, report.toBuilder().readAt(Optional.of(readAt)).build());
    return true;
  }
}
