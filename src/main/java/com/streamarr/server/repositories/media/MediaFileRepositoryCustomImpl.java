package com.streamarr.server.repositories.media;

import static com.streamarr.server.jooq.generated.tables.BaseCollectable.BASE_COLLECTABLE;
import static com.streamarr.server.jooq.generated.tables.Episode.EPISODE;
import static com.streamarr.server.jooq.generated.tables.MediaFile.MEDIA_FILE;

import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.EpisodeListing;
import com.streamarr.server.domain.media.MatchingFailure;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.jooq.generated.enums.ItemResultFailureReason;
import com.streamarr.server.repositories.JooqQueryHelper;
import com.streamarr.server.repositories.Keyset;
import jakarta.persistence.EntityManager;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.transaction.annotation.Transactional;

@RequiredArgsConstructor
public class MediaFileRepositoryCustomImpl implements MediaFileRepositoryCustom {

  private final DSLContext dsl;
  private final EntityManager entityManager;

  @Override
  @Transactional
  public void insertIfAbsent(MediaFile mediaFile) {
    dsl.insertInto(MEDIA_FILE)
        .set(MEDIA_FILE.STATUS, toJooq(mediaFile.getStatus()))
        .set(MEDIA_FILE.FILENAME, mediaFile.getFilename())
        .set(MEDIA_FILE.FILEPATH_URI, mediaFile.getFilepathUri())
        .set(MEDIA_FILE.SIZE, mediaFile.getSize())
        .set(MEDIA_FILE.LIBRARY_ID, mediaFile.getLibraryId())
        .onConflict(MEDIA_FILE.FILEPATH_URI)
        .doNothing()
        .execute();
  }

  @Override
  @Transactional
  public void updateFilename(UUID mediaFileId, String filename) {
    dsl.update(MEDIA_FILE)
        .set(MEDIA_FILE.FILENAME, filename)
        .where(MEDIA_FILE.ID.eq(mediaFileId))
        .execute();
  }

  @Override
  public List<UUID> findMediaFileIdsByMediaIds(Collection<UUID> mediaIds) {
    return dsl.select(MEDIA_FILE.ID)
        .from(MEDIA_FILE)
        .where(MEDIA_FILE.MEDIA_ID.in(mediaIds))
        .fetch(MEDIA_FILE.ID);
  }

  @Override
  public Optional<UUID> findMediaIdByMediaFileId(UUID mediaFileId) {
    return dsl.select(MEDIA_FILE.MEDIA_ID)
        .from(MEDIA_FILE)
        .where(MEDIA_FILE.ID.eq(mediaFileId))
        .fetchOptional(MEDIA_FILE.MEDIA_ID);
  }

  @Override
  public Set<UUID> findDistinctMediaIdsByMediaIdIn(Collection<UUID> mediaIds) {
    var query =
        dsl.selectDistinct(MEDIA_FILE.MEDIA_ID)
            .from(MEDIA_FILE)
            .where(MEDIA_FILE.MEDIA_ID.in(mediaIds));

    return new HashSet<>(JooqQueryHelper.nativeQuery(entityManager, query, UUID.class));
  }

  @Override
  @Transactional
  public boolean tryMarkMatchingFailed(UUID mediaFileId, MatchingFailure failure) {
    ItemResultFailureReason reason = null;
    if (failure.reason() != null) {
      reason = ItemResultFailureReason.lookupLiteral(failure.reason().name());
    }

    return dsl.update(MEDIA_FILE)
            .set(MEDIA_FILE.STATUS, toJooq(failure.status()))
            .set(MEDIA_FILE.FAILURE_REASON, reason)
            .where(MEDIA_FILE.ID.eq(mediaFileId))
            .and(
                MEDIA_FILE.STATUS.notIn(
                    toJooq(MediaFileStatus.MATCHED), toJooq(MediaFileStatus.EPISODE_NOT_LISTED)))
            .execute()
        > 0;
  }

  @Override
  public Map<MediaFileStatus, Long> countStatuses(Collection<UUID> mediaFileIds) {
    var counts = new EnumMap<MediaFileStatus, Long>(MediaFileStatus.class);
    dsl.select(MEDIA_FILE.STATUS, DSL.count())
        .from(MEDIA_FILE)
        .where(MEDIA_FILE.ID.eq(DSL.any(mediaFileIds.toArray(UUID[]::new))))
        .groupBy(MEDIA_FILE.STATUS)
        .forEach(row ->
            counts.put(MediaFileStatus.valueOf(row.value1().getLiteral()), (long) row.value2()));
    return counts;
  }

  // The generated enum shares its name with the domain enum it mirrors.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.server.jooq.generated.enums.MediaFileStatus toJooq(
      MediaFileStatus status) {
    return com.streamarr.server.jooq.generated.enums.MediaFileStatus.lookupLiteral(status.name());
  }

  @Override
  @Transactional
  public MediaFileStatus attachToEpisode(MediaFile file, Episode episode, String filenameTitle) {
    var current =
        dsl.select(EPISODE.LISTING, BASE_COLLECTABLE.TITLE)
            .from(BASE_COLLECTABLE)
            .join(EPISODE)
            .on(EPISODE.ID.eq(BASE_COLLECTABLE.ID))
            .where(EPISODE.ID.eq(episode.getId()))
            .forUpdate()
            .fetchSingle();
    var listing = EpisodeListing.valueOf(current.get(EPISODE.LISTING).name());
    if (listing == EpisodeListing.NOT_LISTED) {
      updateUnlistedTitle(episode, current.get(BASE_COLLECTABLE.TITLE), filenameTitle);
    }

    var status = listing.matchStatus();
    dsl.update(MEDIA_FILE)
        .set(MEDIA_FILE.MEDIA_ID, episode.getId())
        .set(MEDIA_FILE.STATUS, toJooq(status))
        .setNull(MEDIA_FILE.FAILURE_REASON)
        .where(MEDIA_FILE.ID.eq(file.getId()))
        .returningResult(MEDIA_FILE.ID)
        .fetchSingle();
    return status;
  }

  private void updateUnlistedTitle(Episode episode, String current, String filenameTitle) {
    var title = episode.preferredTitle(current, filenameTitle);
    if (title.equals(current)) {
      return;
    }

    dsl.update(BASE_COLLECTABLE)
        .set(BASE_COLLECTABLE.TITLE, title)
        .where(BASE_COLLECTABLE.ID.eq(episode.getId()))
        .execute();
  }

  @Override
  public List<Row<MediaFile>> unlistedEpisodeFilesBeyond(UUID libraryId, Seek seek) {
    var keyset =
        Keyset.<String>builder().sortValue(MEDIA_FILE.FILEPATH_URI).itemId(MEDIA_FILE.ID).build();
    var scope =
        MEDIA_FILE
            .LIBRARY_ID
            .eq(libraryId)
            .and(MEDIA_FILE.STATUS.eq(DSL.inline(toJooq(MediaFileStatus.EPISODE_NOT_LISTED))));
    var query = keyset.rowsBeyond(keyset.selectFrom(dsl, MEDIA_FILE), scope, seek);
    return JooqQueryHelper.nativeRows(entityManager, query, MediaFile.class, keyset);
  }
}
