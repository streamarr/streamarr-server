package com.streamarr.server.repositories.playbackreport;

import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.playbackreport.NewPlaybackReport;
import com.streamarr.server.domain.playbackreport.PlaybackReportSubmission;
import com.streamarr.server.domain.playbackreport.StoredPlaybackReport;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PlaybackReportRepository {

  /** Stores the report and answers its ID. The caller holds the Profile's lock. */
  UUID save(NewPlaybackReport report);

  Optional<UUID> findIdOfSubmission(PlaybackReportSubmission submission);

  /** How many reports the Profile shared after the instant. */
  int countSharedSince(UUID profileId, Instant since);

  Optional<StoredPlaybackReport> findById(UUID id);

  /** The reports that the Profile shared, which the database deletes together with it. */
  List<UUID> findIdsByProfileId(UUID profileId);

  /** The stored reports among the ids, each at its place in the list, in no order. */
  List<Row<StoredPlaybackReport>> rowsWithIds(Collection<UUID> ids);

  /** The reports beyond the seek, newest first. */
  List<Row<StoredPlaybackReport>> rowsBeyond(Seek seek);

  int countUnread();

  /**
   * Marks the report read at the instant and answers whether it was unread. A report that was read
   * before keeps its first time.
   */
  boolean markRead(UUID id, Instant readAt);

  /**
   * Deletes the reports shared before the cutoff and answers how many. It leaves out a report that
   * another transaction has locked, so it never waits.
   */
  int deleteSharedBefore(Instant cutoff);
}
