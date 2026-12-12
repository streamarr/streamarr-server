package com.streamarr.server.services.streaming.local;

import com.google.common.io.MoreFiles;
import com.streamarr.server.exceptions.InvalidSegmentPathException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.exceptions.UnsupportedSegmentFolderException;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.StoredSegment;
import com.streamarr.server.services.streaming.playlist.SegmentNames;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class LocalSegmentStore implements SegmentStore {

  private final Path baseDir;
  private final ConcurrentHashMap<UUID, Path> sessionDirs = new ConcurrentHashMap<>();
  private final MutexFactory<Path> publicationLocks = new MutexFactory<>();

  public LocalSegmentStore(Path baseDir) {
    if (!deletesWithoutFollowingSoftLinks(baseDir)) {
      throw new UnsupportedSegmentFolderException(baseDir);
    }

    this.baseDir = baseDir;
  }

  // MoreFiles.deleteRecursively deletes nothing on a file system without secure directory streams.
  private static boolean deletesWithoutFollowingSoftLinks(Path segmentFolder) {
    try (var entries = Files.newDirectoryStream(Files.createDirectories(segmentFolder))) {
      return entries instanceof SecureDirectoryStream;
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to open segment folder: " + segmentFolder, e);
    }
  }

  @Override
  public Optional<StoredSegment> openSegment(UUID sessionId, String segmentName) {
    var segmentPath = findSegmentPath(sessionId, segmentName);
    if (segmentPath.isEmpty()) {
      return Optional.empty();
    }

    try {
      return Optional.of(OpenedSegmentFile.open(segmentPath.get()));
    } catch (NoSuchFileException _) {
      return Optional.empty();
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to open segment: " + segmentName, e);
    }
  }

  @Override
  public boolean segmentExists(UUID sessionId, String segmentName) {
    return findSegmentPath(sessionId, segmentName).filter(Files::exists).isPresent();
  }

  @Override
  public PreparedSegment prepareSegment(UUID sessionId, String segmentName) {
    try {
      Files.createDirectories(baseDir);
      var temporary = PreparedSegmentFile.create(baseDir);
      return new LocalPreparedSegment(sessionId, segmentName, temporary);
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to prepare segment: " + segmentName, e);
    }
  }

  private final class LocalPreparedSegment implements PreparedSegment {

    private final UUID sessionId;
    private final String segmentName;
    private final PreparedSegmentFile temporary;

    private LocalPreparedSegment(
        UUID sessionId, String segmentName, PreparedSegmentFile temporary) {
      this.sessionId = sessionId;
      this.segmentName = segmentName;
      this.temporary = temporary;
    }

    @Override
    public void append(ByteBuffer bytes) {
      try {
        temporary.append(bytes);
      } catch (IOException e) {
        throw new UncheckedIOException("Failed to write segment upload: " + segmentName, e);
      }
    }

    @Override
    public SegmentPublication publish() {
      var sessionDir = getOutputDirectory();
      var segmentPath = resolveSegmentPath();
      try {
        createFoldersFrom(sessionDir, segmentPath.getParent());
        return publishOnce(segmentPath);
      } catch (IOException e) {
        throw new UncheckedIOException("Failed to store segment: " + segmentName, e);
      }
    }

    // A rendition's segment sits two folders below the session directory, so each folder down
    // to the segment's parent is created one level at a time: a soft link that replaced one of
    // them is refused instead of written through.
    private static void createFoldersFrom(Path sessionDir, Path parent) throws IOException {
      var folder = sessionDir;
      for (var name : sessionDir.relativize(parent)) {
        folder = folder.resolve(name);
        createOrReuseFolder(folder);
      }
    }

    private Path getOutputDirectory() {
      var sessionDir = sessionDirs.computeIfAbsent(sessionId, _ -> createSessionDirectory());

      try {
        // A soft link can take this folder's place after the store created it. A variant folder
        // created through that soft link would sit outside the segment folder.
        requireFolder(sessionDir);
        return sessionDir;
      } catch (IOException e) {
        throw new UncheckedIOException("Failed to reuse session directory", e);
      }
    }

    private Path createSessionDirectory() {
      var dir = baseDir.resolve(sessionId.toString());

      try {
        createOrReuseFolder(dir);
        return dir;
      } catch (IOException e) {
        throw new UncheckedIOException("Failed to create session directory", e);
      }
    }

    private Path resolveSegmentPath() {
      return findSegmentPath(sessionId, segmentName)
          .orElseThrow(
              () -> new TranscodeException("No output directory for session: " + sessionId));
    }

    private SegmentPublication publishOnce(Path segmentPath) throws IOException {
      // Only this store writes a session's directory, so serializing publications per path makes
      // the first one create-if-absent on any volume that can rename.
      var lock = publicationLocks.getMutex(segmentPath);
      lock.lock();
      try {
        return publishInitializationOrMediaSegment(segmentPath);
      } finally {
        lock.unlock();
      }
    }

    private SegmentPublication publishInitializationOrMediaSegment(Path segmentPath)
        throws IOException {
      if (SegmentNames.isInitSegment(segmentName)) {
        return temporary.publishUnlessStored(segmentPath);
      }

      temporary.publishWhenNothingIsStored(segmentPath);
      return SegmentPublication.PUBLISHED;
    }

    @Override
    public void close() {
      try {
        temporary.close();
      } catch (IOException e) {
        throw new UncheckedIOException("Failed to clean up segment upload: " + segmentName, e);
      }
    }
  }

  @Override
  public void deleteSession(UUID sessionId) {
    var dir = sessionDirs.remove(sessionId);
    if (dir != null && Files.exists(dir)) {
      deleteDirectoryRecursively(dir);
    }
  }

  public void shutdown() {
    sessionDirs.forEach(
        (id, dir) -> {
          if (Files.exists(dir)) {
            deleteDirectoryRecursively(dir);
          }
        });
    sessionDirs.clear();
  }

  /**
   * Empty until the session's first published segment creates the directory — in remote mode that's
   * the worker's first upload, so absence is a normal pre-startup state, not an error.
   */
  private Optional<Path> findSegmentPath(UUID sessionId, String segmentName) {
    var dir = sessionDirs.get(sessionId);
    if (dir == null) {
      return Optional.empty();
    }

    var resolved = dir.resolve(segmentName).normalize();
    if (!resolved.startsWith(dir)) {
      throw new InvalidSegmentPathException(segmentName);
    }

    return Optional.of(resolved);
  }

  // Files.createDirectories accepts a soft link to a folder in the folder's place, and the store
  // would then write through that soft link.
  private static void createOrReuseFolder(Path folder) throws IOException {
    try {
      Files.createDirectory(folder);
    } catch (FileAlreadyExistsException _) {
      requireFolder(folder);
    }
  }

  private static void requireFolder(Path path) throws IOException {
    var attributes =
        Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (!attributes.isDirectory()) {
      throw new NotDirectoryException(path.toString());
    }
  }

  private void deleteDirectoryRecursively(Path dir) {
    try {
      // Deletes a soft link itself, never what it points to.
      MoreFiles.deleteRecursively(dir);
    } catch (IOException e) {
      log.warn("Failed to clean up session directory: {}", dir, e);
    }
  }
}
