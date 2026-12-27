package com.streamarr.server.services.library;

import static com.streamarr.server.fakes.TestImages.createTestImage;
import static com.streamarr.server.fixtures.AdmissionEndFixture.neverReached;
import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.defaultIdentityBuilder;
import static com.streamarr.server.fixtures.ImageFixture.imageBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import com.streamarr.server.domain.ExternalAgentStrategy;
import com.streamarr.server.domain.ExternalIdentifier;
import com.streamarr.server.domain.ExternalSourceType;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryOperation;
import com.streamarr.server.domain.LibraryOperationConclusion;
import com.streamarr.server.domain.LibraryOperationEnd;
import com.streamarr.server.domain.LibraryOperationKind;
import com.streamarr.server.domain.LibraryOperationRejection;
import com.streamarr.server.domain.LibraryOperationStop;
import com.streamarr.server.domain.LibraryStatus;
import com.streamarr.server.domain.SkippedFile;
import com.streamarr.server.domain.SkippedFileReason;
import com.streamarr.server.domain.media.Image;
import com.streamarr.server.domain.media.ImageEntityType;
import com.streamarr.server.domain.media.ImageRefreshMode;
import com.streamarr.server.domain.media.ImageSource.TmdbImageSource;
import com.streamarr.server.domain.media.ImageType;
import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.exceptions.LibraryScanFailedException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.CountingSleeper;
import com.streamarr.server.fakes.FakeDeletedItemRepository;
import com.streamarr.server.fakes.FakeEpisodeRepository;
import com.streamarr.server.fakes.FakeImageRepository;
import com.streamarr.server.fakes.FakeItemResultRepository;
import com.streamarr.server.fakes.FakeLibraryMutationTransaction;
import com.streamarr.server.fakes.FakeLibraryOperationRepository;
import com.streamarr.server.fakes.FakeLibraryOperationScheduling;
import com.streamarr.server.fakes.FakeLibraryRepository;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakeMovieRepository;
import com.streamarr.server.fakes.FakeProbeTaskRequests;
import com.streamarr.server.fakes.FakeSeasonRepository;
import com.streamarr.server.fakes.FakeSeriesRepository;
import com.streamarr.server.fakes.FakeSkippedFileRepository;
import com.streamarr.server.fakes.FakeTmdbHttpService;
import com.streamarr.server.fakes.FakeTransactionManager;
import com.streamarr.server.fakes.FixedLimitAdmissions;
import com.streamarr.server.fakes.GatedImageDownloader;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fakes.ThrowingFileSystemWrapper;
import com.streamarr.server.fixtures.ArtworkFixture;
import com.streamarr.server.fixtures.CreditServiceFixture;
import com.streamarr.server.fixtures.FileDiscoveryRunsFixture;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.MetadataFixture;
import com.streamarr.server.properties.LibraryScanProperties;
import com.streamarr.server.properties.RemoteTranscodeProperties;
import com.streamarr.server.repositories.LibraryOperationRepository;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.AddedTimes;
import com.streamarr.server.services.CreditService;
import com.streamarr.server.services.MovieService;
import com.streamarr.server.services.SeriesService;
import com.streamarr.server.services.artwork.ArtworkRequestService;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.concurrency.AdaptiveAdmissions;
import com.streamarr.server.services.events.library.LibraryStatusChangedEvent;
import com.streamarr.server.services.events.library.RefreshEndedEvent;
import com.streamarr.server.services.events.library.ScanEndedEvent;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.metadata.MetadataFetchOutcome;
import com.streamarr.server.services.metadata.MetadataProvider;
import com.streamarr.server.services.metadata.MetadataResult;
import com.streamarr.server.services.metadata.MetadataSearchOutcome;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.Found;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.NotFound;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.TemporarilyUnavailable;
import com.streamarr.server.services.metadata.RemoteSearchResult;
import com.streamarr.server.services.metadata.movie.MovieMetadataProviderResolver;
import com.streamarr.server.services.metadata.series.SeriesMetadataProviderResolver;
import com.streamarr.server.services.mutation.ConstraintViolationTranslator;
import com.streamarr.server.services.mutation.MutationTransactions;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.parsers.show.EpisodePathMetadataParser;
import com.streamarr.server.services.parsers.show.SeasonPathMetadataParser;
import com.streamarr.server.services.parsers.show.SeriesFolderNameParser;
import com.streamarr.server.services.parsers.show.regex.EpisodeRegexFixtures;
import com.streamarr.server.services.parsers.video.DefaultVideoFileMetadataParser;
import com.streamarr.server.services.parsers.video.ExternalIdVideoFileMetadataParser;
import com.streamarr.server.services.parsers.video.VideoFileParserResult;
import com.streamarr.server.services.probe.ProbeAttemptEnds;
import com.streamarr.server.services.validation.IgnoredFileValidator;
import com.streamarr.server.services.validation.VideoExtensionValidator;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpTimeoutException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.SQLTransientConnectionException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("UnitTest")
@DisplayName("Library Operation Execution Tests")
class LibraryOperationExecutionTest {

  private static final Duration SCAN_BOUND = Duration.ofSeconds(5);
  private static final BooleanSupplier NOT_SHUTTING_DOWN = () -> false;

  private final AuthenticatedIdentity identity = defaultIdentityBuilder().build();
  private final FakeLibraryMutationTransaction libraryMutationTransaction =
      new FakeLibraryMutationTransaction();

  private final CreditService creditService = CreditServiceFixture.creditServiceBuilder().build();
  private final ScriptedMovieMetadataProvider tmdbMovieProvider =
      new ScriptedMovieMetadataProvider();
  private final MovieMetadataProviderResolver fakeMovieMetadataProviderResolver =
      new MovieMetadataProviderResolver(List.of(tmdbMovieProvider));
  private final LibraryRepository fakeLibraryRepository = new FakeLibraryRepository();
  private Runnable beforeProbeSchedulingReadsMediaFile = () -> {};
  private Runnable beforeCountingFileStatuses = () -> {};
  private Consumer<MediaFile> beforeSavingMediaFile = _ -> {};
  private final MediaFileRepository fakeMediaFileRepository =
      new FakeMediaFileRepository() {
        @Override
        public <S extends MediaFile> S save(S mediaFile) {
          beforeSavingMediaFile.accept(mediaFile);
          return super.save(mediaFile);
        }

        @Override
        public Optional<MediaFile> findById(UUID id) {
          beforeProbeSchedulingReadsMediaFile.run();
          return super.findById(id);
        }

        @Override
        public Map<MediaFileStatus, Long> countStatuses(Collection<UUID> mediaFileIds) {
          beforeCountingFileStatuses.run();
          return super.countStatuses(mediaFileIds);
        }
      };
  private final MovieRepository fakeMovieRepository = new FakeMovieRepository();
  private final CapturingEventPublisher capturingEventPublisher = new CapturingEventPublisher();
  private final FakeTransactionManager transactionManager = new FakeTransactionManager();
  private final MutationTransactions mutationTransactions =
      new MutationTransactions(transactionManager, new ConstraintViolationTranslator());
  private final FakeImageRepository fakeImageRepository = new FakeImageRepository();
  private final ArtworkFixture artwork = artworkWith(fakeImageRepository);
  private final ArtworkRequestService artworkRequestService = artwork.artworkRequestService();
  private final MovieService movieService =
      MovieService.builder()
          .movieRepository(fakeMovieRepository)
          .creditService(creditService)
          .artworkRequestService(artworkRequestService)
          .events(_ -> {})
          .addedTimes(new AddedTimes(new FakeDeletedItemRepository(), new MutableClock()))
          .build();
  private final FileSystem fileSystem = Jimfs.newFileSystem(Configuration.unix());

  private final MovieFileProcessor movieFileProcessor =
      new MovieFileProcessor(
          new DefaultVideoFileMetadataParser(new VideoExtensionValidator()),
          new ExternalIdVideoFileMetadataParser(),
          fakeMovieMetadataProviderResolver,
          movieService,
          fakeMediaFileRepository);

  private final SeriesService seriesService =
      SeriesService.builder()
          .seriesRepository(new FakeSeriesRepository())
          .creditService(creditService)
          .artworkRequestService(artworkRequestService)
          .seasonRepository(new FakeSeasonRepository())
          .episodeRepository(new FakeEpisodeRepository())
          .mediaFileRepository(fakeMediaFileRepository)
          .episodeParser(new EpisodePathMetadataParser(new EpisodeRegexFixtures()))
          .events(_ -> {})
          .addedTimes(new AddedTimes(new FakeDeletedItemRepository(), Clock.systemUTC()))
          .build();
  private final SeriesMetadataProviderResolver seriesMetadataProviderResolver =
      new SeriesMetadataProviderResolver(List.of());
  private final SeriesFileProcessor seriesFileProcessor =
      SeriesFileProcessor.builder()
          .episodePathMetadataParser(new EpisodePathMetadataParser(new EpisodeRegexFixtures()))
          .seasonPathMetadataParser(new SeasonPathMetadataParser())
          .seriesFolderNameParser(new SeriesFolderNameParser())
          .seriesMetadataProviderResolver(seriesMetadataProviderResolver)
          .dateBasedEpisodeResolver(new DateBasedEpisodeResolver(seriesMetadataProviderResolver))
          .seriesService(seriesService)
          .mediaFileRepository(fakeMediaFileRepository)
          .seasonRepository(new FakeSeasonRepository())
          .episodeRepository(new FakeEpisodeRepository())
          .events(_ -> {})
          .arrivals(
              EpisodeArrivals.builder()
                  .addedTimes(new AddedTimes(new FakeDeletedItemRepository(), Clock.systemUTC()))
                  .episodes(new FakeEpisodeRepository())
                  .files(fakeMediaFileRepository)
                  .events(capturingEventPublisher)
                  .clock(Clock.systemUTC())
                  .build())
          .build();

  private final ScriptedLibraryRefreshService libraryRefreshService =
      new ScriptedLibraryRefreshService();

  private final FakeMediaFileContainerInfoRepository probeOutcomes =
      new FakeMediaFileContainerInfoRepository();
  private final FakeProbeTaskRequests probeTaskRequests = succeedingProbeRequests(probeOutcomes);
  private final MutableClock probeClock = new MutableClock();
  private final CountingSleeper probeCheckSleeper = new CountingSleeper(probeClock);
  private final ProbeAttemptEnds probeAttemptEnds = new ProbeAttemptEnds(new SimpleMeterRegistry());
  private final FileDiscoveryRuns fileDiscoveryRuns = fileDiscoveryRunsWith(artwork);
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

  private final FakeLibraryOperationRepository libraryOperations =
      new FakeLibraryOperationRepository(fakeLibraryRepository);
  private final FakeSkippedFileRepository skippedFiles =
      new FakeSkippedFileRepository(id -> libraryOperations.findLibraryOperation(id).isPresent());
  private final OperationRunner operations = serviceBuilder().build();

  private UUID savedLibraryId;

  @BeforeEach
  void setup() {
    // Fixture uses plain paths because file:// URIs can't round-trip through Jimfs.
    var fakeLibrary = LibraryFixtureCreator.buildFakeLibrary();
    var savedLibrary = fakeLibraryRepository.save(fakeLibrary);

    savedLibraryId = savedLibrary.getId();
  }

  @AfterEach
  void tearDown() throws IOException {
    fileSystem.close();
  }

  @Test
  @DisplayName("Should become unhealthy when file processing task fails during scan")
  void shouldBecomeUnhealthyWhenFileProcessingTaskFailsDuringScan() throws Exception {
    var rootPath = createRootLibraryDirectory();
    var moviePath = createMovieFile(rootPath, "Failing Movie", "Failing Movie (2024).mkv");

    tmdbMovieProvider.failSearchesWith(new RuntimeException("simulated search failure"));

    operations.scanLibrary(savedLibraryId);

    var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
    assertThat(library.getStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
    assertThat(fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(moviePath)))
        .as("Media file should have been created before scanLibrary returned")
        .isPresent();
    assertThat(probeTaskRequests.requests()).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should fail the scan and return every admission when every admitted file task throws")
  void shouldFailTheScanAndReturnEveryAdmissionWhenEveryAdmittedFileTaskThrows() throws Exception {
    var rootPath = createRootLibraryDirectory();
    createMovieFile(rootPath, "First Movie", "First Movie (2024).mkv");
    createMovieFile(rootPath, "Second Movie", "Second Movie (2024).mkv");
    failEverySearchOnceBothFilesSearch();

    operations.scanLibrary(savedLibraryId);

    assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
    assertThat(scanAdmissions()).isEqualTo(2);
    assertThat(scanReports("ignored")).isEqualTo(2);
  }

  @Test
  @DisplayName("Should report every failed file task when the file walk fails")
  void shouldReportEveryFailedFileTaskWhenTheFileWalkFails() throws Exception {
    var rootPath = createRootLibraryDirectory();
    createMovieFile(rootPath, "First Movie", "First Movie (2024).mkv");
    createMovieFile(rootPath, "Second Movie", "Second Movie (2024).mkv");
    failEverySearchOnceBothFilesSearch();
    var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
    var fileWalk = fileWalkBuilder().build();

    var failure =
        catchThrowable(() -> fileWalk.discoverFiles(library, UUID.randomUUID(), neverReached()));

    assertThat(failure)
        .isInstanceOf(LibraryScanFailedException.class)
        .hasMessageStartingWith("2 file processing tasks failed");
    assertThat(failure.getSuppressed()).hasSize(1);
  }

  private void failEverySearchOnceBothFilesSearch() {
    var failuresReady = new CountDownLatch(2);
    tmdbMovieProvider.answerSearchesWith(parsedFile -> {
      failuresReady.countDown();
      assertThat(failuresReady.await(5, TimeUnit.SECONDS)).isTrue();
      throw new IllegalStateException("simulated failure: " + parsedFile.title());
    });
  }

  @Test
  @DisplayName("Should finish submitted files when a file processing task fails")
  void shouldFinishSubmittedFilesWhenFileProcessingTaskFails() throws Exception {
    var rootPath = createRootLibraryDirectory();
    var failingMoviePath =
        createMovieFile(rootPath, "00 Failing Movie", "Failing Movie (2024).mkv");
    var completingMoviePath =
        createMovieFile(rootPath, "99 Completing Movie", "Completing Movie (2024).mkv");
    var completingTaskStarted = new CountDownLatch(1);
    var releaseCompletingTask = new CountDownLatch(1);
    var failingTaskFinished = new CountDownLatch(1);

    try (var paths = Files.walk(rootPath)) {
      assertThat(paths.filter(Files::isRegularFile).toList())
          .as("fixture requires the failing future to be awaited first")
          .containsExactly(failingMoviePath, completingMoviePath);
    }

    tmdbMovieProvider.answerSearchesWith(parsedFile -> {
      if (parsedFile.title().equals("Completing Movie")) {
        completingTaskStarted.countDown();
        releaseCompletingTask.await();
        return new NotFound();
      }

      assertThat(completingTaskStarted.await(5, TimeUnit.SECONDS)).isTrue();
      failingTaskFinished.countDown();
      throw new RuntimeException("simulated search failure");
    });

    var scanThread = Thread.ofPlatform().start(() -> operations.scanLibrary(savedLibraryId));

    try {
      assertThat(failingTaskFinished.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(scanThread.isAlive())
          .as("scan should still be waiting for the completing task")
          .isTrue();
    } finally {
      releaseCompletingTask.countDown();
    }

    assertThat(scanThread.join(Duration.ofSeconds(5))).isTrue();
    assertThat(
            fakeMediaFileRepository
                .findFirstByFilepathUri(FilepathCodec.encode(completingMoviePath))
                .orElseThrow()
                .getStatus())
        .isEqualTo(MediaFileStatus.METADATA_NOT_FOUND);
  }

  @Test
  @DisplayName(
      "Should keep the library scanning with its operation stored when a shutdown interrupts the"
          + " scan during file processing")
  void shouldKeepTheLibraryScanningWhenAShutdownInterruptsTheScanDuringFileProcessing()
      throws Exception {
    var rootPath = createRootLibraryDirectory();
    createMovieFile(rootPath, "Interrupted Movie", "Interrupted Movie (2024).mkv");
    var processingStarted = new CountDownLatch(1);
    var releaseProcessing = new CountDownLatch(1);
    var interruptRestored = new AtomicBoolean();
    var workerInterrupted = new AtomicBoolean();
    var result = new AtomicReference<LibraryOperationExecutionResult>();

    tmdbMovieProvider.answerSearchesWith(_ -> {
      processingStarted.countDown();
      try {
        releaseProcessing.await();
      } catch (InterruptedException exception) {
        workerInterrupted.set(true);
        throw exception;
      }

      return new NotFound();
    });

    var scanThread =
        Thread.ofPlatform()
            .unstarted(() -> {
              result.set(operations.scanLibrary(savedLibraryId));
              interruptRestored.set(Thread.currentThread().isInterrupted());
            });
    scanThread.start();

    try {
      assertThat(processingStarted.await(5, TimeUnit.SECONDS)).isTrue();
      scanThread.interrupt();
      assertThat(scanThread.join(Duration.ofSeconds(5))).isTrue();
    } finally {
      releaseProcessing.countDown();
    }

    assertThat(result).hasValue(new LibraryOperationExecutionResult.Interrupted());
    assertThat(interruptRestored).isTrue();
    assertThat(workerInterrupted).isTrue();
    assertThat(fakeLibraryRepository.findById(savedLibraryId).orElseThrow().getStatus())
        .isEqualTo(LibraryStatus.SCANNING);
    assertThat(libraryOperations.libraryOperations()).hasSize(1);
    assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should set library status to unhealthy when the library filepath cannot be accessed")
  void shouldSetLibraryStatusToUnhealthyWhenLibraryFilepathInaccessible() {
    operations.scanLibrary(savedLibraryId);

    assertThat(fakeLibraryRepository.findById(savedLibraryId)).isPresent();
    assertThat(fakeLibraryRepository.findById(savedLibraryId).get().getStatus())
        .isEqualTo(LibraryStatus.UNHEALTHY);
  }

  @Test
  @DisplayName(
      "Should set library status to unhealthy when file walk throws UncheckedIOException during"
          + " iteration")
  void shouldSetLibraryStatusToUnhealthyWhenFileWalkThrowsUncheckedIOException()
      throws IOException {
    var rootPath = createRootLibraryDirectory();
    createMovieFile(rootPath, "About Time", "About Time (2013).mkv");

    var throwingFileSystem = new ThrowingFileSystemWrapper(fileSystem);

    var serviceWithThrowingFs = serviceWith(throwingFileSystem);

    serviceWithThrowingFs.scanLibrary(savedLibraryId);

    assertThat(fakeLibraryRepository.findById(savedLibraryId)).isPresent();
    assertThat(fakeLibraryRepository.findById(savedLibraryId).get().getStatus())
        .isEqualTo(LibraryStatus.UNHEALTHY);
  }

  @Test
  @DisplayName(
      "Should set library status to unhealthy when file walk throws SecurityException during"
          + " iteration")
  void shouldSetLibraryStatusToUnhealthyWhenFileWalkThrowsSecurityException() throws IOException {
    var rootPath = createRootLibraryDirectory();
    createMovieFile(rootPath, "About Time", "About Time (2013).mkv");

    var throwingFileSystem =
        new ThrowingFileSystemWrapper(
            fileSystem,
            () -> new SecurityException("Simulated security manager denial during traversal"));

    var serviceWithThrowingFs = serviceWith(throwingFileSystem);

    serviceWithThrowingFs.scanLibrary(savedLibraryId);

    assertThat(fakeLibraryRepository.findById(savedLibraryId)).isPresent();
    assertThat(fakeLibraryRepository.findById(savedLibraryId).get().getStatus())
        .isEqualTo(LibraryStatus.UNHEALTHY);
  }

  @Test
  @DisplayName(
      "Should end the scan and set library status to unhealthy when the file walk throws an"
          + " unexpected exception")
  void shouldEndTheScanUnhealthyWhenTheFileWalkThrowsAnUnexpectedException() throws IOException {
    var rootPath = createRootLibraryDirectory();
    createMovieFile(rootPath, "About Time", "About Time (2013).mkv");
    var throwingFileSystem =
        new ThrowingFileSystemWrapper(
            fileSystem, () -> new IllegalStateException("Simulated defect during traversal"));

    var result = serviceWith(throwingFileSystem).scanLibrary(savedLibraryId);

    assertThat(result).isInstanceOf(LibraryOperationExecutionResult.Ended.class);
    assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
    assertThat(libraryOperations.libraryOperations()).isEmpty();
    assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should end the scan unhealthy as unreadable when reading the library folder's entries"
          + " fails")
  void shouldEndTheScanUnhealthyAsUnreadableWhenReadingTheLibraryFolderEntriesFails()
      throws IOException {
    var rootPath = createRootLibraryDirectory();
    createMovieFile(rootPath, "About Time", "About Time (2013).mkv");
    var throwingFileSystem =
        ThrowingFileSystemWrapper.failingBeforeTheFirstEntry(
            fileSystem,
            () -> new DirectoryIteratorException(new IOException("Simulated stale file handle")));

    var result = serviceWith(throwingFileSystem).scanLibrary(savedLibraryId);

    assertThat(result).isInstanceOf(LibraryOperationExecutionResult.Ended.class);
    assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
    assertThat(libraryOperations.libraryOperations()).isEmpty();
    assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).hasSize(1);
    assertThat(folderCheckFailures("unreadable")).isEqualTo(1);
  }

  @Test
  @DisplayName("Should set library status to healthy when the library filepath can be accessed")
  void shouldSetLibraryStatusToHealthyWhenLibraryFilepathAccessible() throws IOException {
    createRootLibraryDirectory();

    operations.scanLibrary(savedLibraryId);

    assertThat(fakeLibraryRepository.findById(savedLibraryId)).isPresent();
    assertThat(fakeLibraryRepository.findById(savedLibraryId).get().getStatus())
        .isEqualTo(LibraryStatus.HEALTHY);
  }

  @Test
  @DisplayName("Should remove a media file missing from disk when a scan finishes")
  void shouldRemoveAMediaFileMissingFromDiskWhenAScanFinishes() throws IOException {
    var rootPath = createRootLibraryDirectory();
    createMovieFile(rootPath, "About Time", "About Time (2013).mkv");
    saveMatchedMediaFile(rootPath.resolve("Gone").resolve("Gone (2020).mkv"));

    operations.scanLibrary(savedLibraryId);

    assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
    assertThat(fakeMediaFileRepository.findByLibraryId(savedLibraryId))
        .extracting(MediaFile::getFilename)
        .containsExactly("About Time (2013).mkv");
  }

  @Test
  @DisplayName("Should keep a media file missing from disk when the file walk is denied")
  void shouldKeepAMediaFileMissingFromDiskWhenTheFileWalkIsDenied() throws IOException {
    var rootPath = createRootLibraryDirectory();
    createMovieFile(rootPath, "About Time", "About Time (2013).mkv");
    var gone = rootPath.resolve("Gone").resolve("Gone (2020).mkv");
    saveMatchedMediaFile(gone);
    var throwingFileSystem =
        new ThrowingFileSystemWrapper(
            fileSystem,
            () -> new SecurityException("Simulated security manager denial during traversal"));

    serviceWith(throwingFileSystem).scanLibrary(savedLibraryId);

    assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
    assertThat(fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(gone)))
        .isPresent();
  }

  @Test
  @DisplayName(
      "Should publish ScanEndedEvent with correct library ID when scan completes successfully")
  void shouldPublishScanEndedEventWhenScanSucceeds() throws IOException {
    createRootLibraryDirectory();

    operations.scanLibrary(savedLibraryId);

    var events = capturingEventPublisher.getEventsOfType(ScanEndedEvent.class);
    assertThat(events).hasSize(1);
    assertThat(events.getFirst().libraryId()).isEqualTo(savedLibraryId);
  }

  @Test
  @DisplayName("Should publish ScanEndedEvent when library path is inaccessible")
  void shouldPublishScanEndedEventWhenLibraryPathInaccessible() {
    operations.scanLibrary(savedLibraryId);

    var events = capturingEventPublisher.getEventsOfType(ScanEndedEvent.class);
    assertThat(events).hasSize(1);
    assertThat(events.getFirst().libraryId()).isEqualTo(savedLibraryId);
  }

  @Test
  @DisplayName(
      "Should skip creating a media file when provided a library containing an unsupported file"
          + " extension")
  void shouldSkipCreatingMediaFileWhenProvidedLibraryContainingUnsupportedMovie()
      throws IOException {
    var rootPath = createRootLibraryDirectory();
    var moviePath = createMovieFile(rootPath, "About Time", "About Time (2013).av1");

    operations.scanLibrary(savedLibraryId);

    var mediaFile = fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(moviePath));

    assertThat(mediaFile).isEmpty();
  }

  @ParameterizedTest(name = "Should create a media file when scanning an MPEG-TS file named {0}")
  @ValueSource(
      strings = {
        "About Time (2013).ts",
        "About Time (2013).mts",
        "About Time (2013).m2t",
        "About Time (2013).MTS"
      })
  @DisplayName("Should create a media file when scanning an MPEG-TS file")
  void shouldCreateAMediaFileWhenScanningAnMpegTsFile(String filename) throws IOException {
    var moviePath = createMovieFile(createRootLibraryDirectory(), "About Time", filename);

    operations.scanLibrary(savedLibraryId);

    assertThat(fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(moviePath)))
        .isPresent();
  }

  @ParameterizedTest(name = "Should skip creating a media file when scanning a file named {0}")
  @ValueSource(strings = {"About Time (2013).ts.part", "About Time (2013).tsv"})
  @DisplayName(
      "Should skip creating a media file when a file's extension only resembles a transport"
          + " stream's")
  void shouldSkipCreatingAMediaFileWhenAFileExtensionOnlyResemblesATransportStreams(String filename)
      throws IOException {
    var path = createMovieFile(createRootLibraryDirectory(), "About Time", filename);

    operations.scanLibrary(savedLibraryId);

    assertThat(fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(path)))
        .isEmpty();
  }

  @Test
  @DisplayName("Should match media file when filename contains external ID tag")
  void shouldMatchMediaFileWhenFilenameContainsExternalIdTag() throws IOException {
    var movieFolder = "Inception (2010) [imdb-tt1375666]";
    var movieFilename = "Inception (2010) [imdb-tt1375666].mkv";

    var rootPath = createRootLibraryDirectory();
    var moviePath = createMovieFile(rootPath, movieFolder, movieFilename);

    tmdbMovieProvider.returnFromSearches(
        new Found(
            RemoteSearchResult.builder()
                .title("Inception")
                .externalId("27205")
                .externalSourceType(ExternalSourceType.TMDB)
                .build()));

    tmdbMovieProvider.returnMetadata(
        new MetadataFetchOutcome.Found<>(
            new MetadataResult<>(
                Movie.builder().title("Inception").build(), List.of(), Map.of(), Map.of())));

    operations.scanLibrary(savedLibraryId);

    var mediaFile = fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(moviePath));

    assertThat(mediaFile).isPresent();
    assertThat(mediaFile.get().getStatus()).isEqualTo(MediaFileStatus.MATCHED);
  }

  @Test
  @DisplayName(
      "Should skip updating metadata when provided a media file that has already been matched")
  void shouldSkipUpdatingMetadataWhenProvidedMediaFileThatHasBeenMatched() throws IOException {
    var movieFolder = "About Time";
    var movieFilename = "About Time (2013).mkv";

    var rootPath = createRootLibraryDirectory();
    var moviePath = createMovieFile(rootPath, movieFolder, movieFilename);

    var mediaFileBeforeRefresh =
        fakeMediaFileRepository.save(
            MediaFile.builder()
                .libraryId(savedLibraryId)
                .filepathUri(FilepathCodec.encode(moviePath))
                .filename(movieFilename)
                .status(MediaFileStatus.MATCHED)
                .build());

    operations.scanLibrary(savedLibraryId);

    var mediaFileAfterRefresh =
        fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(moviePath));

    assertThat(mediaFileAfterRefresh).contains(mediaFileBeforeRefresh);
  }

  @Test
  @DisplayName("Should request probe work when scanning an already matched file")
  void shouldRequestProbeWorkWhenScanningAlreadyMatchedFile() throws IOException {
    var rootPath = createRootLibraryDirectory();
    var path = createMovieFile(rootPath, "About Time", "About Time (2013).mkv");
    var mediaFile =
        fakeMediaFileRepository.save(
            MediaFile.builder()
                .libraryId(savedLibraryId)
                .filepathUri(FilepathCodec.encode(path))
                .filename(path.getFileName().toString())
                .status(MediaFileStatus.MATCHED)
                .build());

    operations.scanLibrary(savedLibraryId);

    assertThat(probeTaskRequests.requests())
        .singleElement()
        .satisfies(request -> assertThat(request.mediaFileId()).isEqualTo(mediaFile.getId()));
  }

  @Test
  @DisplayName("Should keep scanning when the probe request is still being saved")
  void shouldKeepScanningWhenTheProbeRequestIsStillBeingSaved() throws Exception {
    var rootPath = createRootLibraryDirectory();
    var path = createMovieFile(rootPath, "About Time", "About Time (2013).mkv");
    saveMatchedMediaFile(path);
    var enqueueStarted = new CountDownLatch(1);
    var enqueueReleased = new CountDownLatch(1);
    probeTaskRequests.dispatchWith(request -> {
      enqueueStarted.countDown();
      awaitEnqueueRelease(enqueueReleased);
      probeTaskRequests.succeed(request);
    });

    try (var scan = BoundedTask.start(() -> operations.scanLibrary(savedLibraryId))) {
      try {
        assertThat(enqueueStarted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(libraryStatus()).isEqualTo(LibraryStatus.SCANNING);
      } finally {
        enqueueReleased.countDown();
      }

      scan.await(SCAN_BOUND);
    }

    assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).hasSize(1);
    assertThat(fakeLibraryRepository.findById(savedLibraryId).orElseThrow().getStatus())
        .isEqualTo(LibraryStatus.HEALTHY);
  }

  @Test
  @DisplayName("Should fail the scan when required probe enqueue fails")
  void shouldFailScanWhenRequiredProbeEnqueueFails() throws IOException {
    var rootPath = createRootLibraryDirectory();
    var path = createMovieFile(rootPath, "About Time", "About Time (2013).mkv");
    saveMatchedMediaFile(path);
    probeTaskRequests.dispatchWith(_ -> {
      throw new DataAccessResourceFailureException("Queue unavailable");
    });

    operations.scanLibrary(savedLibraryId);

    assertThat(fakeLibraryRepository.findById(savedLibraryId).orElseThrow().getStatus())
        .isEqualTo(LibraryStatus.UNHEALTHY);
  }

  @Test
  @DisplayName(
      "Should complete a scan when one source disappears after enumeration before probe scheduling")
  void shouldCompleteScanWhenSourceDisappearsAfterEnumerationBeforeProbeScheduling()
      throws Exception {
    var rootPath = createRootLibraryDirectory();
    var path = createMovieFile(rootPath, "About Time", "About Time (2013).mkv");
    saveMatchedMediaFile(path);
    beforeProbeSchedulingReadsMediaFile =
        () -> {
          try {
            Files.deleteIfExists(path);
          } catch (IOException exception) {
            throw new UncheckedIOException(exception);
          }
        };
    probeTaskRequests.dispatchWith(
        request -> probeOutcomes.withdrawProbeRequest(request.mediaFileId()));

    operations.scanLibrary(savedLibraryId);

    assertThat(Files.exists(path)).isFalse();
    assertThat(fakeLibraryRepository.findById(savedLibraryId).orElseThrow().getStatus())
        .isEqualTo(LibraryStatus.HEALTHY);
    assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should finish the scan when a source becomes unreadable after the library is listed")
  void shouldFinishTheScanWhenASourceBecomesUnreadableAfterTheLibraryIsListed() throws Exception {
    var rootPath = createRootLibraryDirectory();
    var path = createMovieFile(rootPath, "Unavailable mount", "movie.mkv");
    saveMatchedMediaFile(path);
    beforeProbeSchedulingReadsMediaFile =
        () -> {
          try {
            if (!Files.isSymbolicLink(path)) {
              Files.delete(path);
              Files.createSymbolicLink(path, path.getFileName());
            }
          } catch (IOException exception) {
            throw new UncheckedIOException(exception);
          }
        };
    probeTaskRequests.dispatchWith(request ->
        probeTaskRequests.fail(
            request, ItemFailureReason.SOURCE_INACCESSIBLE, probeClock.instant()));

    operations.scanLibrary(savedLibraryId);

    assertThat(Files.isSymbolicLink(path)).isTrue();
    assertThat(fakeLibraryRepository.findById(savedLibraryId).orElseThrow().getStatus())
        .isEqualTo(LibraryStatus.HEALTHY);
    assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).hasSize(1);
  }

  @Nested
  @DisplayName("Scan completion")
  class ScanCompletionTests {

    @Test
    @DisplayName("Should stay scanning when the requested probe has no outcome")
    void shouldStayScanningWhenTheRequestedProbeHasNoOutcome() throws Exception {
      saveMatchedMediaFile(createMovieFile(createRootLibraryDirectory(), "Held", "Held.mkv"));
      probeTaskRequests.dispatchWith(_ -> {});
      var whileWaiting = new AtomicReference<ScanState>();
      probeCheckSleeper.onSleep(_ -> {
        whileWaiting.compareAndSet(null, scanState());
        probeTaskRequests.succeed(probeTaskRequests.requests().getFirst());
      });

      scan(operations);

      assertThat(whileWaiting).hasValue(new ScanState(LibraryStatus.SCANNING, 0));
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
      assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).hasSize(1);
    }

    @Test
    @DisplayName("Should finish the scan when a probe attempt failure is recorded")
    void shouldFinishTheScanWhenAProbeAttemptFailureIsRecorded() throws Exception {
      saveMatchedMediaFile(createMovieFile(createRootLibraryDirectory(), "Share", "Share.mkv"));
      probeTaskRequests.dispatchWith(_ -> {});
      var whileWaiting = new AtomicReference<ScanState>();
      probeCheckSleeper.onSleep(_ -> {
        whileWaiting.compareAndSet(null, scanState());
        probeTaskRequests.fail(
            probeTaskRequests.requests().getFirst(),
            ItemFailureReason.SOURCE_INACCESSIBLE,
            probeClock.instant());
      });

      scan(operations);

      assertThat(whileWaiting).hasValue(new ScanState(LibraryStatus.SCANNING, 0));
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
    }

    @Test
    @DisplayName(
        "Should keep the operation stored when the server instance shuts down while a scan waits"
            + " for a probe")
    void shouldKeepTheOperationStoredWhenTheServerInstanceShutsDownWhileAScanWaitsForAProbe()
        throws Exception {
      saveMatchedMediaFile(createMovieFile(createRootLibraryDirectory(), "Held", "Held.mkv"));
      probeTaskRequests.dispatchWith(_ -> {});
      probeCheckSleeper.onSleep(_ -> probeAttemptEnds.onContextClosed());

      LibraryOperationExecutionResult result;
      try (var scan = BoundedTask.start(() -> operations.scanLibrary(savedLibraryId))) {
        result = scan.await(SCAN_BOUND);
      }

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Interrupted());
      assertThat(probeCheckSleeper.sleeps()).hasSize(1);
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.SCANNING);
      assertThat(
              libraryOperations.findLibraryOperation(
                  operations.scheduling().scheduledExecutions().getLast()))
          .isPresent();
      assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).isEmpty();
    }

    @Test
    @DisplayName(
        "Should keep the operation stored when the server instance shuts down while a scan waits"
            + " for a probe and the next read of probes fails")
    void
        shouldKeepTheOperationStoredWhenTheServerInstanceShutsDownWhileAScanWaitsForAProbeAndTheNextReadOfProbesFails()
            throws Exception {
      saveMatchedMediaFile(createMovieFile(createRootLibraryDirectory(), "Held", "Held.mkv"));
      probeTaskRequests.dispatchWith(_ -> {});
      probeCheckSleeper.onSleep(_ -> {
        probeOutcomes.failProbeStateReadsWith(
            new DataAccessResourceFailureException("The connection pool is closed"));
        probeAttemptEnds.onContextClosed();
      });

      LibraryOperationExecutionResult result;
      try (var scan = BoundedTask.start(() -> operations.scanLibrary(savedLibraryId))) {
        result = scan.await(SCAN_BOUND);
      }

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Interrupted());
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.SCANNING);
      assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).isEmpty();
    }

    @Test
    @DisplayName(
        "Should keep the operation stored when the server instance shuts down during a read that"
            + " finds a probe pending and the next stop lookup would fail")
    void
        shouldKeepTheOperationStoredWhenTheServerInstanceShutsDownDuringAReadThatFindsAProbePendingAndTheNextStopLookupWouldFail()
            throws Exception {
      saveMatchedMediaFile(createMovieFile(createRootLibraryDirectory(), "Held", "Held.mkv"));
      probeTaskRequests.dispatchWith(_ -> {});
      probeOutcomes.runDuringProbeStateReads(() -> {
        libraryOperations.failStoredStopReadsWith(
            new DataAccessResourceFailureException("The connection pool is closed"));
        probeAttemptEnds.onContextClosed();
      });

      LibraryOperationExecutionResult result;
      try (var scan = BoundedTask.start(() -> operations.scanLibrary(savedLibraryId))) {
        result = scan.await(SCAN_BOUND);
      }

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Interrupted());
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.SCANNING);
      assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).isEmpty();
    }

    @Test
    @DisplayName("Should stay scanning when required artwork is not saved")
    void shouldStayScanningWhenRequiredArtworkIsNotSaved() throws Exception {
      createMovieFile(createRootLibraryDirectory(), "About Time", "About Time (2013).mkv");
      var downloader = new GatedImageDownloader(createTestImage(600, 900));
      downloader.holdPathsStartingWith("/poster");
      var imageRepository = new FakeImageRepository();
      var service =
          libraryManagementServiceWithArtwork(
              ArtworkFixture.builder()
                  .imageRepository(imageRepository)
                  .imageDownloader(downloader)
                  .build());
      matchMovieWithPoster("About Time");

      try (var scan =
          BoundedTask.start(() -> {
            service.scanLibrary(savedLibraryId);
            return !imageRepository.findAll().isEmpty();
          })) {
        downloader.awaitHeldDownloads(1, Duration.ofSeconds(5));
        downloader.releaseHeldDownloads();

        assertThat(scan.await(SCAN_BOUND)).as("poster saved when the scan returned").isTrue();
      } finally {
        downloader.releaseHeldDownloads();
      }

      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
    }

    @Test
    @DisplayName(
        "Should finish the scan healthy when a retried artwork step stores the result that failed"
            + " to save")
    void shouldFinishTheScanHealthyWhenARetriedArtworkStepStoresTheResultThatFailedToSave()
        throws Exception {
      createMovieFile(createRootLibraryDirectory(), "About Time", "About Time (2013).mkv");
      var itemResults = new FakeItemResultRepository();
      itemResults.failArtworkResultWritesWith(
          new DataAccessResourceFailureException("database unavailable"), 1);
      var imageDownloader = new FakeTmdbHttpService();
      imageDownloader.setImageData(createTestImage(600, 900));
      var retried =
          ArtworkFixture.builder()
              .itemResults(itemResults)
              .imageDownloader(imageDownloader)
              .build();
      var service = libraryManagementServiceWithArtwork(retried);
      matchMovieWithPoster("About Time");

      try (var scan = BoundedTask.start(() -> service.scanLibrary(savedLibraryId))) {
        retried.scheduling().awaitUnfinishedAttempt(SCAN_BOUND);
        assertThat(libraryStatus()).isEqualTo(LibraryStatus.SCANNING);

        retried.scheduling().runPendingSteps();

        scan.await(SCAN_BOUND);
      }

      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
      assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).hasSize(1);
    }

    @Test
    @DisplayName("Should become unhealthy when the statuses of the scanned files cannot be read")
    void shouldBecomeUnhealthyWhenTheStatusesOfTheScannedFilesCannotBeRead() throws Exception {
      var path =
          createMovieFile(createRootLibraryDirectory(), "About Time", "About Time (2013).mkv");
      saveMatchedMediaFile(path);
      beforeCountingFileStatuses =
          () -> {
            throw new DataAccessResourceFailureException("database unavailable");
          };

      operations.scanLibrary(savedLibraryId);

      assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
    }

    @Test
    @DisplayName(
        "Should end the scan unhealthy when the library folder empties after the file walk")
    void shouldEndTheScanUnhealthyWhenTheLibraryFolderEmptiesAfterTheFileWalk() throws Exception {
      var path =
          createMovieFile(createRootLibraryDirectory(), "About Time", "About Time (2013).mkv");
      saveMatchedMediaFile(path);
      beforeCountingFileStatuses = () -> deleteMovieFolder(path.getParent());

      operations.scanLibrary(savedLibraryId);

      assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
      assertThat(libraryOperations.libraryOperations()).isEmpty();
      assertThat(fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(path)))
          .isPresent();
      assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).hasSize(1);
      assertThat(folderCheckFailures("empty")).isEqualTo(1);
    }

    @Test
    @DisplayName(
        "Should end the scan unhealthy and remove no media file when the library folder empties"
            + " before the finishing step removes missing media files")
    void shouldEndTheScanUnhealthyAndRemoveNoMediaFileWhenTheLibraryFolderEmptiesBeforeRemoval()
        throws Exception {
      var path =
          createMovieFile(createRootLibraryDirectory(), "About Time", "About Time (2013).mkv");
      saveMatchedMediaFile(path);
      var emptyingRuns =
          serviceBuilder()
              .executionLibraryOperations(emptyingBeforeTheFinishingStep(path.getParent()))
              .build();

      var result = emptyingRuns.scanLibrary(savedLibraryId);

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Ended());
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
      assertThat(libraryOperations.libraryOperations()).isEmpty();
      assertThat(fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(path)))
          .isPresent();
      assertThat(folderCheckFailures("empty")).isEqualTo(1);
    }

    @Test
    @DisplayName(
        "Should end the scan unhealthy and remove no media file when the library folder check"
            + " before the removal cannot read the recorded files")
    void shouldEndTheScanUnhealthyAndRemoveNoMediaFileWhenTheFolderCheckCannotReadTheRecordedFiles()
        throws Exception {
      var path =
          createMovieFile(createRootLibraryDirectory(), "About Time", "About Time (2013).mkv");
      saveMatchedMediaFile(path);
      var unreadableRecordedFiles =
          new FakeMediaFileRepository() {
            @Override
            public boolean existsByLibraryId(UUID libraryId) {
              throw new DataAccessResourceFailureException("simulated connection loss");
            }
          };
      var runs =
          serviceBuilder()
              .executionLibraryOperations(emptyingBeforeTheFinishingStep(path.getParent()))
              .libraryFolderCheck(
                  LibraryFolderCheck.builder()
                      .fileSystem(fileSystem)
                      .mediaFileRepository(unreadableRecordedFiles)
                      .meterRegistry(meterRegistry)
                      .mediaRoot(mediaRootOn(fileSystem))
                      .build())
              .build();

      var result = runs.scanLibrary(savedLibraryId);

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Ended());
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
      assertThat(libraryOperations.libraryOperations()).isEmpty();
      assertThat(fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(path)))
          .isPresent();
    }

    // Empties the movie folder when the finishing step shares the operation's row, after the
    // scan's own folder check found the folder scannable.
    private FakeLibraryOperationRepository emptyingBeforeTheFinishingStep(Path movieFolder) {
      return new FakeLibraryOperationRepository(fakeLibraryRepository) {
        @Override
        public Optional<LibraryOperation> findLibraryOperation(UUID id) {
          return libraryOperations.findLibraryOperation(id);
        }

        @Override
        public boolean tryLockLibraryOperation(UUID id) {
          deleteMovieFolder(movieFolder);
          return libraryOperations.tryLockLibraryOperation(id);
        }

        @Override
        public Optional<LibraryOperationConclusion> tryEndLibraryOperation(
            LibraryOperationEnd end) {
          return libraryOperations.tryEndLibraryOperation(end);
        }
      };
    }

    private static void deleteMovieFolder(Path movieFolder) {
      try (var entries = Files.list(movieFolder)) {
        for (var entry : entries.toList()) {
          Files.delete(entry);
        }

        Files.delete(movieFolder);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    private void scan(OperationRunner service) throws Exception {
      BoundedTask.runWithin(SCAN_BOUND, () -> service.scanLibrary(savedLibraryId));
    }

    private ScanState scanState() {
      return new ScanState(
          libraryStatus(), capturingEventPublisher.getEventsOfType(ScanEndedEvent.class).size());
    }
  }

  @Nested
  @DisplayName("Scan admission")
  class ScanAdmissionTests {

    @Test
    @DisplayName(
        "Should return every admission when file tasks match, skip a matched file, record a"
            + " failure, time out and throw")
    void shouldReturnEveryAdmissionWhenFileTasksMatchSkipAMatchedFileRecordAFailureTimeOutAndThrow()
        throws Exception {
      var root = createRootLibraryDirectory();
      createMovieFile(root, "A Alpha", "Alpha (2001).mkv");
      saveMatchedMediaFile(createMovieFile(root, "B Bravo", "Bravo (2002).mkv"));
      createMovieFile(root, "C Charlie", "Charlie (2003).mkv");
      createMovieFile(root, "D Delta", "Delta (2004).mkv");
      createMovieFile(root, "E Echo", "Echo (2005).mkv");
      beforeSavingMediaFile =
          mediaFile -> {
            if (mediaFile.getFilename().startsWith("Echo")) {
              throw new DataAccessResourceFailureException("simulated media file failure");
            }
          };
      tmdbMovieProvider.answerSearchesWith(parsedFile ->
          switch (parsedFile.title()) {
            case "Alpha" -> foundMovie("Alpha");
            case "Delta" ->
                new TemporarilyUnavailable(new HttpTimeoutException("search timed out"));
            default -> new NotFound();
          });
      tmdbMovieProvider.returnMetadata(movieMetadata("Alpha"));

      scan();

      assertThat(scanAdmissions()).isEqualTo(5);
      assertThat(scanReports("latency")).isEqualTo(2);
      assertThat(scanReports("ignored")).isEqualTo(2);
      assertThat(scanReports("drop")).isEqualTo(1);
      assertThat(meterRegistry.find("streamarr.library.admission.in_flight").gauges()).isEmpty();
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
    }

    @Test
    @DisplayName("Should admit no further file and finish admitted files when a file task throws")
    void shouldAdmitNoFurtherFileAndFinishAdmittedFilesWhenAFileTaskThrows() throws Exception {
      var root = createRootLibraryDirectory();
      var heldPath = createMovieFile(root, "A Held", "Held (2001).mkv");
      createMovieFile(root, "B Failing", "Failing (2002).mkv");
      var neverPath = createMovieFile(root, "C Never", "Never (2003).mkv");
      var admissions = new FixedLimitAdmissions(2);
      var heldSearching = new CountDownLatch(1);
      var releaseHeld = new CountDownLatch(1);
      tmdbMovieProvider.answerSearchesWith(parsedFile -> {
        if (parsedFile.title().equals("Held")) {
          heldSearching.countDown();
          assertThat(releaseHeld.await(5, TimeUnit.SECONDS)).isTrue();
          return new NotFound();
        }

        assertThat(heldSearching.await(5, TimeUnit.SECONDS)).isTrue();
        throw new IllegalStateException("simulated search failure");
      });
      var service =
          serviceBuilder()
              .libraryFileWalk(
                  fileWalkBuilder().libraryOperationAdmissions(admissionsWith(admissions)).build())
              .build();

      try (var scan = BoundedTask.start(() -> service.scanLibrary(savedLibraryId))) {
        admissions.awaitReports(1, SCAN_BOUND);
        releaseHeld.countDown();
        scan.await(SCAN_BOUND);
      } finally {
        releaseHeld.countDown();
      }

      assertThat(mediaFileStatus(heldPath)).isEqualTo(MediaFileStatus.METADATA_NOT_FOUND);
      assertThat(fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(neverPath)))
          .isEmpty();
      assertThat(scanAdmissions()).isEqualTo(2);
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
    }

    @Test
    @DisplayName("Should finish the scan healthy when a file task records a matching failure")
    void shouldFinishTheScanHealthyWhenAFileTaskRecordsAMatchingFailure() throws Exception {
      var path = createMovieFile(createRootLibraryDirectory(), "Unknown", "Unknown (2001).mkv");
      tmdbMovieProvider.returnFromSearches(new NotFound());

      scan();

      assertThat(mediaFileStatus(path)).isEqualTo(MediaFileStatus.METADATA_NOT_FOUND);
      assertThat(scanReports("latency")).isEqualTo(1);
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
    }

    @Test
    @DisplayName("Should admit no task for a file with an unsupported extension")
    void shouldAdmitNoTaskForAFileWithAnUnsupportedExtension() throws Exception {
      var root = createRootLibraryDirectory();
      createMovieFile(root, "Notes", "notes.txt");
      saveMatchedMediaFile(createMovieFile(root, "Matched", "Matched (2001).mkv"));

      scan();

      assertThat(scanAdmissions()).isEqualTo(1);
      assertThat(allScanReports()).isEqualTo(1);
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
    }

    @Test
    @DisplayName("Should report an already matched file as ignored without reading artwork results")
    void shouldReportAnAlreadyMatchedFileAsIgnoredWithoutReadingArtworkResults() throws Exception {
      saveMatchedMediaFile(
          createMovieFile(createRootLibraryDirectory(), "Matched", "Matched (2001).mkv"));

      scan();

      assertThat(scanReports("ignored")).isEqualTo(1);
      assertThat(allScanReports()).isEqualTo(1);
      assertThat(artwork.requests().completionEvidenceReads()).isZero();
    }

    @Test
    @DisplayName(
        "Should report one ignored file without side effects when a scan finds another library's"
            + " file")
    void shouldReportOneIgnoredFileWithoutSideEffectsWhenScanFindsAnotherLibrarysFile()
        throws Exception {
      var path = createMovieFile(createRootLibraryDirectory(), "Foreign", "Foreign (2001).mkv");
      var owner = UUID.randomUUID();
      var file =
          fakeMediaFileRepository.save(
              MediaFile.builder()
                  .libraryId(owner)
                  .filepathUri(FilepathCodec.encode(path))
                  .filename("Original name.mkv")
                  .status(MediaFileStatus.ENRICHMENT_FAILED)
                  .failureReason(ItemFailureReason.TEMPORARY)
                  .build());

      scan();

      assertThat(scanReports("ignored")).isEqualTo(1);
      assertThat(allScanReports()).isEqualTo(1);
      assertThat(fakeMediaFileRepository.findById(file.getId()))
          .get()
          .extracting(
              MediaFile::getLibraryId,
              MediaFile::getFilename,
              MediaFile::getStatus,
              MediaFile::getFailureReason)
          .containsExactly(
              owner,
              "Original name.mkv",
              MediaFileStatus.ENRICHMENT_FAILED,
              ItemFailureReason.TEMPORARY);
      assertThat(probeTaskRequests.requests()).isEmpty();
      assertThat(probeOutcomes.findByMediaFileId(file.getId())).isEmpty();
      assertThat(fakeMovieRepository.findAll()).isEmpty();
      assertThat(artwork.requests().requests()).isEmpty();
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
    }

    @Test
    @DisplayName("Should hold a file task's admission until its poster result is recorded")
    void shouldHoldAFileTasksAdmissionUntilItsPosterResultIsRecorded() throws Exception {
      createMovieFile(createRootLibraryDirectory(), "About Time", "About Time (2013).mkv");
      var resultCheckSleeper = new CountingSleeper();
      var imageDownloader = new FakeTmdbHttpService();
      imageDownloader.setImageData(createTestImage(600, 900));
      var heldArtwork =
          ArtworkFixture.builder()
              .imageDownloader(imageDownloader)
              .sleeper(resultCheckSleeper)
              .build();
      heldArtwork.scheduling().holdScheduledSteps();
      var inFlightWhilePosterPending = new AtomicReference<Double>();
      resultCheckSleeper.onSleep(_ -> {
        inFlightWhilePosterPending.compareAndSet(null, scanTasksInFlight());
        heldArtwork.scheduling().runPendingSteps();
      });
      // The gauge also counts the admission that the walk holds while it looks for the next file.
      // With a limit of one, the walk gets none until the file's task returns its own.
      var service = libraryManagementServiceWithArtwork(heldArtwork, new FixedLimitAdmissions(1));
      matchMovieWithPoster("About Time");

      BoundedTask.runWithin(SCAN_BOUND, () -> service.scanLibrary(savedLibraryId));

      assertThat(inFlightWhilePosterPending).hasValue(1.0);
      assertThat(heldArtwork.scheduling().pendingTargets()).isEmpty();
      assertThat(scanReports("latency")).isEqualTo(1);
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
    }

    @Test
    @DisplayName(
        "Should match every file and finish healthy when a file task cannot read its artwork"
            + " results")
    void shouldMatchEveryFileAndFinishHealthyWhenAFileTaskCannotReadItsArtworkResults()
        throws Exception {
      var root = createRootLibraryDirectory();
      var firstPath = createMovieFile(root, "A First", "About Time (2013).mkv");
      var secondPath = createMovieFile(root, "B Second", "About Time (2013) Remux.mkv");
      var imageDownloader = new FakeTmdbHttpService();
      imageDownloader.setImageData(createTestImage(600, 900));
      var posterArtwork = ArtworkFixture.builder().imageDownloader(imageDownloader).build();
      posterArtwork
          .requests()
          .failNextCompletionEvidenceReadWith(
              new CannotGetJdbcConnectionException(
                  "simulated pool timeout",
                  new SQLTransientConnectionException("connection not available")));
      var service = libraryManagementServiceWithArtwork(posterArtwork);
      matchMovieWithPoster("About Time");

      BoundedTask.runWithin(SCAN_BOUND, () -> service.scanLibrary(savedLibraryId));

      assertThat(mediaFileStatus(firstPath)).isEqualTo(MediaFileStatus.MATCHED);
      assertThat(mediaFileStatus(secondPath)).isEqualTo(MediaFileStatus.MATCHED);
      assertThat(scanReports("drop")).isEqualTo(1);
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
    }

    private double scanTasksInFlight() {
      return meterRegistry
          .get("streamarr.library.admission.in_flight")
          .tag("operation", "scan")
          .gauge()
          .value();
    }

    private void scan() throws Exception {
      BoundedTask.runWithin(SCAN_BOUND, () -> operations.scanLibrary(savedLibraryId));
    }

    private MediaFileStatus mediaFileStatus(Path path) {
      return fakeMediaFileRepository
          .findFirstByFilepathUri(FilepathCodec.encode(path))
          .orElseThrow()
          .getStatus();
    }

    private static Found foundMovie(String title) {
      return new Found(
          RemoteSearchResult.builder()
              .title(title)
              .externalId(title.toLowerCase())
              .externalSourceType(ExternalSourceType.TMDB)
              .build());
    }

    private static MetadataFetchOutcome<MetadataResult<Movie>> movieMetadata(String title) {
      return new MetadataFetchOutcome.Found<>(
          MetadataFixture.<Movie>metadataResultBuilder()
              .entity(Movie.builder().title(title).titleSort(title).build())
              .build());
    }
  }

  // Jimfs lists a folder's entries in name order, so the walk meets the soft link before the
  // movie, which the real file system does not promise.
  @Test
  @DisplayName(
      "Should create no media file after a skipped file save finds the scan's library operation"
          + " ended")
  void shouldCreateNoMediaFileAfterASkippedFileSaveFindsTheScansLibraryOperationEnded()
      throws Exception {
    var rootPath = createRootLibraryDirectory();
    Files.createSymbolicLink(
        rootPath.resolve("A (2002).mkv"), fileSystem.getPath("/elsewhere/A (2002).mkv"));
    createMovieFile(rootPath, "B (2003)", "B (2003).mkv");
    skippedFiles.runBeforeEachSave(this::endTheRunningScan);

    BoundedTask.runWithin(SCAN_BOUND, () -> operations.scanLibrary(savedLibraryId));

    assertThat(fakeMediaFileRepository.findByLibraryId(savedLibraryId)).isEmpty();
  }

  @Nested
  @DisplayName("Unsupported And Unreadable File Tests")
  class UnsupportedAndUnreadableFileTests {

    @Test
    @DisplayName(
        "Should save a skipped file for a file with an unsupported extension when a scan finds one")
    void shouldSaveASkippedFileForAFileWithAnUnsupportedExtensionWhenAScanFindsOne()
        throws Exception {
      var root = createRootLibraryDirectory();
      var movie = createMovieFile(root, "About Time", "About Time (2013).mkv");
      var unsupported = movie.resolveSibling("About Time (2013).iso");
      Files.createFile(unsupported);

      scan(operations);

      assertThat(skippedFiles.skippedFilesOf(savedLibraryId))
          .containsExactly(
              skipped(operations, unsupported, SkippedFileReason.UNSUPPORTED_FILE_TYPE));
      assertThat(fakeMediaFileRepository.findByLibraryId(savedLibraryId))
          .extracting(MediaFile::getFilepathUri)
          .containsExactly(FilepathCodec.encode(movie));
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
    }

    @Test
    @DisplayName(
        "Should save no skipped file for a file the ignore list ignores when a scan finds it")
    void shouldSaveNoSkippedFileForAFileTheIgnoreListIgnoresWhenAScanFindsIt() throws Exception {
      var movie =
          createMovieFile(createRootLibraryDirectory(), "About Time", "About Time (2013).mkv");
      for (var name : List.of("About Time (2013).nfo", ".DS_Store", "._About Time (2013).mkv")) {
        Files.createFile(movie.resolveSibling(name));
      }

      scan(operations);

      assertThat(skippedFiles.skippedFilesOf(savedLibraryId)).isEmpty();
    }

    // Jimfs lists a folder's entries in name order, so the stop is stored while the first file is
    // saved.
    @Test
    @DisplayName(
        "Should save no further skipped file when a stop is stored while an unsupported file is"
            + " saved")
    void shouldSaveNoFurtherSkippedFileWhenAStopIsStoredWhileAnUnsupportedFileIsSaved()
        throws Exception {
      var root = createRootLibraryDirectory();
      for (var name : List.of("A (2002).iso", "B (2002).iso", "C (2002).iso")) {
        Files.createFile(root.resolve(name));
      }

      var stopped = new AtomicBoolean();
      skippedFiles.runBeforeEachSave(() -> {
        if (stopped.compareAndSet(false, true)) {
          assertThat(operations.service().stopLibraryScan(identity, savedLibraryId))
              .isInstanceOf(Outcome.Accepted.class);
        }
      });

      scan(operations);

      assertThat(skippedFiles.skippedFilesOf(savedLibraryId))
          .extracting(SkippedFile::filepathUri)
          .containsExactly(FilepathCodec.encodeEntry(root.resolve("A (2002).iso")));
    }

    @Test
    @DisplayName(
        "Should save a skipped file for an entry whose attributes cannot be read when a scan"
            + " reaches it")
    void shouldSaveASkippedFileForAnEntryWhoseAttributesCannotBeReadWhenAScanReachesIt()
        throws Exception {
      var root = createRootLibraryDirectory();
      var movie = createMovieFile(root, "About Time", "About Time (2013).mkv");
      var locked = createMovieFile(root, "Locked", "Locked (2004).mkv");
      var runner =
          serviceWith(
              ThrowingFileSystemWrapper.failingLaterAttributeReadsOf(
                  fileSystem,
                  "Locked (2004).mkv",
                  () -> new AccessDeniedException(locked.toString())));

      scan(runner);

      assertThat(skippedFiles.skippedFilesOf(savedLibraryId))
          .containsExactly(skipped(runner, locked, SkippedFileReason.UNREADABLE));
      assertThat(fakeMediaFileRepository.findByLibraryId(savedLibraryId))
          .extracting(MediaFile::getFilepathUri)
          .containsExactly(FilepathCodec.encode(movie));
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
    }

    @Test
    @DisplayName(
        "Should save a skipped file for an unreadable entry when the ignore list would drop its"
            + " name")
    void shouldSaveASkippedFileForAnUnreadableEntryWhenTheIgnoreListWouldDropItsName()
        throws Exception {
      var movie =
          createMovieFile(createRootLibraryDirectory(), "About Time", "About Time (2013).mkv");
      var locked = Files.createFile(movie.resolveSibling("About Time (2013).nfo"));
      var runner =
          serviceWith(
              ThrowingFileSystemWrapper.failingLaterAttributeReadsOf(
                  fileSystem,
                  "About Time (2013).nfo",
                  () -> new AccessDeniedException(locked.toString())));

      scan(runner);

      assertThat(skippedFiles.skippedFilesOf(savedLibraryId))
          .containsExactly(skipped(runner, locked, SkippedFileReason.UNREADABLE));
    }

    @Test
    @DisplayName("Should save no skipped file for an entry that disappears while a scan reads it")
    void shouldSaveNoSkippedFileForAnEntryThatDisappearsWhileAScanReadsIt() throws Exception {
      var gone = createMovieFile(createRootLibraryDirectory(), "Gone", "Gone (2004).mkv");
      var runner =
          serviceWith(
              ThrowingFileSystemWrapper.failingLaterAttributeReadsOf(
                  fileSystem, "Gone (2004).mkv", () -> new NoSuchFileException(gone.toString())));

      scan(runner);

      assertThat(skippedFiles.skippedFilesOf(savedLibraryId)).isEmpty();
      assertThat(fakeMediaFileRepository.findByLibraryId(savedLibraryId)).isEmpty();
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
    }

    private SkippedFile skipped(OperationRunner runner, Path path, SkippedFileReason reason) {
      return SkippedFile.builder()
          .libraryId(savedLibraryId)
          .libraryOperationId(runner.scheduling().scheduledExecutions().getLast())
          .filepathUri(FilepathCodec.encodeEntry(path))
          .reason(reason)
          .build();
    }

    private void scan(OperationRunner runner) throws Exception {
      BoundedTask.runWithin(SCAN_BOUND, () -> runner.scanLibrary(savedLibraryId));
    }
  }

  @Nested
  @DisplayName("Soft Link Tests")
  class SoftLinkTests {

    // Jimfs diverges from the JDK's path semantics, so these tests use the real file system.
    @TempDir Path media;

    private Path libraryFolder;
    private Path elsewhere;
    private OperationRunner runner;

    @BeforeEach
    void placeTheLibraryInARealFolder() throws IOException {
      libraryFolder = Files.createDirectory(media.resolve("library"));
      elsewhere = Files.createDirectory(media.resolve("elsewhere"));
      var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
      library.setFilepathUri(FilepathCodec.encode(libraryFolder));
      fakeLibraryRepository.save(library);
      runner = serviceBuilder().libraryFileSystem(FileSystems.getDefault()).build();
    }

    @Test
    @DisplayName("Should create no media file for a soft link when a scan finds one")
    void shouldCreateNoMediaFileForASoftLinkWhenAScanFindsOne() throws Exception {
      var real = createMovieFile(libraryFolder, "Real (2001)", "Real (2001).mkv");
      var target = Files.createFile(elsewhere.resolve("Linked (2002).mkv"));
      var movieFolder = Files.createDirectory(libraryFolder.resolve("Linked (2002)"));
      Files.createSymbolicLink(movieFolder.resolve("Linked (2002).mkv"), target);

      scan();

      assertThat(fakeMediaFileRepository.findByLibraryId(savedLibraryId))
          .extracting(MediaFile::getFilepathUri)
          .containsExactly(FilepathCodec.encode(real));
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
    }

    @Test
    @DisplayName("Should create a media file for a hard link when a scan finds one")
    void shouldCreateAMediaFileForAHardLinkWhenAScanFindsOne() throws Exception {
      var target = Files.createFile(elsewhere.resolve("Hard (2003).mkv"));
      var movieFolder = Files.createDirectory(libraryFolder.resolve("Hard (2003)"));
      var hardLink = Files.createLink(movieFolder.resolve("Hard (2003).mkv"), target);

      scan();

      assertThat(fakeMediaFileRepository.findByLibraryId(savedLibraryId))
          .extracting(MediaFile::getFilepathUri)
          .containsExactly(FilepathCodec.encode(hardLink));
    }

    @Test
    @DisplayName("Should save a skipped file for each soft link when a scan finds soft links")
    void shouldSaveASkippedFileForEachSoftLinkWhenAScanFindsSoftLinks() throws Exception {
      var fileTarget = Files.createFile(elsewhere.resolve("File (2002).mkv"));
      var fileLink =
          Files.createSymbolicLink(
              Files.createDirectory(libraryFolder.resolve("File (2002)"))
                  .resolve("File (2002).mkv"),
              fileTarget);
      var folderTarget = Files.createDirectory(elsewhere.resolve("Folder (2003)"));
      Files.createFile(folderTarget.resolve("Folder (2003).mkv"));
      var folderLink =
          Files.createSymbolicLink(libraryFolder.resolve("Folder (2003)"), folderTarget);
      var brokenLink =
          Files.createSymbolicLink(
              libraryFolder.resolve("Broken (2004).mkv"), elsewhere.resolve("missing.mkv"));

      scan();

      var scanId = runner.scheduling().scheduledExecutions().getLast();
      assertThat(skippedFiles.skippedFilesOf(savedLibraryId))
          .containsExactlyInAnyOrder(
              softLink(scanId, brokenLink),
              softLink(scanId, fileLink),
              softLink(scanId, folderLink));
      assertThat(fakeMediaFileRepository.findByLibraryId(savedLibraryId)).isEmpty();
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
    }

    @Test
    @DisplayName(
        "Should save a skipped file for a soft link with an ignored name when a scan finds one")
    void shouldSaveASkippedFileForASoftLinkWithAnIgnoredNameWhenAScanFindsOne() throws Exception {
      var subtitles = Files.createFile(elsewhere.resolve("Real (2001).srt"));
      var movie = createMovieFile(libraryFolder, "Real (2001)", "Real (2001).mkv");
      var link = Files.createSymbolicLink(movie.resolveSibling("Real (2001).srt"), subtitles);

      scan();

      var scanId = runner.scheduling().scheduledExecutions().getLast();
      assertThat(skippedFiles.skippedFilesOf(savedLibraryId))
          .containsExactly(softLink(scanId, link));
      assertThat(fakeMediaFileRepository.findByLibraryId(savedLibraryId))
          .extracting(MediaFile::getFilepathUri)
          .containsExactly(FilepathCodec.encode(movie));
    }

    @Test
    @DisplayName(
        "Should keep only the latest scan's skipped files when the library is scanned again")
    void shouldKeepOnlyTheLatestScansSkippedFilesWhenTheLibraryIsScannedAgain() throws Exception {
      var target = Files.createFile(elsewhere.resolve("Linked (2002).mkv"));
      var firstLink = Files.createSymbolicLink(libraryFolder.resolve("First (2002).mkv"), target);
      scan();
      Files.delete(firstLink);
      var secondLink = Files.createSymbolicLink(libraryFolder.resolve("Second (2002).mkv"), target);

      scan();

      var secondScanId = runner.scheduling().scheduledExecutions().getLast();
      assertThat(skippedFiles.skippedFilesOf(savedLibraryId))
          .containsExactly(softLink(secondScanId, secondLink));
    }

    @Test
    @DisplayName(
        "Should end the scan unhealthy and walk nothing when the library folder is a soft link")
    void shouldEndTheScanUnhealthyAndWalkNothingWhenTheLibraryFolderIsASoftLink() throws Exception {
      createMovieFile(elsewhere, "Real (2001)", "Real (2001).mkv");
      var linkedFolder = Files.createSymbolicLink(media.resolve("linked-library"), elsewhere);
      var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
      library.setFilepathUri(FilepathCodec.encode(linkedFolder));
      fakeLibraryRepository.save(library);

      scan();

      assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
      assertThat(folderCheckFailures("soft_link")).isEqualTo(1);
      assertThat(skippedFiles.skippedFilesOf(savedLibraryId)).isEmpty();
      assertThat(fakeMediaFileRepository.findByLibraryId(savedLibraryId)).isEmpty();
    }

    @Test
    @DisplayName(
        "Should keep a soft link's filepath when the folder it points at disappears between scans")
    void shouldKeepASoftLinksFilepathWhenTheFolderItPointsAtDisappearsBetweenScans()
        throws Exception {
      var target = Files.createDirectory(elsewhere.resolve("Folder (2003)"));
      Files.createSymbolicLink(libraryFolder.resolve("Folder (2003)"), target);
      scan();
      var firstScan = skippedFiles.skippedFilesOf(savedLibraryId);
      Files.delete(target);

      scan();

      assertThat(skippedFiles.skippedFilesOf(savedLibraryId))
          .extracting(SkippedFile::filepathUri)
          .containsExactlyElementsOf(firstScan.stream().map(SkippedFile::filepathUri).toList())
          .singleElement(InstanceOfAssertFactories.STRING)
          .doesNotEndWith("/");
    }

    @Test
    @DisplayName("Should save no further skipped file when a stop is stored while one is saved")
    void shouldSaveNoFurtherSkippedFileWhenAStopIsStoredWhileOneIsSaved() throws Exception {
      var target = Files.createFile(elsewhere.resolve("Linked (2002).mkv"));
      for (var name : List.of("A (2002).mkv", "B (2002).mkv", "C (2002).mkv")) {
        Files.createSymbolicLink(libraryFolder.resolve(name), target);
      }

      var stopped = new AtomicBoolean();
      skippedFiles.runBeforeEachSave(() -> {
        if (stopped.compareAndSet(false, true)) {
          assertThat(runner.service().stopLibraryScan(identity, savedLibraryId))
              .isInstanceOf(Outcome.Accepted.class);
        }
      });

      scan();

      assertThat(skippedFiles.skippedFilesOf(savedLibraryId)).hasSize(1);
      assertThat(
              meterRegistry
                  .get("streamarr.library.operations.duration")
                  .tag("kind", LibraryOperationKind.SCAN.tagValue())
                  .tag("conclusion", "stopped")
                  .timer()
                  .count())
          .isOne();
    }

    @Test
    @DisplayName(
        "Should save no further skipped file when another execution ends the scan's library"
            + " operation while one is saved")
    void shouldSaveNoFurtherSkippedFileWhenAnotherExecutionEndsTheScansLibraryOperation()
        throws Exception {
      var target = Files.createFile(elsewhere.resolve("Linked (2002).mkv"));
      for (var name : List.of("A (2002).mkv", "B (2002).mkv", "C (2002).mkv")) {
        Files.createSymbolicLink(libraryFolder.resolve(name), target);
      }

      var saveAttempts = new AtomicInteger();
      skippedFiles.runBeforeEachSave(() -> {
        if (saveAttempts.getAndIncrement() == 0) {
          endTheRunningScan();
        }
      });

      scan();

      assertThat(saveAttempts).hasValue(1);
      assertThat(skippedFiles.skippedFilesOf(savedLibraryId)).isEmpty();
    }

    @Test
    @DisplayName("Should end the scan unhealthy when a skipped file cannot be saved")
    void shouldEndTheScanUnhealthyWhenASkippedFileCannotBeSaved() throws Exception {
      var target = Files.createFile(elsewhere.resolve("Linked (2002).mkv"));
      Files.createSymbolicLink(libraryFolder.resolve("Linked (2002).mkv"), target);
      skippedFiles.failSavesWith(new IllegalStateException("Simulated database outage"));

      scan();

      assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
      assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).hasSize(1);
    }

    private SkippedFile softLink(UUID scanId, Path link) {
      return SkippedFile.builder()
          .libraryId(savedLibraryId)
          .libraryOperationId(scanId)
          .filepathUri(FilepathCodec.encodeEntry(link))
          .reason(SkippedFileReason.SOFT_LINK)
          .build();
    }

    private void scan() throws Exception {
      BoundedTask.runWithin(SCAN_BOUND, () -> runner.scanLibrary(savedLibraryId));
    }
  }

  // Another execution of the running scan ends the scan's library operation.
  private void endTheRunningScan() {
    var runningScan = libraryOperations.operationFor(savedLibraryId).orElseThrow();
    assertThat(
            libraryOperations.tryEndLibraryOperation(
                LibraryOperationEnd.builder()
                    .libraryOperationId(runningScan.id())
                    .conclusion(LibraryOperationConclusion.FINISHED)
                    .endedAt(Instant.now())
                    .build()))
        .isPresent();
  }

  private void matchMovieWithPoster(String title) {
    tmdbMovieProvider.returnFromSearches(
        new Found(
            RemoteSearchResult.builder()
                .title(title)
                .externalId("123")
                .externalSourceType(ExternalSourceType.TMDB)
                .build()));
    tmdbMovieProvider.returnMetadata(
        new MetadataFetchOutcome.Found<>(
            MetadataFixture.<Movie>metadataResultBuilder()
                .entity(Movie.builder().title(title).titleSort(title).build())
                .imageSources(List.of(new TmdbImageSource(ImageType.POSTER, "/poster.jpg")))
                .build()));
  }

  private record ScanState(LibraryStatus status, int endedScans) {}

  private LibraryStatus libraryStatus() {
    return fakeLibraryRepository.findById(savedLibraryId).orElseThrow().getStatus();
  }

  private OperationRunner libraryManagementServiceWithArtwork(ArtworkFixture artwork) {
    return libraryManagementServiceWithArtwork(artwork, new AdaptiveAdmissions());
  }

  private OperationRunner libraryManagementServiceWithArtwork(
      ArtworkFixture artwork, AdaptiveAdmissions admissions) {
    var artworkMovieService =
        MovieService.builder()
            .movieRepository(fakeMovieRepository)
            .creditService(creditService)
            .artworkRequestService(artwork.artworkRequestService())
            .events(_ -> {})
            .addedTimes(new AddedTimes(new FakeDeletedItemRepository(), new MutableClock()))
            .build();
    var artworkFileDiscoveryRuns = fileDiscoveryRunsWith(artwork);
    return serviceBuilder()
        .libraryFileWalk(
            fileWalkBuilder()
                .movieFileProcessor(
                    new MovieFileProcessor(
                        new DefaultVideoFileMetadataParser(new VideoExtensionValidator()),
                        new ExternalIdVideoFileMetadataParser(),
                        fakeMovieMetadataProviderResolver,
                        artworkMovieService,
                        fakeMediaFileRepository))
                .fileDiscoveryRuns(artworkFileDiscoveryRuns)
                .artworkRunWaiter(artwork.artworkRunWaiter())
                .libraryOperationAdmissions(admissionsWith(admissions))
                .build())
        .fileDiscoveryRuns(artworkFileDiscoveryRuns)
        .build();
  }

  private void saveMatchedMediaFile(Path path) {
    fakeMediaFileRepository.save(
        MediaFile.builder()
            .libraryId(savedLibraryId)
            .filepathUri(FilepathCodec.encode(path))
            .filename(path.getFileName().toString())
            .status(MediaFileStatus.MATCHED)
            .build());
  }

  private static void awaitEnqueueRelease(CountDownLatch release) {
    try {
      assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new AssertionError(exception);
    }
  }

  @Test
  @DisplayName(
      "Should match media file when provided a library containing a file with a supported"
          + " extension")
  void shouldMatchMediaFileWhenProvidedLibraryContainingSupportedMovie() throws IOException {
    var movieFolder = "About Time";
    var movieFilename = "About Time (2013).mkv";

    var rootPath = createRootLibraryDirectory();
    var moviePath = createMovieFile(rootPath, movieFolder, movieFilename);

    tmdbMovieProvider.returnFromSearches(
        new Found(
            RemoteSearchResult.builder()
                .title(movieFolder)
                .externalId("123")
                .externalSourceType(ExternalSourceType.TMDB)
                .build()));

    tmdbMovieProvider.returnMetadata(
        new MetadataFetchOutcome.Found<>(
            new MetadataResult<>(
                Movie.builder().title(movieFolder).build(), List.of(), Map.of(), Map.of())));

    operations.scanLibrary(savedLibraryId);

    var mediaFile = fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(moviePath));

    assertThat(mediaFile).isPresent();
    assertThat(mediaFile.get().getStatus()).isEqualTo(MediaFileStatus.MATCHED);
  }

  @ParameterizedTest(name = "Should match existing retryable media file when status is {0}")
  @EnumSource(
      value = MediaFileStatus.class,
      names = {"UNMATCHED", "METADATA_NOT_FOUND", "METADATA_UNAVAILABLE"})
  @DisplayName("Should match existing retryable media file when status is retryable")
  void shouldMatchExistingRetryableMediaFileWhenStatusIsRetryable(MediaFileStatus retryableStatus)
      throws IOException {
    var movieFolder = "About Time";
    var movieFilename = "About Time (2013).mkv";

    var rootPath = createRootLibraryDirectory();
    var moviePath = createMovieFile(rootPath, movieFolder, movieFilename);

    var mediaFileBeforeRefresh =
        fakeMediaFileRepository.save(
            MediaFile.builder()
                .libraryId(savedLibraryId)
                .filepathUri(FilepathCodec.encode(moviePath))
                .filename(movieFilename)
                .status(retryableStatus)
                .build());

    tmdbMovieProvider.returnFromSearches(
        new Found(RemoteSearchResult.builder().title(movieFolder).externalId("123").build()));

    tmdbMovieProvider.returnMetadata(
        new MetadataFetchOutcome.Found<>(
            new MetadataResult<>(Movie.builder().build(), List.of(), Map.of(), Map.of())));

    operations.scanLibrary(savedLibraryId);

    var mediaFileAfterRefresh =
        fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(moviePath));

    assertThat(mediaFileAfterRefresh).containsSame(mediaFileBeforeRefresh);
    assertThat(mediaFileAfterRefresh.get().getStatus()).isEqualTo(MediaFileStatus.MATCHED);
  }

  @Test
  @DisplayName("Should mark metadata unavailable when TMDB search is temporarily unavailable")
  void shouldMarkMetadataUnavailableWhenTmdbSearchIsTemporarilyUnavailable() throws IOException {
    var rootPath = createRootLibraryDirectory();
    var moviePath = createMovieFile(rootPath, "Cop Land", "Cop Land (1997).mkv");
    var timeout = new IOException("Connection timed out");

    tmdbMovieProvider.returnFromSearches(new TemporarilyUnavailable(timeout));

    operations.scanLibrary(savedLibraryId);

    assertThat(fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(moviePath)))
        .get()
        .extracting(MediaFile::getStatus)
        .isEqualTo(MediaFileStatus.METADATA_UNAVAILABLE);
  }

  @Test
  @DisplayName("Should not attempt cleanup when library path is inaccessible")
  void shouldNotAttemptCleanupWhenLibraryPathInaccessible() {
    var orphanedMediaFile =
        fakeMediaFileRepository.save(
            MediaFile.builder()
                .libraryId(savedLibraryId)
                .filepathUri("/library/nonexistent/movie.mkv")
                .filename("movie.mkv")
                .status(MediaFileStatus.MATCHED)
                .build());

    operations.scanLibrary(savedLibraryId);

    assertThat(fakeMediaFileRepository.findById(orphanedMediaFile.getId())).isPresent();
  }

  @Test
  @DisplayName(
      "Should skip processing when provided a library containing a system file with a valid"
          + " extension")
  void shouldSkipProcessingWhenGivenLibraryContainingSystemFile() throws IOException {
    var rootPath = createRootLibraryDirectory();
    var systemFilePath = createMovieFile(rootPath, "About Time", "._About Time (2013).mkv");

    operations.scanLibrary(savedLibraryId);

    var mediaFile =
        fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(systemFilePath));

    assertThat(mediaFile).isEmpty();
  }

  @Nested
  @DisplayName("Refresh Library Tests")
  class RefreshLibraryTests {

    @BeforeEach
    void createTheLibraryFolder() throws IOException {
      createRootLibraryDirectory();
    }

    @Test
    @DisplayName("Should transition library to HEALTHY when refresh succeeds")
    void shouldTransitionToHealthyWhenRefreshSucceeds() {
      operations.refreshLibrary(savedLibraryId);

      var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
      assertThat(library.getStatus()).isEqualTo(LibraryStatus.HEALTHY);
    }

    @Test
    @DisplayName("Should refresh metadata and propagate artwork mode when top-level refresh runs")
    void shouldRefreshMetadataAndPropagateArtworkModeWhenTopLevelRefreshRuns() {
      var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
      var movie =
          fakeMovieRepository.save(
              Movie.builder().title("Original").titleSort("original").library(library).build());
      var stored =
          fakeImageRepository.save(
              imageBuilder(movie.getId()).key("/poster.jpg").path("movie/poster").build());
      movie
          .getExternalIds()
          .add(
              ExternalIdentifier.builder()
                  .externalSourceType(ExternalSourceType.TMDB)
                  .externalId("27205")
                  .build());
      tmdbMovieProvider.returnMetadata(
          new MetadataFetchOutcome.Found<>(
              MetadataFixture.<Movie>metadataResultBuilder()
                  .entity(Movie.builder().title("Refreshed").titleSort("refreshed").build())
                  .imageSources(List.of(new TmdbImageSource(ImageType.POSTER, "/poster.jpg")))
                  .build()));
      var refreshService =
          LibraryRefreshService.builder()
              .seriesRepository(new FakeSeriesRepository())
              .movieRepository(fakeMovieRepository)
              .seriesService(seriesService)
              .movieService(movieService)
              .seriesMetadataProviderResolver(seriesMetadataProviderResolver)
              .movieMetadataProviderResolver(fakeMovieMetadataProviderResolver)
              .artworkRequestService(artworkRequestService)
              .artworkRunWaiter(artwork.artworkRunWaiter())
              .itemResults(new FakeItemResultRepository())
              .clock(Clock.systemUTC())
              .libraryOperationAdmissions(admissionsWith(new AdaptiveAdmissions()))
              .transactionTemplate(new TransactionTemplate(transactionManager))
              .build();
      var service = libraryManagementServiceWithRefreshService(refreshService);

      service.refreshLibrary(savedLibraryId, ImageRefreshMode.FORCE_REFRESH);

      assertThat(fakeMovieRepository.findById(movie.getId()).orElseThrow().getTitle())
          .isEqualTo("Refreshed");
      assertThat(fakeLibraryRepository.findById(savedLibraryId).orElseThrow().getStatus())
          .isEqualTo(LibraryStatus.HEALTHY);
      await()
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(() ->
              assertThat(
                      fakeImageRepository.findByEntityIdAndEntityType(
                          movie.getId(), ImageEntityType.MOVIE))
                  .extracting(Image::getId)
                  .isNotEmpty()
                  .doesNotContain(stored.getId()));
    }

    @Test
    @DisplayName("Should transition library to UNHEALTHY when refresh fails")
    void shouldTransitionToUnhealthyWhenRefreshFails() {
      libraryRefreshService.failWith(new RuntimeException("simulated refresh failure"));

      operations.refreshLibrary(savedLibraryId);

      var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
      assertThat(library.getStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
    }

    @Test
    @DisplayName("Should publish RefreshEndedEvent when refresh succeeds")
    void shouldPublishRefreshEndedEventWhenRefreshSucceeds() {
      operations.refreshLibrary(savedLibraryId);

      var events = capturingEventPublisher.getEventsOfType(RefreshEndedEvent.class);
      assertThat(events).hasSize(1);
      assertThat(events.getFirst().libraryId()).isEqualTo(savedLibraryId);
    }

    @Test
    @DisplayName("Should publish RefreshEndedEvent when refresh fails")
    void shouldPublishRefreshEndedEventWhenRefreshFails() {
      libraryRefreshService.failWith(new RuntimeException("simulated refresh failure"));

      operations.refreshLibrary(savedLibraryId);

      var events = capturingEventPublisher.getEventsOfType(RefreshEndedEvent.class);
      assertThat(events).hasSize(1);
      assertThat(events.getFirst().libraryId()).isEqualTo(savedLibraryId);
    }

    @Test
    @DisplayName("Should transition from UNHEALTHY to HEALTHY when refresh succeeds")
    void shouldTransitionFromUnhealthyToHealthyWhenRefreshSucceeds() {
      var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
      library.setStatus(LibraryStatus.UNHEALTHY);
      fakeLibraryRepository.save(library);

      operations.refreshLibrary(savedLibraryId);

      var updated = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
      assertThat(updated.getStatus()).isEqualTo(LibraryStatus.HEALTHY);
    }

    @Test
    @DisplayName("Should pass the operation's image refresh mode to the refresh")
    void shouldPassTheOperationsImageRefreshModeToTheRefresh() {
      operations.refreshLibrary(savedLibraryId, ImageRefreshMode.REFRESH_IF_CHANGED);

      assertThat(libraryRefreshService.imageRefreshMode())
          .isEqualTo(ImageRefreshMode.REFRESH_IF_CHANGED);
      assertThat(fakeLibraryRepository.findById(savedLibraryId).orElseThrow().getStatus())
          .isEqualTo(LibraryStatus.HEALTHY);
      assertThat(capturingEventPublisher.getEventsOfType(RefreshEndedEvent.class))
          .singleElement()
          .extracting(RefreshEndedEvent::libraryId)
          .isEqualTo(savedLibraryId);
    }
  }

  @Nested
  @DisplayName("Refresh Library Folder Check Tests")
  class RefreshLibraryFolderCheckTests {

    @Test
    @DisplayName(
        "Should end the refresh unhealthy and refresh nothing when the library folder is missing")
    void shouldEndTheRefreshUnhealthyAndRefreshNothingWhenTheLibraryFolderIsMissing() {
      var result = operations.refreshLibrary(savedLibraryId);

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Ended());
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
      assertThat(folderCheckFailures("missing")).isEqualTo(1);
      assertThat(libraryRefreshService.imageRefreshMode()).isNull();
      assertThat(capturingEventPublisher.getEventsOfType(RefreshEndedEvent.class))
          .containsExactly(new RefreshEndedEvent(savedLibraryId));
    }

    @Test
    @DisplayName(
        "Should check no library folder and return the library HEALTHY when the refresh execution"
            + " finds the stop already stored")
    void shouldCheckNoLibraryFolderAndReturnTheLibraryHealthyWhenTheRefreshFindsTheStopStored() {
      assertThat(
              operations
                  .service()
                  .startLibraryRefresh(identity, savedLibraryId, ImageRefreshMode.PRESERVE))
          .isInstanceOf(Outcome.Accepted.class);
      assertThat(operations.service().stopLibraryRefresh(identity, savedLibraryId))
          .isInstanceOf(Outcome.Accepted.class);

      var result =
          operations
              .execution()
              .execute(operations.scheduling().scheduledExecutions().getLast(), NOT_SHUTTING_DOWN);

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Ended());
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
      assertThat(meterRegistry.find(LibraryFolderCheck.FAILURES_METRIC).counters()).isEmpty();
    }
  }

  @Nested
  @DisplayName("Library Status Change Tests")
  class LibraryStatusChangeTests {

    private final StatusObservingEventPublisher statusObserver =
        new StatusObservingEventPublisher(fakeLibraryRepository);
    private final OperationRunner service = serviceBuilder().eventPublisher(statusObserver).build();

    @Test
    @DisplayName("Should publish a status change after each saved status when a scan succeeds")
    void shouldPublishStatusChangeAfterEachSavedStatusWhenScanSucceeds() throws IOException {
      createRootLibraryDirectory();

      service.scanLibrary(savedLibraryId);

      assertThat(statusObserver.observedChanges())
          .containsExactly(
              new ObservedStatus(savedLibraryId, LibraryStatus.SCANNING),
              new ObservedStatus(savedLibraryId, LibraryStatus.HEALTHY));
    }

    @Test
    @DisplayName("Should publish an UNHEALTHY status change when a scan fails")
    void shouldPublishUnhealthyStatusChangeWhenScanFails() {
      service.scanLibrary(savedLibraryId);

      assertThat(statusObserver.observedChanges())
          .containsExactly(
              new ObservedStatus(savedLibraryId, LibraryStatus.SCANNING),
              new ObservedStatus(savedLibraryId, LibraryStatus.UNHEALTHY));
    }

    @Test
    @DisplayName("Should publish REFRESHING then HEALTHY status changes when a refresh succeeds")
    void shouldPublishRefreshingThenHealthyStatusChangesWhenRefreshSucceeds() throws IOException {
      createRootLibraryDirectory();

      service.refreshLibrary(savedLibraryId);

      assertThat(statusObserver.observedChanges())
          .containsExactly(
              new ObservedStatus(savedLibraryId, LibraryStatus.REFRESHING),
              new ObservedStatus(savedLibraryId, LibraryStatus.HEALTHY));
    }

    @Test
    @DisplayName("Should publish an UNHEALTHY status change when a refresh fails")
    void shouldPublishUnhealthyStatusChangeWhenRefreshFails() throws IOException {
      createRootLibraryDirectory();
      libraryRefreshService.failWith(new RuntimeException("simulated refresh failure"));

      service.refreshLibrary(savedLibraryId);

      assertThat(statusObserver.observedChanges())
          .containsExactly(
              new ObservedStatus(savedLibraryId, LibraryStatus.REFRESHING),
              new ObservedStatus(savedLibraryId, LibraryStatus.UNHEALTHY));
    }
  }

  @Nested
  @DisplayName("Execution lifecycle")
  class ExecutionLifecycleTests {

    private static final Instant START = Instant.parse("2026-12-19T10:00:00Z");

    @Test
    @DisplayName("Should end and change nothing when the operation no longer exists")
    void shouldEndAndChangeNothingWhenTheOperationNoLongerExists() {
      var result = operations.execution().execute(UUID.randomUUID(), NOT_SHUTTING_DOWN);

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Ended());
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
      assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).isEmpty();
    }

    @Test
    @DisplayName(
        "Should delete the operation and publish the end of the scan when the scan finishes")
    void shouldDeleteTheOperationAndPublishTheEndOfTheScanWhenTheScanFinishes() throws IOException {
      createRootLibraryDirectory();

      var result = operations.scanLibrary(savedLibraryId);

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Ended());
      assertThat(libraryOperations.libraryOperations()).isEmpty();
      assertThat(fakeLibraryRepository.findById(savedLibraryId).orElseThrow().getScanCompletedOn())
          .isNotNull();
      assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class))
          .containsExactly(new ScanEndedEvent(savedLibraryId));
      assertThat(executions(LibraryOperationKind.SCAN, "ended")).isOne();
      assertThat(durations(LibraryOperationKind.SCAN, LibraryOperationConclusion.FINISHED)).isOne();
    }

    @Test
    @DisplayName(
        "Should end the scan and time it as zero when the database's clock runs ahead of the"
            + " server instance's")
    void shouldEndTheScanAndTimeItAsZeroWhenTheDatabasesClockRunsAheadOfTheServerInstances()
        throws IOException {
      createRootLibraryDirectory();
      var skewed =
          serviceBuilder()
              .libraryOperations(
                  new FakeLibraryOperationRepository(fakeLibraryRepository, clockAt(START)))
              .executionClock(clockAt(START.minus(Duration.ofMinutes(1))))
              .build();

      var result = skewed.scanLibrary(savedLibraryId);

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Ended());
      var duration = finishedScanDuration();
      assertThat(duration.count()).isOne();
      assertThat(duration.totalTime(TimeUnit.NANOSECONDS)).isZero();
    }

    @Test
    @DisplayName(
        "Should time the scan from its stored start to its end when the end comes after the"
            + " start")
    void shouldTimeTheScanFromItsStoredStartToItsEndWhenTheEndComesAfterTheStart()
        throws IOException {
      createRootLibraryDirectory();
      var timed =
          serviceBuilder()
              .libraryOperations(
                  new FakeLibraryOperationRepository(fakeLibraryRepository, clockAt(START)))
              .executionClock(clockAt(START.plus(Duration.ofSeconds(90))))
              .build();

      var result = timed.scanLibrary(savedLibraryId);

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Ended());
      var duration = finishedScanDuration();
      assertThat(duration.count()).isOne();
      assertThat(duration.totalTime(TimeUnit.SECONDS)).isEqualTo(90);
    }

    private Timer finishedScanDuration() {
      return meterRegistry
          .get("streamarr.library.operations.duration")
          .tag("kind", LibraryOperationKind.SCAN.tagValue())
          .tag("conclusion", "finished")
          .timer();
    }

    private static Clock clockAt(Instant instant) {
      return Clock.fixed(instant, ZoneOffset.UTC);
    }

    @Test
    @DisplayName(
        "Should leave the library busy and count the failed end when the end cannot be saved")
    void shouldLeaveTheLibraryBusyAndCountTheFailedEndWhenTheEndCannotBeSaved() throws IOException {
      createRootLibraryDirectory();
      var failure = new DataAccessResourceFailureException("simulated connection loss");
      var failingRuns =
          serviceBuilder()
              .executionLibraryOperations(
                  new FakeLibraryOperationRepository(fakeLibraryRepository) {
                    @Override
                    public Optional<LibraryOperation> findLibraryOperation(UUID id) {
                      return libraryOperations.findLibraryOperation(id);
                    }

                    @Override
                    public Optional<LibraryOperationConclusion> tryEndLibraryOperation(
                        LibraryOperationEnd end) {
                      throw failure;
                    }
                  })
              .build();
      failingRuns.service().startLibraryScan(identity, savedLibraryId);
      var libraryOperationId = failingRuns.scheduling().scheduledExecutions().getLast();

      assertThatThrownBy(
              () -> failingRuns.execution().execute(libraryOperationId, NOT_SHUTTING_DOWN))
          .isSameAs(failure);

      assertThat(libraryStatus()).isEqualTo(LibraryStatus.SCANNING);
      assertThat(libraryOperations.libraryOperations()).hasSize(1);
      assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).isEmpty();
      assertThat(executions(LibraryOperationKind.SCAN, "end_failed")).isOne();
    }

    @Test
    @DisplayName(
        "Should keep the operation stored when a refresh fails on a thread a shutdown interrupted")
    void shouldKeepTheOperationStoredWhenARefreshFailsOnAThreadAShutdownInterrupted()
        throws IOException {
      createRootLibraryDirectory();
      libraryRefreshService.answerRefreshesWith(() -> {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("the connection pool refused an interrupted thread");
      });

      try {
        var result = operations.refreshLibrary(savedLibraryId);

        assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Interrupted());
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
      } finally {
        Thread.interrupted();
      }

      assertThat(libraryStatus()).isEqualTo(LibraryStatus.REFRESHING);
      assertThat(libraryOperations.libraryOperations()).hasSize(1);
      assertThat(executions(LibraryOperationKind.REFRESH, "interrupted")).isOne();
    }

    @Test
    @DisplayName(
        "Should end without publishing or timing the end when another execution already ended the"
            + " operation")
    void shouldEndWithoutPublishingOrTimingTheEndWhenAnotherExecutionAlreadyEndedTheOperation()
        throws IOException {
      createRootLibraryDirectory();
      var endedElsewhere =
          serviceBuilder()
              .executionLibraryOperations(
                  new FakeLibraryOperationRepository(fakeLibraryRepository) {
                    @Override
                    public Optional<LibraryOperation> findLibraryOperation(UUID id) {
                      return libraryOperations.findLibraryOperation(id);
                    }

                    @Override
                    public Optional<LibraryOperationConclusion> tryEndLibraryOperation(
                        LibraryOperationEnd end) {
                      assertThat(libraryOperations.tryEndLibraryOperation(end)).isPresent();
                      return libraryOperations.tryEndLibraryOperation(end);
                    }
                  })
              .build();
      endedElsewhere.service().startLibraryScan(identity, savedLibraryId);
      var libraryOperationId = endedElsewhere.scheduling().scheduledExecutions().getLast();

      var result = endedElsewhere.execution().execute(libraryOperationId, NOT_SHUTTING_DOWN);

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Ended());
      assertThat(libraryOperations.libraryOperations()).isEmpty();
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
      assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).isEmpty();
      assertThat(capturingEventPublisher.getEventsOfType(LibraryStatusChangedEvent.class))
          .as("only the start published a status change")
          .hasSize(1);
      assertThat(executions(LibraryOperationKind.SCAN, "ended")).isOne();
      assertThat(durations(LibraryOperationKind.SCAN, LibraryOperationConclusion.FINISHED))
          .isZero();
    }

    private double executions(LibraryOperationKind kind, String result) {
      var counter =
          meterRegistry
              .find("streamarr.library.operations.executions")
              .tag("kind", kind.tagValue())
              .tag("result", result)
              .counter();
      if (counter == null) {
        return 0;
      }

      return counter.count();
    }

    private long durations(LibraryOperationKind kind, LibraryOperationConclusion conclusion) {
      var timer =
          meterRegistry
              .find("streamarr.library.operations.duration")
              .tag("kind", kind.tagValue())
              .tag("conclusion", conclusion.name().toLowerCase(Locale.ROOT))
              .timer();
      if (timer == null) {
        return 0;
      }

      return timer.count();
    }
  }

  @Nested
  @DisplayName("Stopped and drained executions")
  class StopAndDrainTests {

    @Test
    @DisplayName(
        "Should admit no further file, wait for no probe, remove no missing media file and return"
            + " the library UNHEALTHY when a stop is stored while the only admitted file runs")
    void shouldAdmitNoFurtherFileAndReturnTheLibraryUnhealthyWhenAStopIsStoredWhileAFileRuns()
        throws Exception {
      markLibrary(LibraryStatus.UNHEALTHY);
      var root = createRootLibraryDirectory();
      var heldPath = createMovieFile(root, "A Held", "Held (2001).mkv");
      var neverPath = createMovieFile(root, "B Never", "Never (2002).mkv");
      var missingPath = root.resolve("Missing").resolve("Missing (2003).mkv");
      saveMatchedMediaFile(missingPath);
      probeTaskRequests.dispatchWith(_ -> {});
      probeCheckSleeper.onSleep(_ -> {
        throw new AssertionError("A stopped scan waited for a probe");
      });
      var runner = runnerAdmittingOneFileAtATime();
      tmdbMovieProvider.answerSearchesWith(_ -> {
        assertThat(runner.service().stopLibraryScan(identity, savedLibraryId))
            .isInstanceOf(Outcome.Accepted.class);
        return new NotFound();
      });

      LibraryOperationExecutionResult result;
      try (var scan = BoundedTask.start(() -> runner.scanLibrary(savedLibraryId))) {
        result = scan.await(SCAN_BOUND);
      }

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Ended());
      assertThat(mediaFile(heldPath)).isPresent();
      assertThat(mediaFile(neverPath)).isEmpty();
      assertThat(mediaFile(missingPath)).isPresent();
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
      assertThat(libraryOperations.libraryOperations()).isEmpty();
      assertThat(stoppedOperations(LibraryOperationKind.SCAN)).isOne();
    }

    @Test
    @DisplayName(
        "Should check and walk no library folder and return the library HEALTHY when the execution"
            + " finds the stop already stored")
    void shouldWalkNoLibraryFolderAndReturnTheLibraryHealthyWhenTheExecutionFindsTheStopStored() {
      assertThat(operations.service().startLibraryScan(identity, savedLibraryId))
          .isInstanceOf(Outcome.Accepted.class);
      assertThat(operations.service().stopLibraryScan(identity, savedLibraryId))
          .isInstanceOf(Outcome.Accepted.class);

      var result =
          operations
              .execution()
              .execute(operations.scheduling().scheduledExecutions().getLast(), NOT_SHUTTING_DOWN);

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Ended());
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
      assertThat(meterRegistry.find(LibraryFolderCheck.FAILURES_METRIC).counters()).isEmpty();
      assertThat(stoppedOperations(LibraryOperationKind.SCAN)).isOne();
      assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class))
          .containsExactly(new ScanEndedEvent(savedLibraryId));
    }

    @Test
    @DisplayName(
        "Should stop waiting for probes and remove no missing media file when a stop is stored"
            + " while the scan waits for its probes")
    void shouldStopWaitingForProbesAndRemoveNothingWhenAStopIsStoredWhileTheScanWaits()
        throws Exception {
      var root = createRootLibraryDirectory();
      saveMatchedMediaFile(createMovieFile(root, "Present", "Present.mkv"));
      var missingPath = root.resolve("Missing").resolve("Missing (2003).mkv");
      saveMatchedMediaFile(missingPath);
      probeTaskRequests.dispatchWith(_ -> {});
      probeCheckSleeper.onSleep(
          _ -> operations.service().stopLibraryScan(identity, savedLibraryId));

      BoundedTask.runWithin(SCAN_BOUND, () -> operations.scanLibrary(savedLibraryId));

      assertThat(probeCheckSleeper.sleeps()).hasSize(1);
      assertThat(mediaFile(missingPath)).isPresent();
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
      assertThat(stoppedOperations(LibraryOperationKind.SCAN)).isOne();
    }

    @Test
    @DisplayName(
        "Should end the scan FAILED with the library UNHEALTHY when an admitted file fails after a"
            + " stop was stored")
    void shouldEndTheScanFailedWhenAnAdmittedFileFailsAfterAStopWasStored() throws Exception {
      createMovieFile(createRootLibraryDirectory(), "Failing", "Failing (2001).mkv");
      tmdbMovieProvider.answerSearchesWith(_ -> {
        operations.service().stopLibraryScan(identity, savedLibraryId);
        throw new IllegalStateException("simulated search failure");
      });

      BoundedTask.runWithin(SCAN_BOUND, () -> operations.scanLibrary(savedLibraryId));

      assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
      assertThat(stoppedOperations(LibraryOperationKind.SCAN)).isZero();
    }

    @Test
    @DisplayName("Should return the library UNHEALTHY when a stop is stored during a refresh")
    void shouldReturnTheLibraryUnhealthyWhenAStopIsStoredDuringARefresh() throws IOException {
      createRootLibraryDirectory();
      markLibrary(LibraryStatus.UNHEALTHY);
      libraryRefreshService.answerRefreshesWith(
          () -> operations.service().stopLibraryRefresh(identity, savedLibraryId));

      var result = operations.refreshLibrary(savedLibraryId);

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Ended());
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
      assertThat(stoppedOperations(LibraryOperationKind.REFRESH)).isOne();
    }

    @Test
    @DisplayName(
        "Should return the library to its earlier status when the stop is stored after the"
            + " execution last read the stop")
    void
        shouldReturnTheLibraryToItsEarlierStatusWhenTheStopIsStoredAfterTheExecutionLastReadTheStop()
            throws IOException {
      createRootLibraryDirectory();
      markLibrary(LibraryStatus.UNHEALTHY);
      var stopBeforeEnd =
          serviceBuilder()
              .executionLibraryOperations(
                  new FakeLibraryOperationRepository(fakeLibraryRepository) {
                    @Override
                    public Optional<LibraryOperation> findLibraryOperation(UUID id) {
                      return libraryOperations.findLibraryOperation(id);
                    }

                    @Override
                    public Optional<LibraryOperationConclusion> tryEndLibraryOperation(
                        LibraryOperationEnd end) {
                      libraryOperations.stopLibraryOperation(
                          new LibraryOperationStop(savedLibraryId, LibraryOperationKind.REFRESH));
                      return libraryOperations.tryEndLibraryOperation(end);
                    }
                  })
              .build();

      stopBeforeEnd.refreshLibrary(savedLibraryId);

      assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
      assertThat(stoppedOperations(LibraryOperationKind.REFRESH)).isOne();
    }

    @Test
    @DisplayName(
        "Should admit the file and return the library HEALTHY when the stop commits after the"
            + " admission found a next file and before the admission took the file")
    void shouldAdmitTheFileAndReturnTheLibraryHealthyWhenTheStopCommitsBetweenTheChecks()
        throws Exception {
      var path = createMovieFile(createRootLibraryDirectory(), "Only", "Only (2001).mkv");
      var stopAfterFirstCheck =
          serviceBuilder()
              .executionLibraryOperations(
                  new FakeLibraryOperationRepository(fakeLibraryRepository) {
                    private final AtomicBoolean checked = new AtomicBoolean();

                    @Override
                    public Optional<LibraryOperation> findLibraryOperation(UUID id) {
                      return libraryOperations.findLibraryOperation(id);
                    }

                    @Override
                    public boolean hasStoredStop(UUID libraryOperationId) {
                      var stored = libraryOperations.hasStoredStop(libraryOperationId);
                      if (checked.compareAndSet(false, true)) {
                        libraryOperations.stopLibraryOperation(
                            new LibraryOperationStop(savedLibraryId, LibraryOperationKind.SCAN));
                      }

                      return stored;
                    }

                    @Override
                    public Optional<LibraryOperationConclusion> tryEndLibraryOperation(
                        LibraryOperationEnd end) {
                      return libraryOperations.tryEndLibraryOperation(end);
                    }
                  })
              .build();

      LibraryOperationExecutionResult result;
      try (var scan = BoundedTask.start(() -> stopAfterFirstCheck.scanLibrary(savedLibraryId))) {
        result = scan.await(SCAN_BOUND);
      }

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Ended());
      assertThat(mediaFileStatus(path)).isEqualTo(MediaFileStatus.METADATA_NOT_FOUND);
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
      assertThat(stoppedOperations(LibraryOperationKind.SCAN)).isOne();
    }

    @Test
    @DisplayName(
        "Should admit no further file and keep the library SCANNING with its operation stored when"
            + " the scheduler shuts down while the only admitted file runs")
    void shouldAdmitNoFurtherFileAndKeepTheLibraryScanningWhenTheSchedulerShutsDown()
        throws Exception {
      var root = createRootLibraryDirectory();
      var heldPath = createMovieFile(root, "A Held", "Held (2001).mkv");
      var neverPath = createMovieFile(root, "B Never", "Never (2002).mkv");
      var shuttingDown = new AtomicBoolean();
      tmdbMovieProvider.answerSearchesWith(_ -> {
        shuttingDown.set(true);
        return new NotFound();
      });
      var runner = runnerAdmittingOneFileAtATime();
      runner.service().startLibraryScan(identity, savedLibraryId);
      var libraryOperationId = runner.scheduling().scheduledExecutions().getLast();

      LibraryOperationExecutionResult result;
      try (var execution =
          BoundedTask.start(
              () -> runner.execution().execute(libraryOperationId, shuttingDown::get))) {
        result = execution.await(SCAN_BOUND);
      }

      assertThat(result).isEqualTo(new LibraryOperationExecutionResult.Interrupted());
      assertThat(mediaFileStatus(heldPath)).isEqualTo(MediaFileStatus.METADATA_NOT_FOUND);
      assertThat(mediaFile(neverPath)).isEmpty();
      assertThat(libraryStatus()).isEqualTo(LibraryStatus.SCANNING);
      assertThat(libraryOperations.findLibraryOperation(libraryOperationId)).isPresent();
      assertThat(capturingEventPublisher.getEventsOfType(ScanEndedEvent.class)).isEmpty();
    }

    private OperationRunner runnerAdmittingOneFileAtATime() {
      return serviceBuilder()
          .libraryFileWalk(
              fileWalkBuilder()
                  .libraryOperationAdmissions(admissionsWith(new FixedLimitAdmissions(1)))
                  .build())
          .build();
    }

    private void markLibrary(LibraryStatus status) {
      var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
      library.setStatus(status);
      fakeLibraryRepository.save(library);
    }

    private Optional<MediaFile> mediaFile(Path path) {
      return fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(path));
    }

    private MediaFileStatus mediaFileStatus(Path path) {
      return mediaFile(path).orElseThrow().getStatus();
    }

    private long stoppedOperations(LibraryOperationKind kind) {
      var timer =
          meterRegistry
              .find("streamarr.library.operations.duration")
              .tag("kind", kind.tagValue())
              .tag("conclusion", "stopped")
              .timer();
      if (timer == null) {
        return 0;
      }

      return timer.count();
    }
  }

  private record ObservedStatus(UUID libraryId, LibraryStatus status) {}

  // Reads the saved status at the moment each status change is published.
  private static final class StatusObservingEventPublisher extends CapturingEventPublisher {

    private final LibraryRepository libraries;
    private final List<ObservedStatus> observedChanges = new CopyOnWriteArrayList<>();

    private StatusObservingEventPublisher(LibraryRepository libraries) {
      this.libraries = libraries;
    }

    @Override
    public void publishEvent(Object event) {
      super.publishEvent(event);
      if (event instanceof LibraryStatusChangedEvent(var libraryId)) {
        var status = libraries.findById(libraryId).orElseThrow().getStatus();
        observedChanges.add(new ObservedStatus(libraryId, status));
      }
    }

    private List<ObservedStatus> observedChanges() {
      return observedChanges;
    }
  }

  // Captures the image refresh mode of each refresh, then runs the answer the test sets.
  private static final class ScriptedLibraryRefreshService extends LibraryRefreshService {

    private final AtomicReference<ImageRefreshMode> imageRefreshMode = new AtomicReference<>();
    private volatile Runnable refreshAnswer = () -> {};

    private ScriptedLibraryRefreshService() {
      super(null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private void failWith(RuntimeException failure) {
      answerRefreshesWith(() -> {
        throw failure;
      });
    }

    private void answerRefreshesWith(Runnable answer) {
      refreshAnswer = answer;
    }

    @Override
    public void refreshLibrary(
        Library library, LibraryOperation operation, AdmissionEnd admissionEnd) {
      imageRefreshMode.set(operation.imageRefreshMode().orElseThrow());
      refreshAnswer.run();
    }

    private ImageRefreshMode imageRefreshMode() {
      return imageRefreshMode.get();
    }
  }

  @FunctionalInterface
  private interface SearchAnswer {
    MetadataSearchOutcome answer(VideoFileParserResult parsedFile) throws InterruptedException;
  }

  // A TMDB movie provider whose search and metadata answers each test sets.
  private static final class ScriptedMovieMetadataProvider implements MetadataProvider<Movie> {

    private volatile SearchAnswer searchAnswer = _ -> new NotFound();
    private volatile MetadataFetchOutcome<MetadataResult<Movie>> metadata =
        new MetadataFetchOutcome.NotFound<>();

    private void answerSearchesWith(SearchAnswer answer) {
      searchAnswer = answer;
    }

    private void returnFromSearches(MetadataSearchOutcome outcome) {
      answerSearchesWith(_ -> outcome);
    }

    private void failSearchesWith(RuntimeException failure) {
      answerSearchesWith(_ -> {
        throw failure;
      });
    }

    private void returnMetadata(MetadataFetchOutcome<MetadataResult<Movie>> outcome) {
      metadata = outcome;
    }

    @Override
    public MetadataSearchOutcome search(VideoFileParserResult parsedFile) {
      try {
        return searchAnswer.answer(parsedFile);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("The search was interrupted", e);
      }
    }

    @Override
    public MetadataFetchOutcome<MetadataResult<Movie>> getMetadata(
        RemoteSearchResult remoteSearchResult, Library library) {
      return metadata.map(result -> {
        result.entity().setLibrary(library);
        return result;
      });
    }

    @Override
    public ExternalAgentStrategy getAgentStrategy() {
      return ExternalAgentStrategy.TMDB;
    }
  }

  private Path createRootLibraryDirectory() throws IOException {
    var library = fakeLibraryRepository.findById(savedLibraryId);

    var path = FilepathCodec.decode(fileSystem, library.orElseThrow().getFilepathUri());
    Files.createDirectories(path);

    return path;
  }

  private static FakeProbeTaskRequests succeedingProbeRequests(
      FakeMediaFileContainerInfoRepository outcomes) {
    var requests = new FakeProbeTaskRequests(outcomes);
    requests.succeedEachRequest();
    return requests;
  }

  private FileDiscoveryRuns fileDiscoveryRunsWith(ArtworkFixture artwork) {
    return fileDiscoveryRunsWith(artwork, fileSystem);
  }

  private FileDiscoveryRuns fileDiscoveryRunsWith(
      ArtworkFixture artwork, FileSystem libraryFileSystem) {
    return FileDiscoveryRunsFixture.fileDiscoveryRunsBuilder()
        .artwork(artwork)
        .mediaFiles(fakeMediaFileRepository)
        .outcomes(probeOutcomes)
        .probeTaskRequests(probeTaskRequests)
        .fileSystem(libraryFileSystem)
        .sleeper(probeCheckSleeper)
        .clock(probeClock)
        .attemptEnds(probeAttemptEnds)
        .build();
  }

  private static ArtworkFixture artworkWith(FakeImageRepository imageRepository) {
    var imageDownloader = new FakeTmdbHttpService();
    imageDownloader.setImageData(createTestImage(600, 900));
    return ArtworkFixture.builder()
        .imageRepository(imageRepository)
        .imageDownloader(imageDownloader)
        .build();
  }

  private RunnerBuilder serviceBuilder() {
    return new RunnerBuilder();
  }

  /**
   * Builds the services that start an operation and execute it, so a test can scan or refresh in
   * one call. Each builder setter replaces one collaborator of the execution.
   */
  private final class RunnerBuilder {

    private LibraryFileWalk libraryFileWalk = fileWalkBuilder().build();
    private FileDiscoveryRuns runs = fileDiscoveryRuns;
    private LibraryFolderCheck folderCheck = libraryFolderCheckWith(fileSystem);
    private LibraryRefreshService refreshService = libraryRefreshService;
    private ApplicationEventPublisher publisher = capturingEventPublisher;
    private LibraryOperationRepository serviceLibraryOperations = libraryOperations;
    private LibraryOperationRepository executionLibraryOperations = libraryOperations;
    private FileSystem cleanupFileSystem = fileSystem;
    private Clock executionClock = Clock.systemUTC();

    /** Stores the operation in {@code repository} for both the service and the execution. */
    private RunnerBuilder libraryOperations(LibraryOperationRepository repository) {
      this.serviceLibraryOperations = repository;
      this.executionLibraryOperations = repository;
      return this;
    }

    private RunnerBuilder executionLibraryOperations(LibraryOperationRepository repository) {
      this.executionLibraryOperations = repository;
      return this;
    }

    private RunnerBuilder executionClock(Clock executionClock) {
      this.executionClock = executionClock;
      return this;
    }

    private RunnerBuilder libraryFileWalk(LibraryFileWalk libraryFileWalk) {
      this.libraryFileWalk = libraryFileWalk;
      return this;
    }

    private RunnerBuilder fileDiscoveryRuns(FileDiscoveryRuns runs) {
      this.runs = runs;
      return this;
    }

    private RunnerBuilder libraryFolderCheck(LibraryFolderCheck folderCheck) {
      this.folderCheck = folderCheck;
      return this;
    }

    private RunnerBuilder libraryRefreshService(LibraryRefreshService refreshService) {
      this.refreshService = refreshService;
      return this;
    }

    private RunnerBuilder eventPublisher(ApplicationEventPublisher publisher) {
      this.publisher = publisher;
      return this;
    }

    /** Reads the library folder through {@code libraryFileSystem} in every collaborator. */
    private RunnerBuilder libraryFileSystem(FileSystem libraryFileSystem) {
      this.runs = fileDiscoveryRunsWith(artwork, libraryFileSystem);
      this.libraryFileWalk =
          fileWalkBuilder().fileSystem(libraryFileSystem).fileDiscoveryRuns(runs).build();
      this.folderCheck = libraryFolderCheckWith(libraryFileSystem);
      this.cleanupFileSystem = libraryFileSystem;
      return this;
    }

    private OperationRunner build() {
      var metrics = new LibraryOperationMetrics(meterRegistry);
      var scheduling = new FakeLibraryOperationScheduling();
      var service =
          LibraryOperationService.builder()
              .libraryOperations(serviceLibraryOperations)
              .scheduling(scheduling)
              .mutationTransactions(mutationTransactions)
              .libraryMutationTransaction(libraryMutationTransaction)
              .eventPublisher(publisher)
              .metrics(metrics)
              .build();
      var execution =
          LibraryOperationExecution.builder()
              .libraryOperations(executionLibraryOperations)
              .libraryRepository(fakeLibraryRepository)
              .libraryFileWalk(libraryFileWalk)
              .fileDiscoveryRuns(runs)
              .libraryFolderCheck(folderCheck)
              .libraryRefreshService(refreshService)
              .finishingStepsRunner(
                  LibraryOperationFinishingStepsRunner.builder()
                      .libraryOperations(executionLibraryOperations)
                      .libraryRepository(fakeLibraryRepository)
                      .libraryFolderCheck(folderCheck)
                      .orphanedMediaFileCleanupService(
                          OrphanedMediaFileCleanupService.builder()
                              .mediaFileRepository(fakeMediaFileRepository)
                              .movieService(movieService)
                              .fileSystem(cleanupFileSystem)
                              .events(_ -> {})
                              .build())
                      .transactionManager(transactionManager)
                      .build())
              .eventPublisher(publisher)
              .transactionManager(transactionManager)
              .clock(executionClock)
              .metrics(metrics)
              .build();
      return new OperationRunner(identity, service, scheduling, execution);
    }
  }

  /** Starts a scan or a refresh and runs its one execution on the calling thread. */
  private record OperationRunner(
      AuthenticatedIdentity identity,
      LibraryOperationService service,
      FakeLibraryOperationScheduling scheduling,
      LibraryOperationExecution execution) {

    LibraryOperationExecutionResult scanLibrary(UUID libraryId) {
      return execute(service.startLibraryScan(identity, libraryId));
    }

    LibraryOperationExecutionResult refreshLibrary(UUID libraryId) {
      return refreshLibrary(libraryId, ImageRefreshMode.PRESERVE);
    }

    LibraryOperationExecutionResult refreshLibrary(
        UUID libraryId, ImageRefreshMode imageRefreshMode) {
      return execute(service.startLibraryRefresh(identity, libraryId, imageRefreshMode));
    }

    private LibraryOperationExecutionResult execute(
        Outcome<Library, LibraryOperationRejection> started) {
      assertThat(started).isInstanceOf(Outcome.Accepted.class);
      return execution.execute(scheduling.scheduledExecutions().getLast(), NOT_SHUTTING_DOWN);
    }
  }

  private LibraryFileWalk.LibraryFileWalkBuilder fileWalkBuilder() {
    return LibraryFileWalk.builder()
        .clock(probeClock)
        .ignoredFileValidator(new IgnoredFileValidator(new LibraryScanProperties(null, null, null)))
        .videoExtensionValidator(new VideoExtensionValidator())
        .movieFileProcessor(movieFileProcessor)
        .seriesFileProcessor(seriesFileProcessor)
        .mediaFileRepository(fakeMediaFileRepository)
        .fileSystem(fileSystem)
        .fileDiscoveryRuns(fileDiscoveryRuns)
        .skippedFileRepository(skippedFiles)
        .libraryOperationAdmissions(admissionsWith(new AdaptiveAdmissions()))
        .artworkRunWaiter(artwork.artworkRunWaiter());
  }

  private LibraryOperationAdmissions admissionsWith(AdaptiveAdmissions admissions) {
    return LibraryOperationAdmissions.builder()
        .meterRegistry(meterRegistry)
        .admissions(admissions)
        .build();
  }

  private double scanAdmissions() {
    var admitted =
        meterRegistry
            .find("streamarr.library.admission.admitted")
            .tag("operation", "scan")
            .counter();
    if (admitted == null) {
      return 0;
    }

    return admitted.count();
  }

  private double scanReports(String report) {
    var reports =
        meterRegistry
            .find("streamarr.library.admission.reports")
            .tag("operation", "scan")
            .tag("report", report)
            .counter();
    if (reports == null) {
      return 0;
    }

    return reports.count();
  }

  private double allScanReports() {
    return scanReports("latency") + scanReports("ignored") + scanReports("drop");
  }

  private OperationRunner serviceWith(FileSystem alternateFileSystem) {
    return serviceBuilder()
        .libraryFileWalk(fileWalkBuilder().fileSystem(alternateFileSystem).build())
        .libraryFolderCheck(libraryFolderCheckWith(alternateFileSystem))
        .build();
  }

  private LibraryFolderCheck libraryFolderCheckWith(FileSystem libraryFileSystem) {
    return LibraryFolderCheck.builder()
        .fileSystem(libraryFileSystem)
        .mediaFileRepository(fakeMediaFileRepository)
        .meterRegistry(meterRegistry)
        .mediaRoot(mediaRootOn(libraryFileSystem))
        .build();
  }

  private static MediaRoot mediaRootOn(FileSystem mediaFileSystem) {
    return new MediaRoot(
        mediaFileSystem, new RemoteTranscodeProperties(UUID.randomUUID(), "/media"));
  }

  private double folderCheckFailures(String reason) {
    return meterRegistry
        .get(LibraryFolderCheck.FAILURES_METRIC)
        .tag("reason", reason)
        .counter()
        .count();
  }

  private OperationRunner libraryManagementServiceWithRefreshService(
      LibraryRefreshService refreshService) {
    return serviceBuilder().libraryRefreshService(refreshService).build();
  }

  private Path createMovieFile(Path libraryRoot, String folder, String filename)
      throws IOException {
    var movieFolder = libraryRoot.resolve(folder);
    Files.createDirectory(movieFolder);
    var movieFile = movieFolder.resolve(filename);
    Files.createFile(movieFile);

    return movieFile;
  }

  @Test
  @DisplayName("Should use the listed timestamp when the first scan resumes after failure")
  void shouldUseTheListedTimestampWhenTheFirstScanResumesAfterFailure() throws IOException {
    operations.scanLibrary(savedLibraryId);
    assertThat(libraryStatus()).isEqualTo(LibraryStatus.UNHEALTHY);
    var path = createMovieFile(createRootLibraryDirectory(), "About Time", "About Time (2013).mkv");
    var listed = Instant.parse("2015-04-01T12:00:00Z");
    Files.setLastModifiedTime(path, FileTime.from(listed));
    matchMovieWithPoster("About Time");
    beforeProbeSchedulingReadsMediaFile =
        () -> {
          try {
            Files.setLastModifiedTime(path, FileTime.from(listed.plusSeconds(60)));
          } catch (IOException ex) {
            throw new UncheckedIOException(ex);
          }
        };

    operations.scanLibrary(savedLibraryId);

    assertThat(fakeMovieRepository.findAll()).extracting(Movie::getAddedAt).containsExactly(listed);
  }

  @Test
  @DisplayName("Should date copied movies by discovery when a scan already finished")
  void shouldDateCopiedMoviesByDiscoveryWhenAScanAlreadyFinished() throws IOException {
    var root = createRootLibraryDirectory();
    operations.scanLibrary(savedLibraryId);
    var path = createMovieFile(root, "About Time", "About Time (2013).mkv");
    Files.setLastModifiedTime(path, FileTime.from(Instant.parse("2015-04-01T12:00:00Z")));
    matchMovieWithPoster("About Time");
    var found = probeClock.instant();

    operations.scanLibrary(savedLibraryId);

    assertThat(fakeMovieRepository.findAll()).extracting(Movie::getAddedAt).containsExactly(found);
  }

  @Test
  @DisplayName("Should keep file dates when a ServerAdmin stops the first scan")
  void shouldKeepFileDatesWhenAServerAdminStopsTheFirstScan() throws IOException {
    var path = createMovieFile(createRootLibraryDirectory(), "About Time", "About Time (2013).mkv");
    var modified = Instant.parse("2014-12-03T00:00:00Z");
    Files.setLastModifiedTime(path, FileTime.from(modified));
    matchMovieWithPoster("About Time");
    assertThat(operations.service().startLibraryScan(identity, savedLibraryId))
        .isInstanceOf(Outcome.Accepted.class);
    assertThat(operations.service().stopLibraryScan(identity, savedLibraryId))
        .isInstanceOf(Outcome.Accepted.class);
    operations
        .execution()
        .execute(operations.scheduling().scheduledExecutions().getLast(), NOT_SHUTTING_DOWN);
    assertThat(fakeMovieRepository.findAll()).isEmpty();

    operations.scanLibrary(savedLibraryId);

    assertThat(fakeMovieRepository.findAll())
        .extracting(Movie::getAddedAt)
        .containsExactly(modified);
  }

  @Test
  @DisplayName("Should date the movie at retry when the first scan finishes during an outage")
  void shouldDateTheMovieAtRetryWhenTheFirstScanFinishesDuringAnOutage() throws IOException {
    var path = createMovieFile(createRootLibraryDirectory(), "About Time", "About Time (2013).mkv");
    Files.setLastModifiedTime(path, FileTime.from(Instant.parse("2015-04-01T12:00:00Z")));
    tmdbMovieProvider.returnFromSearches(
        new TemporarilyUnavailable(new HttpTimeoutException("search timed out")));

    operations.scanLibrary(savedLibraryId);

    assertThat(libraryStatus()).isEqualTo(LibraryStatus.HEALTHY);
    assertThat(fakeMovieRepository.findAll()).isEmpty();
    assertThat(fakeMediaFileRepository.findAll())
        .extracting(MediaFile::getStatus)
        .containsExactly(MediaFileStatus.METADATA_UNAVAILABLE);
    probeClock.advance(Duration.ofHours(1));
    var retry = probeClock.instant();
    matchMovieWithPoster("About Time");

    operations.scanLibrary(savedLibraryId);

    assertThat(fakeMovieRepository.findAll()).extracting(Movie::getAddedAt).containsExactly(retry);
  }
}
