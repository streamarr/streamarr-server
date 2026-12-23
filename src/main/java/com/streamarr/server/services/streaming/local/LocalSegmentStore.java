package com.streamarr.server.services.streaming.local;

import com.google.common.io.MoreFiles;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.exceptions.InvalidSegmentPathException;
import com.streamarr.server.exceptions.UnsupportedSegmentFolderException;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.StoredSegment;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class LocalSegmentStore implements SegmentStore {

  private final Path baseDir;
  private final ConcurrentHashMap<StreamSessionRegistration, SessionFolder> sessionFolders =
      new ConcurrentHashMap<>();
  private final MutexFactory<Path> publicationLocks = new MutexFactory<>();

  // Each start of a stream session gets a folder of its own, so a file that an upload of an ended
  // start moves late lands where no reader looks.
  private record SessionFolder(StreamSessionRegistration registration, Path path) {

    private Path resolve(String segmentName) {
      var resolved = path.resolve(segmentName).normalize();
      if (!resolved.startsWith(path)) {
        throw new InvalidSegmentPathException(segmentName);
      }

      return resolved;
    }
  }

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
  public Optional<StoredSegment> openSegment(
      StreamSessionRegistration registration, String segmentName) {
    var folder = sessionFolders.get(registration);
    if (folder == null) {
      return Optional.empty();
    }

    try {
      var opened = OpenedSegmentFile.open(folder.resolve(segmentName));
      if (isCurrent(folder)) {
        return Optional.of(opened);
      }

      opened.close();
      return Optional.empty();
    } catch (NoSuchFileException _) {
      return Optional.empty();
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to open segment: " + segmentName, e);
    }
  }

  @Override
  public boolean segmentExists(StreamSessionRegistration registration, String segmentName) {
    var folder = sessionFolders.get(registration);
    return folder != null && Files.exists(folder.resolve(segmentName)) && isCurrent(folder);
  }

  // The disk can hold up a read or an upload while its stream session ends. Both therefore ask
  // again after they used the disk.
  private boolean isCurrent(SessionFolder folder) {
    return folder.equals(sessionFolders.get(folder.registration()));
  }

  // Only names the folder. An upload creates it outside the map, so that no deletion waits here for
  // an upload's disk.
  @Override
  public void startSession(StreamSessionRegistration registration) {
    sessionFolders.computeIfAbsent(registration, this::newFolder);
  }

  @Override
  public PreparedSegment prepareSegment(
      StreamSessionRegistration registration, String segmentName) {
    // A folder that the map does not hold is never current, so publishing into it is refused.
    var folder =
        Optional.ofNullable(sessionFolders.get(registration))
            .orElseGet(() -> newFolder(registration));
    try {
      Files.createDirectories(baseDir);
      return new LocalPreparedSegment(folder, segmentName, PreparedSegmentFile.create(baseDir));
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to prepare segment: " + segmentName, e);
    }
  }

  private SessionFolder newFolder(StreamSessionRegistration registration) {
    return new SessionFolder(registration, baseDir.resolve(UUID.randomUUID().toString()));
  }

  @RequiredArgsConstructor
  private final class LocalPreparedSegment implements PreparedSegment {

    private final SessionFolder folder;
    private final String segmentName;
    private final PreparedSegmentFile temporary;
    // The segment's path, if this upload moved its file there, and then the folders above it.
    private final Deque<Path> cleanupPaths = new ArrayDeque<>();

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
      if (!isCurrent(folder)) {
        return SegmentPublication.STREAM_SESSION_ENDED;
      }

      var segmentPath = folder.resolve(segmentName);
      try {
        createFoldersFor(segmentPath);
        var publication = publishOnce(segmentPath);
        if (isCurrent(folder)) {
          return publication;
        }

        if (temporary.hasMoved()) {
          cleanupPaths.push(segmentPath);
        }
      } catch (IOException e) {
        // The deletion can remove a folder that this upload is about to use.
        if (isCurrent(folder)) {
          throw new UncheckedIOException("Failed to store segment: " + segmentName, e);
        }
      }

      cleanUp();
      return SegmentPublication.STREAM_SESSION_ENDED;
    }

    // Each folder from the stream session's down to the segment's is created one level at a time:
    // a soft link that replaced one of them is refused instead of written through.
    private void createFoldersFor(Path segmentPath) throws IOException {
      var created = baseDir;
      for (var name : baseDir.relativize(segmentPath.getParent())) {
        created = created.resolve(name);
        createOrReuseFolder(created);
        cleanupPaths.push(created);
      }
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

    // Never deletes recursively: a file under another name stays, as after a deletion that could
    // not remove it.
    private void cleanUp() {
      try {
        while (!cleanupPaths.isEmpty()) {
          Files.deleteIfExists(cleanupPaths.pop());
        }
      } catch (DirectoryNotEmptyException _) {
        // Another late upload or the deletion still has an entry there, and removes the folder.
      } catch (IOException e) {
        warnThatAFolderStays(folder, e);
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
  public void deleteSession(StreamSessionRegistration registration) {
    var folder = sessionFolders.remove(registration);
    if (folder == null) {
      return;
    }

    if (Files.exists(folder.path())) {
      deleteRecursively(folder);
    }
  }

  public void shutdown() {
    sessionFolders.keySet().forEach(this::deleteSession);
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

  private static void deleteRecursively(SessionFolder folder) {
    try {
      // Deletes a soft link itself, never what it points to.
      MoreFiles.deleteRecursively(folder.path());
    } catch (IOException e) {
      if (!isDeletedOnceEmpty(folder.path())) {
        warnThatAFolderStays(folder, e);
      }
    }
  }

  // MoreFiles keeps a folder when a late upload removes an entry of it first.
  private static boolean isDeletedOnceEmpty(Path folder) {
    try {
      Files.deleteIfExists(folder);
      return true;
    } catch (IOException _) {
      return false;
    }
  }

  // The folder's name does not tell which stream session it belonged to.
  private static void warnThatAFolderStays(SessionFolder folder, IOException failure) {
    log.warn(
        "Failed to delete the folder {} of the ended stream session {}",
        folder.path(),
        folder.registration(),
        failure);
  }
}
