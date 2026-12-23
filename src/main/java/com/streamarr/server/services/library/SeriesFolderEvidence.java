package com.streamarr.server.services.library;

import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.validation.IgnoredFileValidator;
import com.streamarr.server.services.validation.VideoExtensionValidator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import lombok.RequiredArgsConstructor;
import org.apache.commons.io.FilenameUtils;

/** A scan shares one decision per season folder. Each watcher event sees a fresh listing. */
@RequiredArgsConstructor
final class SeriesFolderEvidence {

  private final IgnoredFileValidator ignoredFiles;
  private final VideoExtensionValidator videoExtensions;
  private final ConcurrentHashMap<Path, Boolean> confirmed = new ConcurrentHashMap<>();

  boolean hasNamedEpisode(String filepathUri, Predicate<String> confirmsTitle) {
    var folder = FilepathCodec.decode(filepathUri).getParent();
    return confirmed.computeIfAbsent(folder, path -> containsEpisode(path, confirmsTitle));
  }

  private boolean containsEpisode(Path folder, Predicate<String> confirmsTitle) {
    try (var entries = Files.list(folder)) {
      return entries.anyMatch(path -> confirmsSeries(path, confirmsTitle));
    } catch (IOException | UncheckedIOException | SecurityException _) {
      return false;
    }
  }

  private boolean confirmsSeries(Path path, Predicate<String> confirmsTitle) {
    if (ignoredFiles.shouldIgnore(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
      return false;
    }

    try {
      var filename = FilepathCodec.filenameOf(FilepathCodec.encode(path));
      return videoExtensions.validate(FilenameUtils.getExtension(filename))
          && confirmsTitle.test(filename);
    } catch (DateTimeException | IllegalArgumentException _) {
      // An invalid date or undecodable name belongs to the other file's discovery.
      return false;
    }
  }
}
