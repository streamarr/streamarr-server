package com.streamarr.server.services.streaming.directplay;

import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.properties.RemoteTranscodeProperties;
import com.streamarr.server.services.filepath.FilepathNameNormalizer;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class DirectPlaySourceService {

  private final RemoteTranscodeProperties remoteSource;
  private final DirectPlayMetrics metrics;
  private final ProducerLifecycleService producerLifecycle;

  /**
   * Opens the source file of a direct-play session that a player's request accessed, which ends its
   * suspension. The file opens below the media root one name at a time, never through a soft link;
   * empty when that fails.
   */
  public Optional<DirectPlaySource> open(@NonNull StreamSession session) {
    var container = session.getSourceContainer();
    if (container.isEmpty()) {
      return Optional.empty();
    }

    try {
      var source = openBelowMediaRoot(session.getSourcePath(), container.get());
      source.ifPresent(_ -> producerLifecycle.resumeDirectPlay(session.getRegistration()));
      return source;
    } catch (IOException _) {
      return Optional.empty();
    }
  }

  // The media root is configuration, so its own path may pass through links. Below it, each
  // folder opens relative to the folder before it, so no name is looked up twice and a name that
  // changes after its check cannot redirect the open.
  private Optional<DirectPlaySource> openBelowMediaRoot(Path sourcePath, SourceContainer container)
      throws IOException {
    var mediaRoot =
        FilepathNameNormalizer.normalizeToFileSystemNames(Path.of(remoteSource.sourceRoot()));
    var path = sourcePath.toAbsolutePath().normalize();
    if (!path.startsWith(mediaRoot) || path.equals(mediaRoot)) {
      return Optional.empty();
    }

    try (var root = Files.newDirectoryStream(mediaRoot)) {
      if (!(root instanceof SecureDirectoryStream<Path> secureRoot)) {
        return Optional.empty();
      }

      return openBelow(secureRoot, mediaRoot.relativize(path), container);
    }
  }

  private Optional<DirectPlaySource> openBelow(
      SecureDirectoryStream<Path> folder, Path relativePath, SourceContainer container)
      throws IOException {
    var name = relativePath.getName(0);
    if (relativePath.getNameCount() == 1) {
      return openFile(folder, name, container);
    }

    // JDK 25 leaks a descriptor when it opens a name that is not a folder as a folder, and a FIFO
    // would block the open, so only a name that is a folder opens as one.
    if (!attributesOf(folder, name).isDirectory()) {
      return Optional.empty();
    }

    try (var next = folder.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
      return openBelow(next, relativePath.subpath(1, relativePath.getNameCount()), container);
    }
  }

  private Optional<DirectPlaySource> openFile(
      SecureDirectoryStream<Path> folder, Path name, SourceContainer container) throws IOException {
    if (!attributesOf(folder, name).isRegularFile()) {
      return Optional.empty();
    }

    var file =
        folder.newByteChannel(name, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
    try {
      return Optional.of(new DirectPlaySource(file, container, metrics));
    } catch (IOException exception) {
      file.close();
      throw exception;
    }
  }

  private static BasicFileAttributes attributesOf(SecureDirectoryStream<Path> folder, Path name)
      throws IOException {
    return folder
        .getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
        .readAttributes();
  }
}
