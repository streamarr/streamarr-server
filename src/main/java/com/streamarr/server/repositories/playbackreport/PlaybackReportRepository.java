package com.streamarr.server.repositories.playbackreport;

import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.playbackreport.NewPlaybackReport;
import com.streamarr.server.domain.playbackreport.PlaybackReportSubmission;
import com.streamarr.server.domain.playbackreport.ReportedMedia;
import com.streamarr.server.domain.playbackreport.StoredPlaybackReport;
import java.time.Duration;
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

  /**
   * The reports that the Profile shared, which the database deletes together with it. Each is held
   * until the surrounding transaction ends, so the hourly deletion leaves it out.
   */
  List<UUID> lockIdsByProfileId(UUID profileId);

  /** What the media file is called now. Empty without a matched movie or episode with a title. */
  Optional<ReportedMedia> findMediaOf(UUID mediaFileId);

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
   * Deletes up to {@code limit} reports shared before the cutoff, oldest first, and answers which.
   * It leaves out a report that another transaction has locked. Every later lock wait of the
   * surrounding transaction fails after {@code lockWaitLimit}.
   */
  List<UUID> deleteSharedBefore(Instant cutoff, int limit, Duration lockWaitLimit);
}
