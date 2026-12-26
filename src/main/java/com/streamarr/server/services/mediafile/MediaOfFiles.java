package com.streamarr.server.services.mediafile;

import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Names the movie or episode that a media file belongs to. */
@Component
@RequiredArgsConstructor
public class MediaOfFiles {

  private final MediaFileRepository mediaFileRepository;
  private final MovieRepository movieRepository;
  private final EpisodeRepository episodeRepository;

  /**
   * The movie or episode of each media file, without the files that are matched to none. One read
   * of the media files and one each of their movies and episodes, however many files.
   */
  public Map<UUID, BaseCollectable<?>> mediaByFileId(@NonNull Collection<UUID> mediaFileIds) {
    var mediaIdByMediaFileId =
        mediaFileRepository.findAllById(mediaFileIds).stream()
            .filter(file -> file.getMediaId() != null)
            .collect(Collectors.toMap(MediaFile::getId, MediaFile::getMediaId));
    var mediaIds = mediaIdByMediaFileId.values().stream().distinct().toList();
    Map<UUID, BaseCollectable<?>> mediaById = new HashMap<>();
    movieRepository.findAllById(mediaIds).forEach(movie -> mediaById.put(movie.getId(), movie));
    episodeRepository
        .findAllById(mediaIds)
        .forEach(episode -> mediaById.put(episode.getId(), episode));
    return mediaIdByMediaFileId.entrySet().stream()
        .filter(entry -> mediaById.containsKey(entry.getValue()))
        .collect(Collectors.toMap(Map.Entry::getKey, entry -> mediaById.get(entry.getValue())));
  }
}
