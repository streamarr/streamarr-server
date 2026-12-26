package com.streamarr.server.repositories.playbackreport;

import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.playbackreport.NewPlaybackReport;
import com.streamarr.server.domain.playbackreport.PlaybackReportSubmission;
import com.streamarr.server.domain.playbackreport.StoredPlaybackReport;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PlaybackReportRepository {

  /** Stores the report and answers its ID. The caller holds the Profile's lock. */
  UUID save(NewPlaybackReport report);

  Optional<UUID> findIdOfSubmission(PlaybackReportSubmission submission);

  Optional<StoredPlaybackReport> findById(UUID id);

  /** The reports beyond the seek, newest first. */
  List<Row<StoredPlaybackReport>> rowsBeyond(Seek seek);

  int countUnread();

  /** Marks the report read at the instant. A report that was read before keeps its first time. */
  void markRead(UUID id, Instant readAt);
}
