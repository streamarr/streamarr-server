package com.streamarr.server.services.library;

import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.services.artwork.ArtworkRun;
import com.streamarr.server.services.filepath.FilepathCodec;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A library whose media files are being matched, with the runs that collect the primary artwork and
 * probes of those files.
 */
@Builder(toBuilder = true)
public record FileDiscovery(
    @NonNull Library library,
    @NonNull ArtworkRun artworkRun,
    @NonNull ProbeRun probeRun,
    @NonNull SeriesFolderEvidence seriesFolders,
    @NonNull EpisodeListingCheck listings)
    implements AutoCloseable {

  private static final Set<String> SUPPLEMENTAL_FOLDERS =
      Set.of("sample", "samples", "trailers", "featurettes", "behind the scenes", "deleted scenes");

  Optional<String> libraryFolderName() {
    var uri = library.getFilepathUri();
    return FilepathCodec.decode(uri).getNameCount() == 0
        ? Optional.empty()
        : Optional.of(FilepathCodec.filenameOf(uri));
  }

  /** Folder names from the first folder inside this library to the file's parent. */
  List<String> foldersOf(MediaFile mediaFile) {
    var file = FilepathCodec.decode(mediaFile.getFilepathUri());
    var root = FilepathCodec.decode(file.getFileSystem(), library.getFilepathUri()).normalize();
    var depth = file.getNameCount() - root.getNameCount();
    if (depth <= 1 || !file.startsWith(root) || !file.equals(file.normalize())) {
      return List.of();
    }

    // Let the file system compare roots, but read names from the URI to preserve UTF-8.
    var names = FilepathCodec.namesOf(mediaFile.getFilepathUri());
    return names.subList(names.size() - depth, names.size() - 1);
  }

  boolean hasSupplementalFolder(List<String> folders) {
    var nested = folders.stream().skip(1).map(name -> name.toLowerCase(Locale.ROOT)).toList();
    return nested.stream().anyMatch(SUPPLEMENTAL_FOLDERS::contains)
        || (library.getType() == MediaType.MOVIE && nested.contains("extras"))
        || Collections.indexOfSubList(nested, List.of("bdmv", "stream")) >= 0;
  }

  @FunctionalInterface
  public interface EpisodeListingCheck {
    EpisodeListingCheck NONE = (_, _) -> {};

    void check(FileDiscovery discovery, UUID episodeId);
  }

  void checkEpisodeListing(UUID episodeId) {
    listings.check(this, episodeId);
  }

  /** Declares that the discovery requests no more primary artwork. */
  @Override
  public void close() {
    artworkRun.close();
  }
}
