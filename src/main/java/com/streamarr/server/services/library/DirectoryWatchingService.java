package com.streamarr.server.services.library;

import com.streamarr.server.domain.Library;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.services.audit.SystemWork;
import com.streamarr.server.services.concurrency.Sleeper;
import com.streamarr.server.services.events.library.LibraryRemovedEvent;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.validation.IgnoredFileValidator;
import io.methvin.watcher.DirectoryWatcher;
import io.methvin.watcher.hashing.FileHasher;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import lombok.Builder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Slf4j
@Service
@DependsOn("libraryRepository")
public class DirectoryWatchingService implements InitializingBean, LibraryWatchTrigger {

  private final LibraryRepository libraryRepository;
  private final FileEventProcessor fileEventProcessor;

  private final Set<Path> directoriesToWatch = new HashSet<>();
  private DirectoryWatcher watcher;

  @Builder
  public DirectoryWatchingService(
      LibraryRepository libraryRepository,
      FileStabilityChecker fileStabilityChecker,
      LibraryManagementService libraryManagementService,
      IgnoredFileValidator ignoredFileValidator,
      Sleeper sleeper,
      ApplicationEventPublisher eventPublisher) {
    this.libraryRepository = libraryRepository;
    this.fileEventProcessor =
        FileEventProcessor.builder()
            .fileStabilityChecker(fileStabilityChecker)
            .libraryManagementService(libraryManagementService)
            .ignoredFileValidator(ignoredFileValidator)
            .executors(() -> SystemWork.newExecutorRunningAsSystemActor("file-watcher-"))
            .sleeper(sleeper)
            .eventPublisher(eventPublisher)
            .build();
  }

  public void setup(List<Library> libraries) throws IOException {
    if (directoriesToWatch.isEmpty()) {
      log.debug("No directories configured for watching, skipping setup.");
      return;
    }

    fileEventProcessor.reset(libraries);

    this.watcher =
        DirectoryWatcher.builder()
            .paths(directoriesToWatch.stream().toList())
            .listener(event -> fileEventProcessor.handleFileEvent(event.eventType(), event.path()))
            .fileHasher(FileHasher.LAST_MODIFIED_TIME)
            .build();

    watch();
  }

  public void addDirectory(Path path) throws IOException {
    if (watcher == null || watcher.isClosed()) {
      directoriesToWatch.add(path);

      setup(libraryRepository.findAll());

      return;
    }

    stopWatching();

    directoriesToWatch.add(path);

    setup(libraryRepository.findAll());
  }

  public void removeDirectory(Path path) throws IOException {
    if (directoriesToWatch.isEmpty()) {
      return;
    }

    if (!directoriesToWatch.contains(path)) {
      return;
    }

    stopWatching();

    directoriesToWatch.remove(path);

    if (!directoriesToWatch.isEmpty()) {
      setup(libraryRepository.findAll());
    }
  }

  @PreDestroy
  public void stopWatching() throws IOException {
    if (watcher != null) {
      watcher.close();
    }

    fileEventProcessor.shutdown();
  }

  // The event loop blocks for the watcher's lifetime. On the common fork-join pool it would hold a
  // worker that CompletableFuture and the JDK HTTP client need to complete their futures.
  public CompletableFuture<Void> watch() {
    return watcher.watchAsync(
        eventLoop -> SystemWork.startThreadRunningAsSystemActor("file-watcher-events", eventLoop));
  }

  @Override
  public void afterPropertiesSet() {
    var libraries = libraryRepository.findAll();

    libraries.forEach(lib -> directoriesToWatch.add(FilepathCodec.decode(lib.getFilepathUri())));

    SystemWork.startThreadRunningAsSystemActor(
        "file-watcher-setup",
        () -> {
          try {
            setup(libraries);
          } catch (IOException ex) {
            log.error("Failed to start library watcher", ex);
          }
        });
  }

  // Watching starts only after the library row commits. A rolled-back addLibrary must leave no
  // watcher behind.
  @Override
  public void triggerAsyncWatch(String filepathUri) {
    SystemWork.startThreadRunningAsSystemActor(
        "file-watcher-add",
        () -> {
          try {
            addDirectory(FilepathCodec.decode(filepathUri));
          } catch (IOException e) {
            log.error("Failed to start watching directory for library: {}", filepathUri, e);
          }
        });
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void onLibraryRemoved(LibraryRemovedEvent event) {
    try {
      removeDirectory(FilepathCodec.decode(event.filepathUri()));
    } catch (IOException e) {
      log.warn("Failed to stop watching directory: {}", event.filepathUri(), e);
    }
  }
}
