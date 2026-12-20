package com.streamarr.server.services.library;

import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.services.artwork.ArtworkRun;
import com.streamarr.server.services.filepath.FilepathCodec;
import java.util.List;
import lombok.NonNull;

/**
 * A library whose media files are being matched, with the runs that collect the primary artwork and
 * probes of those files.
 */
public record FileDiscovery(
    @NonNull Library library, @NonNull ArtworkRun artworkRun, @NonNull ProbeRun probeRun)
    implements AutoCloseable {

  /** Folder names from the first folder inside this library to the file's parent. */
  List<String> foldersOf(MediaFile mediaFile) {
    var file = FilepathCodec.decode(mediaFile.getFilepathUri());
    var root = FilepathCodec.decode(file.getFileSystem(), library.getFilepathUri()).normalize();
    var depth = file.getNameCount() - root.getNameCount();
    if (depth <= 1 || !file.startsWith(root) || !file.equals(file.normalize())) {
      return List.of();
    }

    // Let the file system compare roots, but read names from the URI to preserve UTF-8.
    var names = List.of(FilepathCodec.pathOf(mediaFile.getFilepathUri()).split("/+"));
    return names.subList(names.size() - depth, names.size() - 1);
  }

  /** Declares that the discovery requests no more primary artwork. */
  @Override
  public void close() {
    artworkRun.close();
  }
}
