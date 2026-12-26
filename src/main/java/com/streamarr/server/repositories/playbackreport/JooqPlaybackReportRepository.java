package com.streamarr.server.repositories.playbackreport;

import static com.streamarr.server.jooq.generated.tables.BaseCollectable.BASE_COLLECTABLE;
import static com.streamarr.server.jooq.generated.tables.Episode.EPISODE;
import static com.streamarr.server.jooq.generated.tables.MediaFile.MEDIA_FILE;
import static com.streamarr.server.jooq.generated.tables.Movie.MOVIE;
import static com.streamarr.server.jooq.generated.tables.PlaybackReport.PLAYBACK_REPORT;
import static com.streamarr.server.jooq.generated.tables.Profile.PROFILE;
import static com.streamarr.server.jooq.generated.tables.Season.SEASON;
import static org.jooq.impl.DSL.select;
import static org.jooq.impl.DSL.when;

import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.playbackreport.DecidedPlaybackMessage;
import com.streamarr.server.domain.playbackreport.NewPlaybackReport;
import com.streamarr.server.domain.playbackreport.PlaybackReportSubmission;
import com.streamarr.server.domain.playbackreport.ReportedMedia;
import com.streamarr.server.domain.playbackreport.ReportedMedia.EpisodePlace;
import com.streamarr.server.domain.playbackreport.StoredPlaybackReport;
import com.streamarr.server.repositories.Keyset;
import com.streamarr.server.repositories.PostgresTransactionLocks;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.SelectOnConditionStep;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class JooqPlaybackReportRepository implements PlaybackReportRepository {

  private static final Keyset<OffsetDateTime> NEWEST_FIRST =
      Keyset.<OffsetDateTime>builder()
          .sortValue(PLAYBACK_REPORT.SHARED_AT)
          .itemId(PLAYBACK_REPORT.ID)
          .build();

  // Null once the media file is removed.
  private static final Field<UUID> STORED_MEDIA_FILE_ID = MEDIA_FILE.ID.as("stored_media_file_id");

  private final DSLContext dsl;
  private final PostgresTransactionLocks transactionLocks;

  @Override
  public UUID save(NewPlaybackReport report) {
    var row = dsl.newRecord(PLAYBACK_REPORT);
    row.setSharedAt(report.sharedAt().atOffset(ZoneOffset.UTC));
    row.setProfileId(report.profileId());
    row.setPlaybackSessionId(report.playbackSessionId());
    row.setStreamSessionId(report.streamSessionId());
    row.setSubmissionId(report.submissionId());
    row.setMediaFileId(report.mediaFileId());
    row.setNote(report.note().orElse(null));
    row.setDecidedPlayback(report.decidedPlayback().encoded());
    row.setCapabilityDeclaration(
        report.capabilityDeclaration().map(CapabilityDeclarationJson::write).orElse(null));
    PlaybackReportColumns.write(row, report.player());
    return dsl.insertInto(PLAYBACK_REPORT)
        .set(row)
        .returning(PLAYBACK_REPORT.ID)
        .fetchSingle(PLAYBACK_REPORT.ID);
  }

  @Override
  public Optional<UUID> findIdOfSubmission(PlaybackReportSubmission submission) {
    return dsl.select(PLAYBACK_REPORT.ID)
        .from(PLAYBACK_REPORT)
        .where(PLAYBACK_REPORT.PROFILE_ID.eq(submission.profileId()))
        .and(PLAYBACK_REPORT.PLAYBACK_SESSION_ID.eq(submission.playbackSessionId()))
        .and(PLAYBACK_REPORT.SUBMISSION_ID.eq(submission.submissionId()))
        .fetchOptional(PLAYBACK_REPORT.ID);
  }

  @Override
  public int countSharedSince(UUID profileId, Instant since) {
    return dsl.fetchCount(
        PLAYBACK_REPORT,
        PLAYBACK_REPORT
            .PROFILE_ID
            .eq(profileId)
            .and(PLAYBACK_REPORT.SHARED_AT.gt(since.atOffset(ZoneOffset.UTC))));
  }

  @Override
  public Optional<StoredPlaybackReport> findById(UUID id) {
    return selectReports().where(PLAYBACK_REPORT.ID.eq(id)).fetchOptional(this::reportOf);
  }

  @Override
  public List<UUID> lockIdsByProfileId(UUID profileId) {
    return dsl.select(PLAYBACK_REPORT.ID)
        .from(PLAYBACK_REPORT)
        .where(PLAYBACK_REPORT.PROFILE_ID.eq(profileId))
        .orderBy(PLAYBACK_REPORT.ID)
        .forUpdate()
        .fetch(PLAYBACK_REPORT.ID);
  }

  @Override
  public Optional<ReportedMedia> findMediaOf(UUID mediaFileId) {
    var series = BASE_COLLECTABLE.as("series_collectable");
    var title =
        when(MOVIE.ID.isNotNull(), BASE_COLLECTABLE.TITLE).otherwise(series.TITLE).as("title");
    return dsl.select(title, SEASON.SEASON_NUMBER, EPISODE.EPISODE_NUMBER)
        .from(MEDIA_FILE)
        .join(BASE_COLLECTABLE)
        .on(BASE_COLLECTABLE.ID.eq(MEDIA_FILE.MEDIA_ID))
        .leftJoin(MOVIE)
        .on(MOVIE.ID.eq(BASE_COLLECTABLE.ID))
        .leftJoin(EPISODE)
        .on(EPISODE.ID.eq(BASE_COLLECTABLE.ID))
        .leftJoin(SEASON)
        .on(SEASON.ID.eq(EPISODE.SEASON_ID))
        .leftJoin(series)
        .on(series.ID.eq(SEASON.SERIES_ID))
        .where(MEDIA_FILE.ID.eq(mediaFileId))
        .fetchOptional()
        .filter(row -> StringUtils.isNotBlank(row.value1()))
        .map(row -> new ReportedMedia(row.value1(), placeOf(row.value2(), row.value3())));
  }

  private static Optional<EpisodePlace> placeOf(Integer seasonNumber, Integer episodeNumber) {
    return Optional.ofNullable(episodeNumber).map(number -> new EpisodePlace(seasonNumber, number));
  }

  @Override
  public List<Row<StoredPlaybackReport>> rowsWithIds(Collection<UUID> ids) {
    return selectReports().where(PLAYBACK_REPORT.ID.in(ids)).fetch(this::rowOf);
  }

  @Override
  public List<Row<StoredPlaybackReport>> rowsBeyond(Seek seek) {
    return NEWEST_FIRST.rowsBeyond(selectReports(), seek).fetch(this::rowOf);
  }

  @Override
  public int countUnread() {
    return dsl.fetchCount(PLAYBACK_REPORT, PLAYBACK_REPORT.READ_AT.isNull());
  }

  @Override
  public boolean markRead(UUID id, Instant readAt) {
    return dsl.update(PLAYBACK_REPORT)
            .set(PLAYBACK_REPORT.READ_AT, readAt.atOffset(ZoneOffset.UTC))
            .where(PLAYBACK_REPORT.ID.eq(id))
            .and(PLAYBACK_REPORT.READ_AT.isNull())
            .execute()
        > 0;
  }

  @Override
  public List<UUID> deleteSharedBefore(Instant cutoff, int limit, Duration lockWaitLimit) {
    transactionLocks.limitLockWait(lockWaitLimit);
    var expired =
        select(PLAYBACK_REPORT.ID)
            .from(PLAYBACK_REPORT)
            .where(PLAYBACK_REPORT.SHARED_AT.lt(cutoff.atOffset(ZoneOffset.UTC)))
            .orderBy(PLAYBACK_REPORT.SHARED_AT, PLAYBACK_REPORT.ID)
            .limit(limit)
            .forUpdate()
            .skipLocked();
    return dsl.deleteFrom(PLAYBACK_REPORT)
        .where(PLAYBACK_REPORT.ID.in(expired))
        .returningResult(PLAYBACK_REPORT.ID)
        .fetch(PLAYBACK_REPORT.ID);
  }

  private SelectOnConditionStep<Record> selectReports() {
    return dsl.select(PLAYBACK_REPORT.asterisk(), PROFILE.NAME, STORED_MEDIA_FILE_ID)
        .from(PLAYBACK_REPORT)
        .join(PROFILE)
        .on(PROFILE.ID.eq(PLAYBACK_REPORT.PROFILE_ID))
        .leftJoin(MEDIA_FILE)
        .on(MEDIA_FILE.ID.eq(PLAYBACK_REPORT.MEDIA_FILE_ID));
  }

  private Row<StoredPlaybackReport> rowOf(Record fetched) {
    return new Row<>(reportOf(fetched), NEWEST_FIRST.rowOf(fetched).position());
  }

  private StoredPlaybackReport reportOf(Record fetched) {
    var row = fetched.into(PLAYBACK_REPORT);
    return StoredPlaybackReport.builder()
        .id(row.getId())
        .sharedAt(row.getSharedAt().toInstant())
        .readAt(Optional.ofNullable(row.getReadAt()).map(OffsetDateTime::toInstant))
        .profileId(row.getProfileId())
        .profileName(fetched.get(PROFILE.NAME))
        .playbackSessionId(row.getPlaybackSessionId())
        .streamSessionId(row.getStreamSessionId())
        .mediaFileId(Optional.ofNullable(fetched.get(STORED_MEDIA_FILE_ID)))
        .note(Optional.ofNullable(row.getNote()))
        .decidedPlayback(new DecidedPlaybackMessage(row.getDecidedPlayback()))
        .player(PlaybackReportColumns.read(row))
        .capabilityDeclaration(
            Optional.ofNullable(row.getCapabilityDeclaration())
                .map(CapabilityDeclarationJson::read))
        .build();
  }
}
