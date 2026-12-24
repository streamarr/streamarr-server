package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.media.MatchingFailure;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface MediaFileRepositoryCustom {

  /** Stores the media file unless a media file with its path is already stored. */
  void insertIfAbsent(MediaFile mediaFile);

  /** Stores the file's new name and leaves every other column as another writer stored it. */
  void updateFilename(UUID mediaFileId, String filename);

  List<UUID> findMediaFileIdsByMediaIds(Collection<UUID> mediaIds);

  Optional<UUID> findMediaIdByMediaFileId(UUID mediaFileId);

  Set<UUID> findDistinctMediaIdsByMediaIdIn(Collection<UUID> mediaIds);

  /**
   * Stores a failure unless another task already attached the file to a playable item. Returns
   * {@code false} without writing for a missing file or a completed attachment.
   */
  boolean tryMarkMatchingFailed(UUID mediaFileId, MatchingFailure failure);

  /** Counts the listed media files that still exist by their matching status. */
  Map<MediaFileStatus, Long> countStatuses(Collection<UUID> mediaFileIds);

  /** Serializes last-file removal with version attachment in the caller's transaction. */
  void lockItemsForFileRemoval(Collection<UUID> itemIds);

  /**
   * Locks the files in the caller's transaction and returns those that still belong to the item
   * they had when they were read. Lock the items first, as an attachment does.
   */
  List<MediaFile> lockUnmovedFiles(Collection<MediaFile> files);

  List<Row<MediaFile>> unlistedEpisodeFilesBeyond(UUID libraryId, Seek seek);
}
