package com.streamarr.server.fakes;

import com.streamarr.server.domain.media.MatchingFailure;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.pagination.SortValue;
import com.streamarr.server.repositories.media.MediaFileRepository;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

public class FakeMediaFileRepository extends FakeJpaRepository<MediaFile>
    implements MediaFileRepository {

  private RuntimeException nextMatchingFailureWriteFailure;
  private RuntimeException nextFindAllByIdFailure;
  private int findAllByIdReads;

  public void failNextMatchingFailureWriteWith(RuntimeException failure) {
    this.nextMatchingFailureWriteFailure = failure;
  }

  public void failNextFindAllByIdWith(RuntimeException failure) {
    this.nextFindAllByIdFailure = failure;
  }

  public int findAllByIdReads() {
    return findAllByIdReads;
  }

  @Override
  public List<MediaFile> findAllById(Iterable<UUID> ids) {
    findAllByIdReads++;
    if (nextFindAllByIdFailure != null) {
      var readFailure = nextFindAllByIdFailure;
      nextFindAllByIdFailure = null;
      throw readFailure;
    }

    return super.findAllById(ids);
  }

  @Override
  public synchronized void insertIfAbsent(MediaFile mediaFile) {
    if (findFirstByFilepathUri(mediaFile.getFilepathUri()).isEmpty()) {
      save(mediaFile);
    }
  }

  @Override
  public void updateFilename(UUID mediaFileId, String filename) {
    findById(mediaFileId).ifPresent(file -> file.setFilename(filename));
  }

  @Override
  public Optional<MediaFile> findFirstByFilepathUri(String filepathUri) {
    return database.values().stream()
        .filter(file -> filepathUri.equals(file.getFilepathUri()))
        .findFirst();
  }

  @Override
  public List<MediaFile> findByMediaId(UUID mediaId) {
    return database.values().stream().filter(file -> mediaId.equals(file.getMediaId())).toList();
  }

  @Override
  public List<MediaFile> findByLibraryId(UUID libraryId) {
    return database.values().stream()
        .filter(file -> libraryId.equals(file.getLibraryId()))
        .toList();
  }

  @Override
  public boolean existsByLibraryId(UUID libraryId) {
    return database.values().stream().anyMatch(file -> libraryId.equals(file.getLibraryId()));
  }

  @Override
  public List<MediaFile> findByMediaIdIn(Collection<UUID> mediaIds) {
    return database.values().stream().filter(file -> mediaIds.contains(file.getMediaId())).toList();
  }

  @Override
  public List<UUID> findMediaFileIdsByMediaIds(Collection<UUID> mediaIds) {
    return database.values().stream()
        .filter(file -> mediaIds.contains(file.getMediaId()))
        .map(MediaFile::getId)
        .toList();
  }

  @Override
  public Optional<UUID> findMediaIdByMediaFileId(UUID mediaFileId) {
    return findById(mediaFileId).map(MediaFile::getMediaId);
  }

  @Override
  public Set<UUID> findDistinctMediaIdsByMediaIdIn(Collection<UUID> mediaIds) {
    return database.values().stream()
        .map(MediaFile::getMediaId)
        .filter(Objects::nonNull)
        .filter(mediaIds::contains)
        .collect(Collectors.toSet());
  }

  @Override
  public boolean tryMarkMatchingFailed(UUID mediaFileId, MatchingFailure failure) {
    if (nextMatchingFailureWriteFailure != null) {
      var writeFailure = nextMatchingFailureWriteFailure;
      nextMatchingFailureWriteFailure = null;
      throw writeFailure;
    }

    var mediaFile = database.get(mediaFileId);
    if (mediaFile == null
        || mediaFile.getStatus() == MediaFileStatus.MATCHED
        || mediaFile.getStatus() == MediaFileStatus.EPISODE_NOT_LISTED) {
      return false;
    }

    mediaFile.setStatus(failure.status());
    mediaFile.setFailureReason(failure.reason());
    return true;
  }

  @Override
  public Map<MediaFileStatus, Long> countStatuses(Collection<UUID> mediaFileIds) {
    var counts = new EnumMap<MediaFileStatus, Long>(MediaFileStatus.class);
    mediaFileIds.stream()
        .map(database::get)
        .filter(Objects::nonNull)
        .forEach(mediaFile -> counts.merge(mediaFile.getStatus(), 1L, Long::sum));
    return counts;
  }

  @Override
  public void lockItemsForFileRemoval(Collection<UUID> itemIds) {
    // ArrivalTransactionsIT proves the removal lock against PostgreSQL.
  }

  @Override
  public List<MediaFile> lockUnmovedFiles(Collection<MediaFile> files) {
    // ArrivalTransactionsIT proves the file lock against PostgreSQL.
    return files.stream().filter(file -> database.containsKey(file.getId())).toList();
  }

  @Override
  public List<Row<MediaFile>> unlistedEpisodeFilesBeyond(UUID libraryId, Seek seek) {
    var rows =
        findByLibraryId(libraryId).stream()
            .filter(file -> file.getStatus() == MediaFileStatus.EPISODE_NOT_LISTED)
            .map(file ->
                new Row<>(
                    file, new Position(new SortValue.OfText(file.getFilepathUri()), file.getId())))
            .toList();
    return InMemoryKeyset.rowsBeyond(rows, seek);
  }
}
