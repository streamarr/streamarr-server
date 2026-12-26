package com.streamarr.server.repositories.playbackreport;

import com.streamarr.server.domain.playbackreport.NewPlaybackReport;
import com.streamarr.server.domain.playbackreport.PlaybackReportSubmission;
import com.streamarr.server.domain.playbackreport.StoredPlaybackReport;
import java.util.Optional;
import java.util.UUID;

public interface PlaybackReportRepository {

  /** Stores the report and answers its ID. The caller holds the Profile's lock. */
  UUID save(NewPlaybackReport report);

  Optional<UUID> findIdOfSubmission(PlaybackReportSubmission submission);

  Optional<StoredPlaybackReport> findById(UUID id);
}
