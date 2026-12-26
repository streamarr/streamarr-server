package com.streamarr.server.fakes;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessMode;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.nio.file.spi.FileSystemProvider;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.Builder;

/**
 * Throws the configured exception after each directory stream returns one entry, because Jimfs
 * cannot simulate permission errors, and runs a hook before each access check, open by path, new
 * entry or delete.
 */
public class ThrowingFileSystemWrapper extends FileSystem {

  private final FileSystem delegate;
  private final ThrowingFileSystemProvider throwingProvider;
  private final Supplier<RuntimeException> exceptionSupplier;
  private final int entriesBeforeFailure;
  private final Function<Path, Optional<IOException>> laterAttributeReadFailure;
  private final Set<Path> pathsWithReadAttributes = ConcurrentHashMap.newKeySet();
  private final Hooks hooks;

  public ThrowingFileSystemWrapper(FileSystem delegate) {
    this(
        delegate,
        () ->
            new UncheckedIOException(
                new IOException("Simulated permission denied during directory traversal")));
  }

  public ThrowingFileSystemWrapper(
      FileSystem delegate, Supplier<RuntimeException> exceptionSupplier) {
    this(delegate, exceptionSupplier, 1);
  }

  /** Returns a wrapper whose directory streams fail before they return any entry. */
  public static ThrowingFileSystemWrapper failingBeforeTheFirstEntry(
      FileSystem delegate, Supplier<RuntimeException> exceptionSupplier) {
    return new ThrowingFileSystemWrapper(delegate, exceptionSupplier, 0);
  }

  /**
   * Returns a wrapper that lists every entry and gives the attributes of each entry named {@code
   * fileName} to their first read only. Every later read of them fails with {@code failure}, as
   * when the entry changes after a walk lists it.
   */
  public static ThrowingFileSystemWrapper failingLaterAttributeReadsOf(
      FileSystem delegate, String fileName, Supplier<IOException> failure) {
    return new ThrowingFileSystemWrapper(
        delegate,
        () -> new IllegalStateException("The directory streams of this wrapper never fail"),
        Integer.MAX_VALUE,
        path ->
            Optional.of(path)
                .map(Path::getFileName)
                .filter(name -> name.toString().equals(fileName))
                .map(_ -> failure.get()));
  }

  /**
   * Returns a wrapper that never fails and runs {@code beforeAccessCheck} with each path before it
   * checks the path's access, as {@link java.nio.file.Files#exists} does.
   */
  public static ThrowingFileSystemWrapper runningBeforeEachAccessCheck(
      FileSystem delegate, Consumer<Path> beforeAccessCheck) {
    return withHooks(delegate, Hooks.builder().beforeAccessCheck(beforeAccessCheck).build());
  }

  /**
   * Returns a wrapper that never fails and runs {@code beforeFileOpens} with each path before a
   * file opens by that path, as {@link java.nio.file.Files#newByteChannel} and {@link
   * FileChannel#open} do. A file that opens through a secure directory stream runs no hook.
   */
  public static ThrowingFileSystemWrapper runningBeforeEachFileOpens(
      FileSystem delegate, Consumer<Path> beforeFileOpens) {
    return withHooks(delegate, Hooks.builder().beforeFileOpens(beforeFileOpens).build());
  }

  /** Returns a wrapper that never fails by itself and runs the hooks. */
  public static ThrowingFileSystemWrapper withHooks(FileSystem delegate, Hooks hooks) {
    return new ThrowingFileSystemWrapper(delegate, hooks);
  }

  private ThrowingFileSystemWrapper(FileSystem delegate, Hooks hooks) {
    this(
        delegate,
        () -> new IllegalStateException("The directory streams of this wrapper never fail"),
        Integer.MAX_VALUE,
        _ -> Optional.empty(),
        hooks);
  }

  private ThrowingFileSystemWrapper(
      FileSystem delegate, Supplier<RuntimeException> exceptionSupplier, int entriesBeforeFailure) {
    this(delegate, exceptionSupplier, entriesBeforeFailure, _ -> Optional.empty());
  }

  private ThrowingFileSystemWrapper(
      FileSystem delegate,
      Supplier<RuntimeException> exceptionSupplier,
      int entriesBeforeFailure,
      Function<Path, Optional<IOException>> laterAttributeReadFailure) {
    this(
        delegate,
        exceptionSupplier,
        entriesBeforeFailure,
        laterAttributeReadFailure,
        Hooks.builder().build());
  }

  private ThrowingFileSystemWrapper(
      FileSystem delegate,
      Supplier<RuntimeException> exceptionSupplier,
      int entriesBeforeFailure,
      Function<Path, Optional<IOException>> laterAttributeReadFailure,
      Hooks hooks) {
    this.delegate = delegate;
    this.exceptionSupplier = exceptionSupplier;
    this.entriesBeforeFailure = entriesBeforeFailure;
    this.laterAttributeReadFailure = laterAttributeReadFailure;
    this.hooks = hooks;
    this.throwingProvider = new ThrowingFileSystemProvider(delegate.provider(), this);
  }

  /** What runs around the file system's operations. A hook that is not set does nothing. */
  @Builder
  public static final class Hooks {

    @Builder.Default private final Consumer<Path> beforeAccessCheck = _ -> {};
    @Builder.Default private final Consumer<Path> beforeFileOpens = _ -> {};

    /** Gets each file that {@link FileChannel#open} opened. */
    @Builder.Default private final Consumer<FileChannel> afterFileOpens = _ -> {};

    /** Runs before a folder is created or a file moves to the path. */
    @Builder.Default private final Consumer<Path> beforeNewEntry = _ -> {};

    /** Runs after a file moved to the path. */
    @Builder.Default private final Consumer<Path> afterMove = _ -> {};

    /** Runs before a secure directory stream opens a folder that it lists. */
    @Builder.Default private final Consumer<Path> beforeListedFolderOpens = _ -> {};

    /** Runs before each delete, by path or through a secure directory stream. */
    @Builder.Default private final BeforeDelete beforeDelete = _ -> {};
  }

  /** The delete fails with what the hook throws. */
  @FunctionalInterface
  public interface BeforeDelete {

    void accept(Path path) throws IOException;
  }

  private void throwIfALaterAttributeReadFails(Path path) throws IOException {
    if (pathsWithReadAttributes.add(path)) {
      return;
    }

    var failure = laterAttributeReadFailure.apply(path);
    if (failure.isPresent()) {
      throw failure.get();
    }
  }

  @Override
  public FileSystemProvider provider() {
    return throwingProvider;
  }

  @Override
  public void close() throws IOException {
    delegate.close();
  }

  @Override
  public boolean isOpen() {
    return delegate.isOpen();
  }

  @Override
  public boolean isReadOnly() {
    return delegate.isReadOnly();
  }

  @Override
  public String getSeparator() {
    return delegate.getSeparator();
  }

  @Override
  public Iterable<Path> getRootDirectories() {
    return delegate.getRootDirectories();
  }

  @Override
  public Iterable<FileStore> getFileStores() {
    return delegate.getFileStores();
  }

  @Override
  public Set<String> supportedFileAttributeViews() {
    return delegate.supportedFileAttributeViews();
  }

  @Override
  public Path getPath(String first, String... more) {
    return new WrappedPath(delegate.getPath(first, more), this);
  }

  @Override
  public PathMatcher getPathMatcher(String syntaxAndPattern) {
    return delegate.getPathMatcher(syntaxAndPattern);
  }

  @Override
  public UserPrincipalLookupService getUserPrincipalLookupService() {
    return delegate.getUserPrincipalLookupService();
  }

  @Override
  public WatchService newWatchService() throws IOException {
    return delegate.newWatchService();
  }

  private static class WrappedPath implements Path {

    private final Path delegate;
    private final ThrowingFileSystemWrapper fileSystem;

    WrappedPath(Path delegate, ThrowingFileSystemWrapper fileSystem) {
      this.delegate = delegate;
      this.fileSystem = fileSystem;
    }

    Path unwrap() {
      return delegate;
    }

    @Override
    public FileSystem getFileSystem() {
      return fileSystem;
    }

    @Override
    public boolean isAbsolute() {
      return delegate.isAbsolute();
    }

    @Override
    public Path getRoot() {
      var root = delegate.getRoot();
      return root != null ? new WrappedPath(root, fileSystem) : null;
    }

    @Override
    public Path getFileName() {
      var fileName = delegate.getFileName();
      return fileName != null ? new WrappedPath(fileName, fileSystem) : null;
    }

    @Override
    public Path getParent() {
      var parent = delegate.getParent();
      return parent != null ? new WrappedPath(parent, fileSystem) : null;
    }

    @Override
    public int getNameCount() {
      return delegate.getNameCount();
    }

    @Override
    public Path getName(int index) {
      return new WrappedPath(delegate.getName(index), fileSystem);
    }

    @Override
    public Path subpath(int beginIndex, int endIndex) {
      return new WrappedPath(delegate.subpath(beginIndex, endIndex), fileSystem);
    }

    @Override
    public boolean startsWith(Path other) {
      return delegate.startsWith(unwrapIfWrapped(other));
    }

    @Override
    public boolean endsWith(Path other) {
      return delegate.endsWith(unwrapIfWrapped(other));
    }

    @Override
    public Path normalize() {
      return new WrappedPath(delegate.normalize(), fileSystem);
    }

    @Override
    public Path resolve(Path other) {
      return new WrappedPath(delegate.resolve(unwrapIfWrapped(other)), fileSystem);
    }

    @Override
    public Path relativize(Path other) {
      return new WrappedPath(delegate.relativize(unwrapIfWrapped(other)), fileSystem);
    }

    @Override
    public URI toUri() {
      return delegate.toUri();
    }

    @Override
    public Path toAbsolutePath() {
      return new WrappedPath(delegate.toAbsolutePath(), fileSystem);
    }

    @Override
    public Path toRealPath(LinkOption... options) throws IOException {
      return new WrappedPath(delegate.toRealPath(options), fileSystem);
    }

    @Override
    public File toFile() {
      return delegate.toFile();
    }

    @Override
    public WatchKey register(
        WatchService watcher, WatchEvent.Kind<?>[] events, WatchEvent.Modifier... modifiers)
        throws IOException {
      return delegate.register(watcher, events, modifiers);
    }

    @Override
    public int compareTo(Path other) {
      return delegate.compareTo(unwrapIfWrapped(other));
    }

    @Override
    public String toString() {
      return delegate.toString();
    }

    @Override
    public boolean equals(Object obj) {
      if (obj instanceof WrappedPath wp) {
        return delegate.equals(wp.delegate);
      }
      return delegate.equals(obj);
    }

    @Override
    public int hashCode() {
      return delegate.hashCode();
    }

    private static Path unwrapIfWrapped(Path path) {
      return path instanceof WrappedPath wp ? wp.delegate : path;
    }
  }

  private static class ThrowingFileSystemProvider extends FileSystemProvider {

    private final FileSystemProvider delegate;
    private final ThrowingFileSystemWrapper fileSystem;

    ThrowingFileSystemProvider(FileSystemProvider delegate, ThrowingFileSystemWrapper fileSystem) {
      this.delegate = delegate;
      this.fileSystem = fileSystem;
    }

    private static Path unwrap(Path path) {
      return path instanceof WrappedPath wp ? wp.unwrap() : path;
    }

    @Override
    public DirectoryStream<Path> newDirectoryStream(
        Path dir, DirectoryStream.Filter<? super Path> filter) throws IOException {
      var delegateStream = delegate.newDirectoryStream(unwrap(dir), filter);
      if (delegateStream instanceof SecureDirectoryStream<Path> secureStream) {
        return new ThrowingSecureDirectoryStream(secureStream, unwrap(dir), fileSystem);
      }

      return new ThrowingDirectoryStream(delegateStream, fileSystem);
    }

    @Override
    public String getScheme() {
      return delegate.getScheme();
    }

    @Override
    public FileSystem newFileSystem(URI uri, Map<String, ?> env) throws IOException {
      return delegate.newFileSystem(uri, env);
    }

    @Override
    public FileSystem getFileSystem(URI uri) {
      return fileSystem;
    }

    @Override
    public Path getPath(URI uri) {
      return new WrappedPath(delegate.getPath(uri), fileSystem);
    }

    @Override
    public SeekableByteChannel newByteChannel(
        Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs)
        throws IOException {
      fileSystem.hooks.beforeFileOpens.accept(unwrap(path));
      return delegate.newByteChannel(unwrap(path), options, attrs);
    }

    @Override
    public FileChannel newFileChannel(
        Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs)
        throws IOException {
      fileSystem.hooks.beforeFileOpens.accept(unwrap(path));
      var opened = delegate.newFileChannel(unwrap(path), options, attrs);
      fileSystem.hooks.afterFileOpens.accept(opened);
      return opened;
    }

    @Override
    public void createDirectory(Path dir, FileAttribute<?>... attrs) throws IOException {
      fileSystem.hooks.beforeNewEntry.accept(unwrap(dir));
      delegate.createDirectory(unwrap(dir), attrs);
    }

    @Override
    public void delete(Path path) throws IOException {
      fileSystem.hooks.beforeDelete.accept(unwrap(path));
      delegate.delete(unwrap(path));
    }

    @Override
    public void copy(Path source, Path target, CopyOption... options) throws IOException {
      delegate.copy(unwrap(source), unwrap(target), options);
    }

    @Override
    public void move(Path source, Path target, CopyOption... options) throws IOException {
      fileSystem.hooks.beforeNewEntry.accept(unwrap(target));
      delegate.move(unwrap(source), unwrap(target), options);
      fileSystem.hooks.afterMove.accept(unwrap(target));
    }

    @Override
    public boolean isSameFile(Path path, Path path2) throws IOException {
      return delegate.isSameFile(unwrap(path), unwrap(path2));
    }

    @Override
    public boolean isHidden(Path path) throws IOException {
      return delegate.isHidden(unwrap(path));
    }

    @Override
    public FileStore getFileStore(Path path) throws IOException {
      return delegate.getFileStore(unwrap(path));
    }

    @Override
    public void checkAccess(Path path, AccessMode... modes) throws IOException {
      fileSystem.hooks.beforeAccessCheck.accept(unwrap(path));
      delegate.checkAccess(unwrap(path), modes);
    }

    @Override
    public <V extends FileAttributeView> V getFileAttributeView(
        Path path, Class<V> type, LinkOption... options) {
      return delegate.getFileAttributeView(unwrap(path), type, options);
    }

    @Override
    public <A extends BasicFileAttributes> A readAttributes(
        Path path, Class<A> type, LinkOption... options) throws IOException {
      fileSystem.throwIfALaterAttributeReadFails(unwrap(path));
      return delegate.readAttributes(unwrap(path), type, options);
    }

    @Override
    public Map<String, Object> readAttributes(Path path, String attributes, LinkOption... options)
        throws IOException {
      return delegate.readAttributes(unwrap(path), attributes, options);
    }

    @Override
    public void setAttribute(Path path, String attribute, Object value, LinkOption... options)
        throws IOException {
      delegate.setAttribute(unwrap(path), attribute, value, options);
    }
  }

  private static class ThrowingDirectoryStream implements DirectoryStream<Path> {

    private final DirectoryStream<Path> delegate;
    private final ThrowingFileSystemWrapper fileSystem;

    ThrowingDirectoryStream(DirectoryStream<Path> delegate, ThrowingFileSystemWrapper fileSystem) {
      this.delegate = delegate;
      this.fileSystem = fileSystem;
    }

    @Override
    public Iterator<Path> iterator() {
      return new ThrowingIterator(delegate.iterator(), fileSystem);
    }

    @Override
    public void close() throws IOException {
      delegate.close();
    }
  }

  // Code that refuses a file system without secure directory streams accepts this wrapper when the
  // wrapped file system has them.
  private static final class ThrowingSecureDirectoryStream extends ThrowingDirectoryStream
      implements SecureDirectoryStream<Path> {

    private final SecureDirectoryStream<Path> secureDelegate;
    private final Path folder;
    private final ThrowingFileSystemWrapper wrapper;

    ThrowingSecureDirectoryStream(
        SecureDirectoryStream<Path> delegate, Path folder, ThrowingFileSystemWrapper fileSystem) {
      super(delegate, fileSystem);
      this.secureDelegate = delegate;
      this.folder = folder;
      this.wrapper = fileSystem;
    }

    @Override
    public SecureDirectoryStream<Path> newDirectoryStream(Path path, LinkOption... options)
        throws IOException {
      var entry = ThrowingFileSystemProvider.unwrap(path);
      wrapper.hooks.beforeListedFolderOpens.accept(folder.resolve(entry));
      return new ThrowingSecureDirectoryStream(
          secureDelegate.newDirectoryStream(entry, options), folder.resolve(entry), wrapper);
    }

    @Override
    public SeekableByteChannel newByteChannel(
        Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs)
        throws IOException {
      return secureDelegate.newByteChannel(ThrowingFileSystemProvider.unwrap(path), options, attrs);
    }

    @Override
    public void deleteFile(Path path) throws IOException {
      var entry = ThrowingFileSystemProvider.unwrap(path);
      wrapper.hooks.beforeDelete.accept(folder.resolve(entry));
      secureDelegate.deleteFile(entry);
    }

    @Override
    public void deleteDirectory(Path path) throws IOException {
      var entry = ThrowingFileSystemProvider.unwrap(path);
      wrapper.hooks.beforeDelete.accept(folder.resolve(entry));
      secureDelegate.deleteDirectory(entry);
    }

    @Override
    public void move(Path source, SecureDirectoryStream<Path> targetFolder, Path target)
        throws IOException {
      var unwrappedTargetFolder =
          targetFolder instanceof ThrowingSecureDirectoryStream wrapped
              ? wrapped.secureDelegate
              : targetFolder;
      secureDelegate.move(
          ThrowingFileSystemProvider.unwrap(source),
          unwrappedTargetFolder,
          ThrowingFileSystemProvider.unwrap(target));
    }

    @Override
    public <V extends FileAttributeView> V getFileAttributeView(Class<V> type) {
      return secureDelegate.getFileAttributeView(type);
    }

    @Override
    public <V extends FileAttributeView> V getFileAttributeView(
        Path path, Class<V> type, LinkOption... options) {
      return secureDelegate.getFileAttributeView(
          ThrowingFileSystemProvider.unwrap(path), type, options);
    }
  }

  private static class ThrowingIterator implements Iterator<Path> {

    private final Iterator<Path> delegate;
    private final ThrowingFileSystemWrapper fileSystem;
    private int returnedEntries = 0;

    ThrowingIterator(Iterator<Path> delegate, ThrowingFileSystemWrapper fileSystem) {
      this.delegate = delegate;
      this.fileSystem = fileSystem;
    }

    @Override
    public boolean hasNext() {
      if (returnedEntries >= fileSystem.entriesBeforeFailure) {
        throw fileSystem.exceptionSupplier.get();
      }
      return delegate.hasNext();
    }

    @Override
    public Path next() {
      var result = delegate.next();
      returnedEntries++;
      return new WrappedPath(result, fileSystem);
    }
  }
}
