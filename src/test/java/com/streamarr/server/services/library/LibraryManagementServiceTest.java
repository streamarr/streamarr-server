package com.streamarr.server.services.library;

import static com.streamarr.server.fakes.TestImages.createTestImage;
import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.defaultIdentityBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import com.google.common.jimfs.PathNormalization;
import com.streamarr.server.domain.ExternalAgentStrategy;
import com.streamarr.server.domain.ExternalIdentifier;
import com.streamarr.server.domain.ExternalSourceType;
import com.streamarr.server.domain.FirstScanPeriod;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryBackend;
import com.streamarr.server.domain.LibraryOperationKind;
import com.streamarr.server.domain.LibraryOperationRejection;
import com.streamarr.server.domain.LibraryStatus;
import com.streamarr.server.domain.NewLibraryOperation;
import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.ImageRefreshMode;
import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.exceptions.LibraryNotFoundException;
import com.streamarr.server.exceptions.LibraryOperationNotScheduledException;
import com.streamarr.server.exceptions.LibraryOperationNotStartedException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.CountingSleeper;
import com.streamarr.server.fakes.FakeDeletedItemRepository;
import com.streamarr.server.fakes.FakeEpisodeRepository;
import com.streamarr.server.fakes.FakeImageRepository;
import com.streamarr.server.fakes.FakeLibraryMetadataRepository;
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
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fakes.RecordingMetadataProvider;
import com.streamarr.server.fakes.RecordingSeriesMetadataProvider;
import com.streamarr.server.fakes.SecurityExceptionFileSystem;
import com.streamarr.server.fixtures.ArtworkFixture;
import com.streamarr.server.fixtures.CreditServiceFixture;
import com.streamarr.server.fixtures.FileDiscoveryRunsFixture;
import com.streamarr.server.fixtures.ImageServiceFixture;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.MetadataFixture;
import com.streamarr.server.properties.LibraryScanProperties;
import com.streamarr.server.properties.RemoteTranscodeProperties;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.AddedTimes;
import com.streamarr.server.services.CreditService;
import com.streamarr.server.services.MovieService;
import com.streamarr.server.services.SeriesService;
import com.streamarr.server.services.artwork.ArtworkRequestService;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.concurrency.AdaptiveAdmissions;
import com.streamarr.server.services.events.library.LibraryAddedEvent;
import com.streamarr.server.services.events.library.LibraryItemRemovedEvent;
import com.streamarr.server.services.events.library.LibraryItemUpdatedEvent;
import com.streamarr.server.services.events.library.LibraryRemovedEvent;
import com.streamarr.server.services.events.library.LibraryStatusChangedEvent;
import com.streamarr.server.services.events.library.RecentlyAddedMediaChangedEvent;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.metadata.MetadataFetchOutcome;
import com.streamarr.server.services.metadata.MetadataProvider;
import com.streamarr.server.services.metadata.MetadataResult;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.Found;
import com.streamarr.server.services.metadata.RemoteSearchResult;
import com.streamarr.server.services.metadata.TmdbSearchDelegate;
import com.streamarr.server.services.metadata.movie.MovieMetadataProviderResolver;
import com.streamarr.server.services.metadata.movie.TMDBMovieProvider;
import com.streamarr.server.services.metadata.series.SeasonDetails;
import com.streamarr.server.services.metadata.series.SeriesMetadataProvider;
import com.streamarr.server.services.metadata.series.SeriesMetadataProviderResolver;
import com.streamarr.server.services.metadata.series.TMDBSeriesProvider;
import com.streamarr.server.services.metadata.tmdb.TmdbTvEpisode;
import com.streamarr.server.services.metadata.tmdb.TmdbTvSearchResult;
import com.streamarr.server.services.metadata.tmdb.TmdbTvSearchResults;
import com.streamarr.server.services.metadata.tmdb.TmdbTvSeason;
import com.streamarr.server.services.metadata.tmdb.TmdbTvSeasonSummary;
import com.streamarr.server.services.metadata.tmdb.TmdbTvSeries;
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
import com.streamarr.server.services.validation.IgnoredFileValidator;
import com.streamarr.server.services.validation.VideoExtensionValidator;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.spi.FileSystemProvider;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import lombok.NonNull;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

@Tag("UnitTest")
@ExtendWith(MockitoExtension.class)
@DisplayName("Library Management Service Tests")
class LibraryManagementServiceTest {

  private static final Duration SCAN_BOUND = Duration.ofSeconds(5);

  private final AuthenticatedIdentity identity = defaultIdentityBuilder().build();
  private final FakeLibraryMutationTransaction libraryMutationTransaction =
      new FakeLibraryMutationTransaction();

  private final CreditService creditService = CreditServiceFixture.creditServiceBuilder().build();
  private final MetadataProvider<Movie> tmdbMovieProvider = mock(TMDBMovieProvider.class);
  private final MovieMetadataProviderResolver fakeMovieMetadataProviderResolver =
      new MovieMetadataProviderResolver(List.of(tmdbMovieProvider));
  private Consumer<Library> beforeDeletingLibrary = _ -> {};
  private final LibraryRepository fakeLibraryRepository =
      new FakeLibraryRepository() {
        @Override
        public void delete(Library library) {
          beforeDeletingLibrary.accept(library);
          super.delete(library);
        }
      };
  private Runnable beforeProbeSchedulingReadsMediaFile = () -> {};
  private Runnable beforeCountingFileStatuses = () -> {};
  private Consumer<MediaFile> beforeInsertingMediaFile = _ -> {};
  private final MediaFileRepository fakeMediaFileRepository =
      new FakeMediaFileRepository() {
        @Override
        public synchronized void insertIfAbsent(MediaFile mediaFile) {
          beforeInsertingMediaFile.accept(mediaFile);
          super.insertIfAbsent(mediaFile);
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
  private final FileSystem fileSystem = Jimfs.newFileSystem(Configuration.unix());
  private final MutableClock probeClock = new MutableClock();
  private final AddedTimes addedTimes =
      new AddedTimes(new FakeDeletedItemRepository(fakeLibraryRepository), probeClock);
  private final MovieService movieService =
      MovieService.builder()
          .movieRepository(fakeMovieRepository)
          .creditService(creditService)
          .artworkRequestService(artworkRequestService)
          .imageService(
              ImageServiceFixture.imageServiceBuilder()
                  .fileSystem(fileSystem)
                  .imageRepository(fakeImageRepository)
                  .build())
          .events(capturingEventPublisher)
          .addedTimes(addedTimes)
          .build();

  private final MovieFileProcessor movieFileProcessor =
      new MovieFileProcessor(
          new DefaultVideoFileMetadataParser(new VideoExtensionValidator()),
          new ExternalIdVideoFileMetadataParser(),
          fakeMovieMetadataProviderResolver,
          movieService,
          fakeMediaFileRepository);

  private final SeriesFileProcessor seriesFileProcessor = mock(SeriesFileProcessor.class);
  private final SeriesService seriesService = mock(SeriesService.class);
  private final FakeSeriesRepository matchedSeries = new FakeSeriesRepository();
  private final FakeSeasonRepository matchedSeasons = new FakeSeasonRepository();
  private final FakeEpisodeRepository matchedEpisodes =
      new FakeEpisodeRepository(fakeMediaFileRepository);

  private final FakeMediaFileContainerInfoRepository probeOutcomes =
      new FakeMediaFileContainerInfoRepository();
  private final FakeProbeTaskRequests probeTaskRequests = succeedingProbeRequests(probeOutcomes);

  private final CountingSleeper probeCheckSleeper = new CountingSleeper(probeClock);
  private final FileDiscoveryRuns fileDiscoveryRuns = fileDiscoveryRunsWith(artwork);
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

  private final FakeLibraryOperationRepository libraryOperations =
      new FakeLibraryOperationRepository(fakeLibraryRepository);
  private final FakeLibraryOperationScheduling libraryOperationScheduling =
      new FakeLibraryOperationScheduling();
  private final LibraryOperationService libraryOperationService =
      LibraryOperationService.builder()
          .libraryOperations(libraryOperations)
          .scheduling(libraryOperationScheduling)
          .mutationTransactions(mutationTransactions)
          .libraryMutationTransaction(libraryMutationTransaction)
          .eventPublisher(capturingEventPublisher)
          .metrics(new LibraryOperationMetrics(meterRegistry))
          .build();

  private final LibraryManagementService libraryManagementService = serviceBuilder().build();

  private UUID savedLibraryId;

  @BeforeEach
  public void setup() {
    // Fixture uses plain paths because file:// URIs can't round-trip through Jimfs.
    var fakeLibrary = LibraryFixtureCreator.buildFakeLibrary();
    var savedLibrary = fakeLibraryRepository.save(fakeLibrary);

    savedLibraryId = savedLibrary.getId();
  }

  @AfterEach
  public void tearDown() throws IOException {
    fileSystem.close();
  }

  @Test
  @DisplayName("Should process discovered file when library exists")
  void shouldProcessDiscoveredFileWhenLibraryExists() throws IOException {
    var movieFolder = "About Time";
    var movieFilename = "About Time (2013).mkv";

    var rootPath = createRootLibraryDirectory();
    var moviePath = createMovieFile(rootPath, movieFolder, movieFilename);

    when(tmdbMovieProvider.getAgentStrategy()).thenReturn(ExternalAgentStrategy.TMDB);

    when(tmdbMovieProvider.search(any(VideoFileParserResult.class)))
        .thenReturn(
            new Found(
                RemoteSearchResult.builder()
                    .title(movieFolder)
                    .externalId("456")
                    .externalSourceType(ExternalSourceType.TMDB)
                    .build()));

    when(tmdbMovieProvider.getMetadata(any(RemoteSearchResult.class), any(Library.class)))
        .thenReturn(
            new MetadataFetchOutcome.Found<>(
                new MetadataResult<>(
                    Movie.builder()
                        .title(movieFolder)
                        .library(fakeLibraryRepository.findById(savedLibraryId).orElseThrow())
                        .build(),
                    List.of(),
                    Map.of(),
                    Map.of())));

    libraryManagementService.processDiscoveredFile(savedLibraryId, moviePath);

    var mediaFile = fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(moviePath));

    assertThat(mediaFile).isPresent();
    assertThat(mediaFile.get().getStatus()).isEqualTo(MediaFileStatus.MATCHED);
  }

  @Test
  @DisplayName("Should create no media file when the file watcher discovers a soft link")
  void shouldCreateNoMediaFileWhenTheFileWatcherDiscoversASoftLink(@TempDir Path media)
      throws IOException {
    var libraryFolder = placeTheLibraryIn(Files.createDirectory(media.resolve("library")));
    var target = Files.createFile(media.resolve("Target (2002).mkv"));
    var link = Files.createSymbolicLink(libraryFolder.resolve("Linked (2002).mkv"), target);

    serviceWith(FileSystems.getDefault()).processDiscoveredFile(savedLibraryId, link);

    assertThat(fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(link)))
        .isEmpty();
  }

  @Test
  @DisplayName(
      "Should create no media file when the file watcher discovers a file inside a soft-linked"
          + " folder")
  void shouldCreateNoMediaFileWhenTheFileWatcherDiscoversAFileInsideASoftLinkedFolder(
      @TempDir Path media) throws IOException {
    var libraryFolder = placeTheLibraryIn(Files.createDirectory(media.resolve("library")));
    var target = Files.createDirectory(media.resolve("Target (2002)"));
    var linkedFolder = Files.createSymbolicLink(libraryFolder.resolve("Linked (2002)"), target);
    Files.createFile(target.resolve("Linked (2002).mkv"));
    var file = linkedFolder.resolve("Linked (2002).mkv");

    serviceWith(FileSystems.getDefault()).processDiscoveredFile(savedLibraryId, file);

    assertThat(fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(file)))
        .isEmpty();
  }

  @Test
  @DisplayName(
      "Should create no media file when the file watcher discovers a file in a soft-linked library"
          + " folder")
  void shouldCreateNoMediaFileWhenTheFileWatcherDiscoversAFileInASoftLinkedLibraryFolder(
      @TempDir Path media) throws IOException {
    var target = Files.createDirectory(media.resolve("target"));
    Files.createFile(target.resolve("Linked (2002).mkv"));
    var libraryFolder =
        placeTheLibraryIn(Files.createSymbolicLink(media.resolve("library"), target));
    var file = libraryFolder.resolve("Linked (2002).mkv");

    serviceWith(FileSystems.getDefault()).processDiscoveredFile(savedLibraryId, file);

    assertThat(fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(file)))
        .isEmpty();
  }

  @Test
  @DisplayName(
      "Should create no media file when the file watcher discovers a file in a folder that cannot"
          + " be searched")
  void shouldCreateNoMediaFileWhenTheFileWatcherDiscoversAFileInAFolderThatCannotBeSearched(
      @TempDir Path media) throws IOException {
    var libraryFolder = placeTheLibraryIn(Files.createDirectory(media.resolve("library")));
    var locked = Files.createDirectory(libraryFolder.resolve("Locked (2002)"));
    var file = Files.createFile(locked.resolve("Locked (2002).mkv"));
    Files.setPosixFilePermissions(locked, Set.of());
    try {
      assumeFalse(Files.isReadable(locked), "folder permissions apply to the test user");

      serviceWith(FileSystems.getDefault()).processDiscoveredFile(savedLibraryId, file);
    } finally {
      Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
    }

    assertThat(fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(file)))
        .isEmpty();
  }

  private Path placeTheLibraryIn(Path libraryFolder) {
    var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
    library.setFilepathUri(FilepathCodec.encode(libraryFolder));
    fakeLibraryRepository.save(library);
    return libraryFolder;
  }

  @Test
  @DisplayName("Should use folder title when movie filename lacks title and year")
  void shouldUseFolderTitleWhenMovieFilenameLacksTitleAndYear() throws IOException {
    var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
    var expectedSearch =
        VideoFileParserResult.builder().title("Café Meridian").year("2001").build();
    var searchResult =
        RemoteSearchResult.builder()
            .title("Café Meridian")
            .externalId("1001")
            .externalSourceType(ExternalSourceType.TMDB)
            .build();
    var metadataProvider = new RecordingMetadataProvider<Movie>();
    metadataProvider.willReturnSearchResultFor(expectedSearch, searchResult);
    var service =
        libraryManagementServiceWith(movieFileProcessorWith(metadataProvider), seriesFileProcessor);
    var filepathUri = library.getFilepathUri() + "/Caf%C3%A9%20Meridian%20(2001)/movie.mkv";
    var moviePath = pathWithDisplayName(filepathUri, "movie.mkv");

    service.processDiscoveredFile(savedLibraryId, moviePath);

    assertThat(metadataProvider.searchRequests()).containsExactly(expectedSearch);
  }

  @ParameterizedTest
  @CsvSource({
    "Movie (2001)/Parent (2002)/File (2003), File, 2003",
    "Movie (2001)/Parent (2002)/File, Parent, 2002",
    "Movie (2001)/Release/Extra/File, Movie, 2001",
    "Movie (2001)/Middle (2002)/Release/File, Movie, 2001",
    "Movie/Middle (2002)/Release/File, File,",
    "File, File,",
    "../Library (2000) Extra/Movie (2001)/Release/File, File,"
  })
  @DisplayName("Should keep the IMDb id and use the nearest year when file and folder years differ")
  void shouldKeepImdbIdAndUseNearestYearWhenFileAndFolderYearsDiffer(
      String path, String title, String year) throws IOException {
    var root = placeTheLibraryIn(fileSystem.getPath("/library/Library (2000)"));
    var file = root.resolve(path + " [imdb-tt7654321].mkv").normalize();

    assertThat(movieSearchesFor(file))
        .containsExactly(
            VideoFileParserResult.builder()
                .title(title)
                .year(year)
                .externalSource(ExternalSourceType.IMDB)
                .externalId("tt7654321")
                .build());
  }

  @ParameterizedTest
  @CsvSource({
    "Lantern Quorum (1987) {tmdb-2024}.mkv, Lantern Quorum, 1987",
    "Festival 2020/Harbor/Harbor_{tmdb-2024}.mkv, Harbor,",
    "Festival 2020/Harbor/Harbor [[tmdb-2024]].mkv, Harbor,",
    "Festival 2020/Harbor/Harbor {{tmdb-2024}}.mkv, Harbor,",
    "'Festival 2020/Harbor/Harbor, {tmdb-2024}.mkv', Harbor,",
    "Harbor (1987) {tmdb-1950}/movie {tmdb-2024}.mkv, Harbor, 1987",
    "Harbor.[tmdb-1950].(1987)/movie {tmdb-2024}.mkv, Harbor, 1987",
    "Harbor (1987)/Harbor {tmdb-2024}2000kbps.mkv, Harbor, 1987",
    "[Group] - {tmdb-2024} Harbor (1987).mkv, Harbor, 1987",
    "Festival 2020/Dusk/{tmdb-2024}.Dusk.mkv, Dusk.mkv,",
    "Festival 2020/{tmdb-1950}.Dusk/Dusk {tmdb-2024}.mkv, Dusk,",
    "[REC].[tmdb-2024].mkv, [REC],",
    "[Group].{tmdb-2024}.Harbor.1987.mkv, Harbor, 1987"
  })
  @DisplayName(
      "Should search with the TMDB id and the movie's own title when the id looks like a year")
  void shouldSearchWithTmdbIdAndMoviesOwnTitleWhenIdLooksLikeYear(
      String path, String title, String year) throws IOException {
    assertThat(movieSearchesFor(path))
        .containsExactly(
            VideoFileParserResult.builder()
                .title(title)
                .year(year)
                .externalSource(ExternalSourceType.TMDB)
                .externalId("2024")
                .build());
  }

  @ParameterizedTest
  @CsvSource({
    "[tmdb-2024] (2001).mkv, [tmdb-2024], 2001",
    "{tmdb-2024} - 1917.mkv, {tmdb-2024}, 1917",
    "(1987) {tmdb-2024}.mkv, {tmdb-2024}, 1987",
    "(1987) {tmdb-2024}.1080p.mkv, {tmdb-2024}, 1987",
    "[Group] - {tmdb-2024} (2001).mkv, {tmdb-2024}, 2001",
    "[Group] - [tmdb-2024].1080p.mkv, [tmdb-2024],",
    "[Group].-.[tmdb-2024].1080p.mkv, [tmdb-2024],",
    "{tmdb-2024}.1080p.1987.mkv, {tmdb-2024}, 1987",
    "{tmdb-2024} - BluRay (1987).mkv, {tmdb-2024}, 1987",
    "-1080p.{tmdb-2024}.mkv, {tmdb-2024},",
    "[tmdb-2024].mkv, [tmdb-2024],"
  })
  @DisplayName("Should search with the TMDB id as the title when the filename has no title")
  void shouldSearchWithTmdbIdAsTitleWhenFilenameHasNoTitle(
      String filename, String title, String year) throws IOException {
    assertThat(movieSearchesFor(filename))
        .containsExactly(
            VideoFileParserResult.builder()
                .title(title)
                .year(year)
                .externalSource(ExternalSourceType.TMDB)
                .externalId("2024")
                .build());
  }

  @Test
  @DisplayName("Should respect the drive and case rules when matching Windows movie folders")
  void shouldRespectTheDriveAndCaseRulesWhenMatchingWindowsMovieFolders() throws IOException {
    var twoDrives = Configuration.windows().toBuilder().setRoots("C:\\", "D:\\").build();
    try (var windows = Jimfs.newFileSystem(twoDrives)) {
      placeTheLibraryIn(windows.getPath("C:\\Movies"));
      var provider = new RecordingMetadataProvider<Movie>();
      var service =
          libraryManagementServiceWith(movieFileProcessorWith(provider), seriesFileProcessor);
      for (var drive : List.of("C:", "D:")) {
        var folder = windows.getPath(drive + "\\movies\\Café (2001)\\Release");
        var file = Files.createFile(Files.createDirectories(folder).resolve("movie.mkv"));
        service.processDiscoveredFile(savedLibraryId, file);
      }

      assertThat(provider.searchRequests())
          .containsExactly(
              VideoFileParserResult.builder().title("Café").year("2001").build(),
              VideoFileParserResult.builder().title("movie.mkv").build());
    }
  }

  @ParameterizedTest
  @CsvSource({
    "Movie (2001)/Trailers/Trailer.mkv, Trailer.mkv",
    "Movie (2001)/Featurettes/Behind the Scenes.mkv, Behind the Scenes.mkv",
    "Movie (2001)/Behind The Scenes/Making Of.mkv, Making Of.mkv",
    "Movie (2001)/Deleted Scenes/Alternate Ending.mkv, Alternate Ending.mkv",
    "Movie (2001)/Extras/Featurette.mkv, Featurette.mkv",
    "Movie (2001)/Movie.2001.1080p/Sample/movie-sample.mkv, movie-sample.mkv",
    "Movie (2001)/BDMV/STREAM/00001.m2ts, 00001.m2ts",
    "Movie (2001)/samples/Release/clip.mkv, clip.mkv"
  })
  @DisplayName("Should avoid inheriting the movie when discovering supplemental files")
  void shouldAvoidInheritingMovieWhenDiscoveringSupplementalFiles(String path, String title)
      throws IOException {
    assertThat(movieSearchesFor(path))
        .containsExactly(VideoFileParserResult.builder().title(title).build());
  }

  @ParameterizedTest
  @CsvSource({
    "Oscars 2020/Parasite/Parasite.mkv, Parasite.mkv,",
    "Movie (2001)/Release/Release.mkv, Movie, 2001",
    "Movie 2001/Movie/Movie.mkv, Movie, 2001",
    "Movie 2001/Movie.1080p.BluRay-GRP/Movie.1080p.BluRay-GRP.mkv, Movie, 2001",
    "Movie (2001)/Other/movie.mkv, Movie, 2001",
    "Movie (2001)/Shorts/movie.mkv, Movie, 2001",
    "Movie (2001)/Deleted Scenes Edition/movie.mkv, Movie, 2001",
    "Movie (2001)/Extras/Featurette (2002).mkv, Featurette, 2002",
    "Movie (2001)/Extras/Featurette (2002)/clip.mkv, Featurette, 2002",
    "Movie (2001)/Sample Release/movie.mkv, Movie, 2001",
    "Extras (2001)/Release/movie.mkv, Extras, 2001",
    "Movie (2001)/STREAM/movie.mkv, Movie, 2001",
    "Oscars 2020/Parasite/other.mkv, Oscars, 2020",
    "Night Harbor 1982/Night.Harbor.1080p-GRP/Night.Harbor.1080p-GRP.mkv, Night Harbor, 1982",
    "Festival 2020/Harbor/Harbor.1080p.mkv, Harbor,",
    "Festival 2020/night.harbor/Night Harbor.1080p.mkv, Night Harbor,"
  })
  @DisplayName("Should search for one movie when its file sits below a movie or group folder")
  void shouldSearchForOneMovieWhenItsFileSitsBelowMovieOrGroupFolder(
      String path, String title, String year) throws IOException {
    assertThat(movieSearchesFor(path))
        .containsExactly(VideoFileParserResult.builder().title(title).year(year).build());
  }

  private List<VideoFileParserResult> movieSearchesFor(String path) throws IOException {
    return movieSearchesFor(createRootLibraryDirectory().resolve(path));
  }

  private List<VideoFileParserResult> movieSearchesFor(Path file) throws IOException {
    Files.createDirectories(file.getParent());
    Files.createFile(file);
    var provider = new RecordingMetadataProvider<Movie>();
    var service =
        libraryManagementServiceWith(movieFileProcessorWith(provider), seriesFileProcessor);

    service.processDiscoveredFile(savedLibraryId, file);

    return provider.searchRequests();
  }

  @Test
  @DisplayName("Should search with external ID from filepath URI when stored filename is mangled")
  void shouldSearchWithExternalIdFromFilepathUriWhenStoredFilenameIsMangled() throws IOException {
    var expectedSearch =
        VideoFileParserResult.builder()
            .title("Iron Harbor")
            .year("2010")
            .externalId("tt7654321")
            .externalSource(ExternalSourceType.IMDB)
            .build();
    var searchResult =
        RemoteSearchResult.builder()
            .title("Iron Harbor")
            .externalId("1002")
            .externalSourceType(ExternalSourceType.TMDB)
            .build();
    var metadataProvider = new RecordingMetadataProvider<Movie>();
    metadataProvider.willReturnSearchResultFor(expectedSearch, searchResult);
    var service =
        libraryManagementServiceWith(movieFileProcessorWith(metadataProvider), seriesFileProcessor);
    var moviePath =
        createMovieFile(
            createRootLibraryDirectory(),
            "Iron Harbor (2010)",
            "Iron Harbor (2010) [imdb-tt7654321].mkv");
    fakeMediaFileRepository.save(
        MediaFile.builder()
            .libraryId(savedLibraryId)
            .filepathUri(FilepathCodec.encode(moviePath))
            .filename("legacy-mangled-name.mkv")
            .status(MediaFileStatus.UNMATCHED)
            .build());

    service.processDiscoveredFile(savedLibraryId, moviePath);

    assertThat(metadataProvider.searchRequests()).containsExactly(expectedSearch);
  }

  @Test
  @DisplayName("Should ignore resolution dimensions when searching movie metadata")
  void shouldIgnoreResolutionDimensionsWhenSearchingMovieMetadata() throws IOException {
    var expectedSearch = VideoFileParserResult.builder().title("Paper Comet").build();
    var searchResult =
        RemoteSearchResult.builder()
            .title("Paper Comet")
            .externalId("507329")
            .externalSourceType(ExternalSourceType.TMDB)
            .build();
    var metadataProvider = new RecordingMetadataProvider<Movie>();
    metadataProvider.willReturnSearchResultFor(expectedSearch, searchResult);
    var service =
        libraryManagementServiceWith(movieFileProcessorWith(metadataProvider), seriesFileProcessor);
    var filepathUri = "file:///library/Paper%20Comet/Paper%20Comet%20%5B1920x1080%5D.mkv";
    var moviePath = pathWithDisplayName(filepathUri, "Paper Comet [1920x1080].mkv");

    service.processDiscoveredFile(savedLibraryId, moviePath);

    assertThat(metadataProvider.searchRequests()).containsExactly(expectedSearch);
  }

  @Test
  @DisplayName("Should remove Unicode dash suffix when searching movie metadata")
  void shouldRemoveUnicodeDashSuffixWhenSearchingMovieMetadata() throws IOException {
    var expectedSearch = VideoFileParserResult.builder().title("Quiet Alloy").year("2014").build();
    var searchResult =
        RemoteSearchResult.builder()
            .title("Quiet Alloy")
            .externalId("815339")
            .externalSourceType(ExternalSourceType.TMDB)
            .build();
    var metadataProvider = new RecordingMetadataProvider<Movie>();
    metadataProvider.willReturnSearchResultFor(expectedSearch, searchResult);
    var service =
        libraryManagementServiceWith(movieFileProcessorWith(metadataProvider), seriesFileProcessor);
    var filepathUri =
        "file:///library/Quiet%20Alloy/Quiet%20Alloy%20%E2%80%93%202014%20%E2%80%93%20WEBDL-1080p.mkv";
    var moviePath = pathWithDisplayName(filepathUri, "Quiet Alloy – 2014 – WEBDL-1080p.mkv");

    service.processDiscoveredFile(savedLibraryId, moviePath);

    assertThat(metadataProvider.searchRequests()).containsExactly(expectedSearch);
  }

  @ParameterizedTest
  @CsvSource({
    "Season 03/Relay.S01E05.1080p/Relay.S01E05.mkv, 3",
    "Season 03/Relay.S01.E05.1080p/Relay.S01.E05.mkv, 3",
    "Season 07/Relay.S03.1080p.WEB-DL-GRP/Relay.S01E05.mkv, 3",
    "Season 07/Series.S03.1080p.WEB-DL-GRP/Relay.S01E05.mkv, 3",
    "Relay.S03.1080p.WEB-DL-GRP/Disc 1/Relay.S01E05.mkv, 3",
    "Season 3 - The Beginning/Relay.S01E05.mkv, 3",
    "Season 3 (2019)/Relay.S01E05.mkv, 3",
    "Season 03/05 The Crossing.mkv, 3",
    "Season 03 - The Beginning/05 The Crossing.mkv, 3",
    "Season 03/Relay.S01E05.mkv, 3",
    "Season 03/Relay.Complete.S01-S03.1080p/Relay.S02E05.mkv, 3",
    "Extras/Relay.S01E05.mkv, 0",
    "Specials/Relay.S01E05.mkv, 0",
    "Relay.S01E05.1080p/Relay.S02E05.mkv, 2",
    "Relay.S02E05.mkv, 2"
  })
  @DisplayName("Should match the series and nearest season when discovering an episode")
  void shouldMatchTheSeriesAndNearestSeasonWhenDiscoveringAnEpisode(String path, int season)
      throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var root = FilepathCodec.decode(fileSystem, library.getFilepathUri());
    var file = root.resolve("Harbor Relay (2010) [tvdb-1234]").resolve(path);
    var expectedSearch =
        VideoFileParserResult.builder()
            .title("Harbor Relay")
            .year("2010")
            .externalSource(ExternalSourceType.TVDB)
            .externalId("1234")
            .build();

    assertDiscoveredEpisode(library, file, new ExpectedEpisode(expectedSearch, season, 5));
  }

  private record ExpectedEpisode(@NonNull VideoFileParserResult search, int season, int episode) {}

  private void assertDiscoveredEpisode(Library library, Path file, ExpectedEpisode expected)
      throws IOException {
    Files.createDirectories(file.getParent());
    Files.createFile(file);
    var result =
        RemoteSearchResult.builder()
            .title(expected.search().title())
            .externalId("2001")
            .externalSourceType(ExternalSourceType.TMDB)
            .build();
    var provider =
        seriesMetadataProvider(
            library,
            result,
            seasonDetailsBuilder()
                .seasonNumber(expected.season())
                .episodes(
                    List.of(episodeDetailsBuilder().episodeNumber(expected.episode()).build()))
                .build());
    provider.willReturnSearchResultFor(expected.search(), result);
    var service =
        libraryManagementServiceWith(movieFileProcessor, seriesFileProcessorWith(provider));

    service.processDiscoveredFile(library.getId(), file);

    assertThat(provider.searchRequests()).containsExactly(expected.search());
    assertMatchedEpisode(file, expected.search().title());
    assertThat(matchedSeasons.findAll())
        .extracting(Season::getSeasonNumber)
        .containsExactly(expected.season());
    assertThat(matchedEpisodes.findAll())
        .extracting(Episode::getEpisodeNumber)
        .containsExactly(expected.episode());
  }

  @Test
  @DisplayName("Should match the episode using the URI title when processing a root season file")
  void shouldMatchEpisodeUsingUriTitleWhenProcessingRootSeasonFile() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    library.setFilepathUri("file:///Season%2017/");
    var expectedSearch = VideoFileParserResult.builder().title("Harbor Relay").build();
    var searchResult =
        RemoteSearchResult.builder()
            .title("Harbor Relay")
            .externalId("2001")
            .externalSourceType(ExternalSourceType.TMDB)
            .build();
    var metadataProvider =
        seriesMetadataProvider(
            library,
            searchResult,
            seasonDetailsBuilder()
                .seasonNumber(25)
                .episodes(List.of(episodeDetailsBuilder().episodeNumber(9).build()))
                .build());
    var service =
        libraryManagementServiceWith(movieFileProcessor, seriesFileProcessorWith(metadataProvider));
    var seriesPath =
        pathWithDisplayName(
            library.getFilepathUri() + "Harbor%20Relay.S25E09.mkv", "Harbor Relay.S25E09.mkv");

    service.processDiscoveredFile(library.getId(), seriesPath);

    assertMatchedEpisode(seriesPath, expectedSearch.title());
    assertThat(matchedEpisodes.findAll())
        .singleElement()
        .extracting(Episode::getEpisodeNumber)
        .isEqualTo(9);
    assertThat(matchedSeasons.findAll())
        .singleElement()
        .extracting(season -> season.getSeasonNumber())
        .isEqualTo(25);
  }

  @ParameterizedTest
  @CsvSource({
    "Harbor Relay/Season 03/05 - The Crossing.mkv, 3, 5",
    "Harbor Relay/Season 03/05 The Crossing.mkv, 3, 5",
    "TV/Season 25/Harbor Relay.S25E09.mkv, 25, 9",
    "TV/Specials/Harbor Relay.S01E05.mkv, 0, 5",
    "TV/Extras/Harbor Relay.S01E05.mkv, 0, 5",
    "TV/Harbor.Relay.S02.1080p.WEB-DL-GRP/Harbor.Relay.S01E05.mkv, 2, 5"
  })
  @DisplayName("Should match the episode when a season sits directly under the library root")
  void shouldMatchEpisodeWhenSeasonSitsDirectlyUnderLibraryRoot(
      String path, int season, int episode) throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var media = fileSystem.getPath("/media");
    var relative = fileSystem.getPath(path);
    library.setFilepathUri(FilepathCodec.encode(media.resolve(relative.getName(0))));
    var search = VideoFileParserResult.builder().title("Harbor Relay").build();

    assertDiscoveredEpisode(
        library, media.resolve(relative), new ExpectedEpisode(search, season, episode));
  }

  @ParameterizedTest
  @CsvSource({
    "24, 24.S01E01.mkv,",
    "1899, 1899.S01E01.mkv,",
    "Extras, Extras.S01E01.mkv,",
    "1883, 1883 (2021) - S01E01.mkv, 2021",
    "Extras, Extras (2005) - S01E01.mkv, 2005",
    "Kingdom Series 2, Kingdom.Series.2.S01E01.mkv,"
  })
  @DisplayName("Should use the file season when its series name also looks like a season")
  void shouldUseFileSeasonWhenItsSeriesNameAlsoLooksLikeSeason(
      String title, String filename, String year) throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var root = FilepathCodec.decode(fileSystem, library.getFilepathUri());
    var file = root.resolve(title).resolve(filename);
    var search = VideoFileParserResult.builder().title(title).year(year).build();

    assertDiscoveredEpisode(library, file, new ExpectedEpisode(search, 1, 1));
  }

  @Test
  @DisplayName("Should omit a series search when a number-led file has no named library folder")
  void shouldOmitSeriesSearchWhenNumberLedFileHasNoNamedLibraryFolder() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    library.setFilepathUri(FilepathCodec.encode(fileSystem.getPath("/")));

    assertUnmatchedWithoutSearch(library, fileSystem.getPath("/Season 03/05 The Crossing.mkv"));
  }

  private void assertUnmatchedWithoutSearch(Library library, Path file) throws IOException {
    Files.createDirectories(file.getParent());
    Files.createFile(file);
    var provider = new RecordingSeriesMetadataProvider();
    var service =
        libraryManagementServiceWith(movieFileProcessor, seriesFileProcessorWith(provider));

    service.processDiscoveredFile(library.getId(), file);

    assertThat(provider.searchRequests()).isEmpty();
    var saved =
        fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(file)).orElseThrow();
    assertThat(saved.getStatus()).isEqualTo(MediaFileStatus.METADATA_PARSING_FAILED);
    assertThat(saved.getMediaId()).isNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {"24", "1899", "Extras", "Sample"})
  @DisplayName("Should keep the series title when it resembles a season or sample")
  void shouldKeepSeriesTitleWhenItResemblesASeasonOrSample(String title) throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var root = FilepathCodec.decode(fileSystem, library.getFilepathUri());
    var file = root.resolve(title).resolve("Season 1/Other.S02E01.mkv");
    var search = VideoFileParserResult.builder().title(title).build();

    assertDiscoveredEpisode(library, file, new ExpectedEpisode(search, 1, 1));
  }

  @Test
  @DisplayName("Should use the episode season when its release is inside a multi-season pack")
  void shouldUseEpisodeSeasonWhenReleaseIsInsideMultiSeasonPack() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var file =
        FilepathCodec.decode(fileSystem, library.getFilepathUri())
            .resolve("Show (2010)/Show.Complete.S01-S03.1080p/Show.S02E01.1080p/Show.S02E01.mkv");
    var search = VideoFileParserResult.builder().title("Show").year("2010").build();

    assertDiscoveredEpisode(library, file, new ExpectedEpisode(search, 2, 1));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Relay.S01E01.1080p/Sample/Harbor Relay.S01E01.1080p-sample.mkv",
        "Behind The Scenes/Harbor Relay.S01E01.Making.Of.mkv",
        "Deleted Scenes/Harbor Relay.S01E01.Outtakes.mkv"
      })
  @DisplayName("Should leave supplemental files unmatched when a filename identifies an episode")
  void shouldLeaveSupplementalFilesUnmatchedWhenFilenameIdentifiesEpisode(String path)
      throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());

    assertUnmatchedWithoutSearch(
        library, harborRelayFolderIn(library).resolve("Season 01").resolve(path));
  }

  @ParameterizedTest
  @CsvSource({
    "Kids/Bluey (2018)/Season 1/Bluey.S01E01.mkv, Bluey, 2018",
    "Kids/Bluey (2018)/Season 1/Bluey (2018) - S01E01.mkv, Bluey, 2018",
    "A/Archer (2009)/Season 1/Archer.S01E01.mkv, Archer, 2009",
    "Kids/Bluey (2018)/Season 1/Other.S01E01.mkv, Kids,",
    "Group/Harbor (2018)/Season 1/Harbor.2018.S01E01.mkv, Harbor, 2018",
    "Group/Harbor (2018)/Season 1/Harbor.2049.S01E01.mkv, Group,",
    "Kids/Bluey/Season 1/Bluey.S01E01.mkv, Bluey,",
    "S/See/Season 01/See - S01E01 - Godflame.mkv, See,",
    "S/Sons of Anarchy/Season 01/Sons.of.Anarchy.S01E01.mkv, Sons of Anarchy,",
    "Show/HD/Season 1/Show.S01E01.mkv, Show,",
    "Show/Season 1/Show.S01E01.1080p/Show.S01E01.mkv, Show,",
    "Show/Other/Other.S01E01.mkv, Show,",
    "Show/Season 1/Show - S01E01 (2019) [tmdb-67890].mkv, Show,",
    "Show/Season 1/Season 01/Season 1.S01E01.mkv, Show,",
    "Show (2010)/Archer (2009)/Season 1/Archer.S01E01.mkv, Show, 2010",
    "Show/Season 1 (2019)/Season 1.S01E01.mkv, Show,",
    "Show/Season 1 (2019)/Season 01/S01E01.mkv, Show,",
    "Show/Season 1 - The Start [tmdb-12345]/Season 01/Show.S01E01.mkv, Show,",
    "Show/Season 1 [tmdb-12345]/Season 01/Show.S01E01.mkv, Show,",
    "Show/Bluey (2018).S01E01.1080p/Bluey.S01E01.mkv, Show,",
    "Show/Season 1/Show.S01E01.1080p/Other.S01E01.mkv, Show,",
    "Season 1/Show (2010) - S01E01 - Pilot.mkv, Show, 2010",
    "Season 1/1883 (2021) - S01E01.mkv, 1883, 2021",
    "Show (2010) - S01E01.mkv, Show, 2010"
  })
  @DisplayName("Should search for one series when its file is in a series, group or library folder")
  void shouldSearchForOneSeriesWhenItsFileIsInSeriesGroupOrLibraryFolder(
      String path, String title, String year) throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var file = FilepathCodec.decode(fileSystem, library.getFilepathUri()).resolve(path);
    var search = VideoFileParserResult.builder().title(title).year(year).build();

    assertDiscoveredEpisode(library, file, new ExpectedEpisode(search, 1, 1));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Kids/Bluey (2018)/Season 1/Bluey (2019) - S01E01.mkv",
        "Kids/Bluey [tvdb-123]/Season 1/Bluey [tvdb-456] - S01E01.mkv",
        "Kids/Bluey [tvdb-123]/Season 1/Bluey [tmdb-123] - S01E01.mkv",
        "Harbor (2018)/Season 1/Harbor (2019) - S01E01.mkv",
        "Harbor [tvdb-123]/Season 1/Harbor [tvdb-456] - S01E01.mkv",
        "Harbor (2018) [tvdb-123]/Season 1/Harbor (2018) [tmdb-123] - S01E01.mkv",
        "Series 7 (2001)/Series 7 (2002) - S01E01.mkv",
        "Harbor (2018)/Season 1/Harbor 2018 (2019) - S01E01.mkv",
        "Harbor (2018) [tvdb-123]/Season 1/Harbor.2018.[tvdb-456].S01E01.mkv",
        "Kids/Bluey (2018) [tvdb-123]/Season 1/Bluey.2018.[tvdb-456].S01E01.mkv",
        "Shelf/Night Harbor (2018) [tmdb-12345]/Season 1/Night-Harbor (2019) - S01E01.mkv",
        "Shelf/Night Harbor (2018) [tmdb-12345]/Season 1/Night-Harbor [tmdb-67890] - S01E01.mkv",
        "Shelf/Night Harbor (2018) [tmdb-12345]/Season 1/Night-Harbor [tvdb-12345] - S01E01.mkv",
        "Shelf/Night Harbor (2018) [tmdb-12345]/Season 1/[tmdb-67890] - S01E01.mkv"
      })
  @DisplayName("Should leave an episode unmatched when its folder and filename identify two series")
  void shouldLeaveEpisodeUnmatchedWhenFolderAndFilenameIdentifyTwoSeries(String path)
      throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());

    assertUnmatchedWithoutSearch(
        library, FilepathCodec.decode(fileSystem, library.getFilepathUri()).resolve(path));
  }

  @ParameterizedTest
  @CsvSource({
    "Bluey, , true",
    "Bluey, , false",
    "Bluey (2018), 2018, true",
    "Bluey (2018), 2018, false"
  })
  @DisplayName("Should match both grouped episodes when only one filename names the series")
  void shouldMatchBothGroupedEpisodesWhenOnlyOneFilenameNamesTheSeries(
      String folder, String year, boolean namedFirst) throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var root = FilepathCodec.decode(fileSystem, library.getFilepathUri());
    var season = Files.createDirectories(root.resolve("Kids").resolve(folder).resolve("Season 1"));
    var named = Files.createFile(season.resolve("Bluey.S01E01.mkv"));
    var numbered = Files.createFile(season.resolve("S01E02.mkv"));
    var search = VideoFileParserResult.builder().title("Bluey").year(year).build();
    var provider = threeEpisodeSeriesProvider(library, search, "2001");
    var service =
        libraryManagementServiceWith(movieFileProcessor, seriesFileProcessorWith(provider));

    service.processDiscoveredFile(library.getId(), namedFirst ? named : numbered);
    service.processDiscoveredFile(library.getId(), namedFirst ? numbered : named);

    assertThat(provider.searchRequests()).containsOnly(search);
    assertMatchedEpisode(named, "Bluey");
    assertMatchedEpisode(numbered, "Bluey");
    assertThat(matchedSeries.findAll()).hasSize(1);
  }

  @Test
  @DisplayName("Should match every episode to its dated series when a numbered file arrives first")
  void shouldMatchEveryEpisodeToItsDatedSeriesWhenNumberedFileArrivesFirst() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var root = FilepathCodec.decode(fileSystem, library.getFilepathUri());
    var season = Files.createDirectories(root.resolve("Shelf/Signal (2017) [tmdb-54321]/Season 1"));
    var search =
        VideoFileParserResult.builder()
            .title("Signal")
            .year("2017")
            .externalSource(ExternalSourceType.TMDB)
            .externalId("54321")
            .build();
    var provider = threeEpisodeSeriesProvider(library, search, "54321");
    var service =
        libraryManagementServiceWith(movieFileProcessor, seriesFileProcessorWith(provider));

    for (var filename : List.of("S01E02.mkv", "Signal.S01E01.mkv", "S01E03.mkv")) {
      service.processDiscoveredFile(library.getId(), Files.createFile(season.resolve(filename)));
    }

    assertThat(provider.searchRequests()).containsExactly(search, search, search);
    assertThat(matchedSeries.findAll()).hasSize(1);
  }

  @Test
  @DisplayName("Should keep the outer series when no usable episode confirms a version folder")
  void shouldKeepOuterSeriesWhenNoUsableEpisodeConfirmsVersionFolder() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var root = FilepathCodec.decode(fileSystem, library.getFilepathUri());
    var folder = Files.createDirectories(root.resolve("Harbor Relay/HD/Season 1"));
    var episode = Files.createFile(folder.resolve("Harbor.Relay.S01E01.mkv"));
    Files.createSymbolicLink(folder.resolve("HD.S01E01.mkv"), episode);
    Files.createFile(folder.resolve("HD.S01E03.srt"));
    Files.createDirectory(folder.resolve("HD.S01E04.mp4"));
    Files.createFile(folder.resolve("HD.2024-02-31.mkv"));
    var search = VideoFileParserResult.builder().title("Harbor Relay").build();

    assertDiscoveredEpisode(
        library, folder.resolve("S01E02.mkv"), new ExpectedEpisode(search, 1, 2));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Harbor Relay [tvdb-1234]/Relay (2010)/Season 1/Relay.S01E01.mkv",
        "TV/Harbor Relay [tvdb-1234]/Season 1/Harbor.Relay [tvdb-1234] - S01E01.mkv",
        "TV/Harbor Relay [tvdb-1234]/Season 1/Harbor.Relay.S01E01.mkv",
        "TV/Harbor Relay [tvdb-1234]/Season 1/Harbor-Relay (2018) - S01E01.mkv"
      })
  @DisplayName("Should keep the series provider id when resolving a grouped title")
  void shouldKeepSeriesProviderIdWhenResolvingGroupedTitle(String path) throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var file = FilepathCodec.decode(fileSystem, library.getFilepathUri()).resolve(path);
    var search =
        VideoFileParserResult.builder()
            .title("Harbor Relay")
            .externalSource(ExternalSourceType.TVDB)
            .externalId("1234")
            .build();

    assertDiscoveredEpisode(library, file, new ExpectedEpisode(search, 1, 1));
  }

  @ParameterizedTest
  @CsvSource({
    "Night Harbor, Night-Harbor (2018) - S01E01.mkv",
    "Night Harbor, Harbor.After.Dark.S01E01.mkv",
    "1883, The.Long.Crossing.S01E01.mkv"
  })
  @DisplayName("Should search with a grouped folder's provider id when the filename title differs")
  void shouldSearchWithGroupedFolderProviderIdWhenFilenameTitleDiffers(
      String title, String filename) throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var season =
        FilepathCodec.decode(fileSystem, library.getFilepathUri())
            .resolve("Shelf/" + title + " (2018) [tmdb-12345]/Season 1");
    var search =
        VideoFileParserResult.builder()
            .title(title)
            .year("2018")
            .externalSource(ExternalSourceType.TMDB)
            .externalId("12345")
            .build();

    assertDiscoveredEpisode(library, season.resolve(filename), new ExpectedEpisode(search, 1, 1));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Group/Harbor/Season 1/Harbor (2018) [tmdb-12345] - S01E01.mkv",
        "Harbor/Season 1/Harbor (2018) [tmdb-12345] - S01E01.mkv",
        "Harbor/Harbor.(2018).[tmdb-12345].S01E01.mkv",
        "Harbor (2018)/Season 1/Harbor [tmdb-12345] - S01E01.mkv",
        "Harbor [tmdb-12345]/Season 1/Harbor (2018) - S01E01.mkv",
        "Group/Harbor [tmdb-12345]/Season 1/Harbor (2018) - S01E01.mkv",
        "Harbor (2018)/Season 1/Harbor.2018.[tmdb-12345].S01E01.mkv",
        "Group/Harbor (2018)/Season 1/Harbor.2018.[tmdb-12345].S01E01.mkv"
      })
  @DisplayName("Should add the year and provider id when the filename repeats the folder title")
  void shouldAddYearAndProviderIdWhenFilenameRepeatsFolderTitle(String path) throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var file = FilepathCodec.decode(fileSystem, library.getFilepathUri()).resolve(path);
    var search =
        VideoFileParserResult.builder()
            .title("Harbor")
            .year("2018")
            .externalSource(ExternalSourceType.TMDB)
            .externalId("12345")
            .build();

    assertDiscoveredEpisode(library, file, new ExpectedEpisode(search, 1, 1));
  }

  @ParameterizedTest
  @ValueSource(strings = {"Harbor.Relay.S03E05.mkv", "Harbor.Relay.2018.S03E05.mkv"})
  @DisplayName("Should add the library folder's year and id when a season file repeats its title")
  void shouldAddLibraryFolderYearAndIdWhenSeasonFileRepeatsItsTitle(String filename)
      throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var root = fileSystem.getPath("/media/Harbor Relay (2018) [tmdb-12345]");
    library.setFilepathUri(FilepathCodec.encode(root));
    var search =
        VideoFileParserResult.builder()
            .title("Harbor Relay")
            .year("2018")
            .externalSource(ExternalSourceType.TMDB)
            .externalId("12345")
            .build();

    assertDiscoveredEpisode(
        library, root.resolve("Season 03").resolve(filename), new ExpectedEpisode(search, 3, 5));
  }

  @Test
  @DisplayName(
      "Should match the episode using the accented title when the filepath URI has a season folder")
  void shouldMatchEpisodeUsingAccentedTitleWhenFilepathUriHasSeasonFolder() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var expectedSearch = VideoFileParserResult.builder().title("Lumière Harbor").build();
    var searchResult =
        RemoteSearchResult.builder()
            .title("Lumière Harbor")
            .externalId("2002")
            .externalSourceType(ExternalSourceType.TMDB)
            .build();
    var metadataProvider =
        seriesMetadataProvider(
            library,
            searchResult,
            seasonDetailsBuilder()
                .seasonNumber(3)
                .episodes(List.of(episodeDetailsBuilder().episodeNumber(5).build()))
                .build());
    var service =
        libraryManagementServiceWith(movieFileProcessor, seriesFileProcessorWith(metadataProvider));
    var filepathUri =
        library.getFilepathUri()
            + "/Lumi%C3%A8re%20Harbor/S%C3%A6son%203/Lumiere.Harbor.S03E05.mkv";
    var seriesPath = pathWithDisplayName(filepathUri, "Lumiere.Harbor.S03E05.mkv");

    service.processDiscoveredFile(library.getId(), seriesPath);

    assertMatchedEpisode(seriesPath, expectedSearch.title());
    assertThat(matchedEpisodes.findAll())
        .singleElement()
        .extracting(Episode::getEpisodeNumber)
        .isEqualTo(5);
    assertThat(matchedSeasons.findAll())
        .singleElement()
        .extracting(season -> season.getSeasonNumber())
        .isEqualTo(3);
  }

  @Test
  @DisplayName("Should persist filename from filepath URI when Path display text is mangled")
  void shouldPersistFilenameFromFilepathUriWhenPathDisplayTextIsMangled() throws IOException {
    var movieFilename = "Café Meridian (2006) - [BLURAY-1080p][DTS 5.1].mkv";
    var filepathUri =
        "file:///library/Caf%C3%A9%20Meridian%20(2006)/"
            + "Caf%C3%A9%20Meridian%20(2006)%20-%20%5BBLURAY-1080p%5D%5BDTS%205.1%5D.mkv";
    var mangledFilename = "Caf�� Meridian (2006) - [BLURAY-1080p][DTS 5.1].mkv";
    var moviePath = pathWithDisplayName(filepathUri, mangledFilename);

    libraryManagementService.processDiscoveredFile(savedLibraryId, moviePath);

    assertThat(fakeMediaFileRepository.findFirstByFilepathUri(filepathUri))
        .get()
        .extracting(MediaFile::getFilename)
        .isEqualTo(movieFilename);
  }

  @Test
  @DisplayName("Should repair existing mangled filename from filepath URI when rescanned")
  void shouldRepairExistingMangledFilenameFromFilepathUriWhenRescanned() throws IOException {
    var movieFilename = "Café Meridian (2006) - [BLURAY-1080p][DTS 5.1].mkv";
    var rootPath = createRootLibraryDirectory();
    var moviePath = createMovieFile(rootPath, "Café Meridian (2006)", movieFilename);
    var filepathUri = FilepathCodec.encode(moviePath);

    fakeMediaFileRepository.save(
        MediaFile.builder()
            .libraryId(savedLibraryId)
            .filepathUri(filepathUri)
            .filename("Caf�� Meridian (2006) - [BLURAY-1080p][DTS 5.1].mkv")
            .status(MediaFileStatus.MATCHED)
            .build());

    libraryManagementService.processDiscoveredFile(savedLibraryId, moviePath);

    var repairedMediaFile = fakeMediaFileRepository.findFirstByFilepathUri(filepathUri);
    assertThat(repairedMediaFile).get().extracting(MediaFile::getFilename).isEqualTo(movieFilename);
  }

  @Test
  @DisplayName("Should throw when library not found for discovered file")
  void shouldThrowWhenLibraryNotFoundForDiscoveredFile() throws IOException {
    var rootPath = createRootLibraryDirectory();
    var moviePath = createMovieFile(rootPath, "Test", "Test (2024).mkv");

    var nonExistentId = UUID.randomUUID();

    assertThrows(
        LibraryNotFoundException.class,
        () -> libraryManagementService.processDiscoveredFile(nonExistentId, moviePath));
  }

  @Test
  @DisplayName("Should leave another library's file untouched when this library discovers it")
  void shouldLeaveAnotherLibrarysFileUntouchedWhenThisLibraryDiscoversIt() throws IOException {
    var rootPath = createRootLibraryDirectory();
    var moviePath = createMovieFile(rootPath, "About Time", "About Time (2013).mkv");
    var otherLibraryId = UUID.randomUUID();
    fakeMediaFileRepository.save(
        MediaFile.builder()
            .libraryId(otherLibraryId)
            .filepathUri(FilepathCodec.encode(moviePath))
            .filename("About Time (2013) old name.mkv")
            .status(MediaFileStatus.METADATA_UNAVAILABLE)
            .failureReason(ItemFailureReason.TEMPORARY)
            .build());
    when(tmdbMovieProvider.getAgentStrategy()).thenReturn(ExternalAgentStrategy.TMDB);
    when(tmdbMovieProvider.search(any(VideoFileParserResult.class)))
        .thenReturn(
            new Found(
                RemoteSearchResult.builder()
                    .title("About Time")
                    .externalId("456")
                    .externalSourceType(ExternalSourceType.TMDB)
                    .build()));
    when(tmdbMovieProvider.getMetadata(any(RemoteSearchResult.class), any(Library.class)))
        .thenReturn(
            new MetadataFetchOutcome.Found<>(
                MetadataFixture.<Movie>metadataResultBuilder()
                    .entity(Movie.builder().title("About Time").build())
                    .build()));

    libraryManagementService.processDiscoveredFile(savedLibraryId, moviePath);

    assertThat(fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(moviePath)))
        .get()
        .extracting(MediaFile::getLibraryId, MediaFile::getFilename, MediaFile::getStatus)
        .containsExactly(
            otherLibraryId, "About Time (2013) old name.mkv", MediaFileStatus.METADATA_UNAVAILABLE);
    assertThat(fakeMovieRepository.findAll()).isEmpty();
    assertThat(probeTaskRequests.requests()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should attach both versions to one movie when a library discovers the same title twice")
  void shouldAttachBothVersionsToOneMovieWhenLibraryDiscoversSameTitleTwice() throws IOException {
    var root = createRootLibraryDirectory();
    var folder = Files.createDirectories(root.resolve("Amber Harbor (2001)"));
    var first = Files.createFile(folder.resolve("Amber Harbor (2001) 1080p.mkv"));
    var second = Files.createFile(folder.resolve("Amber Harbor (2001) 2160p.mkv"));
    var service = amberHarborService();

    service.processDiscoveredFile(savedLibraryId, first);
    service.processDiscoveredFile(savedLibraryId, second);

    var files = fakeMediaFileRepository.findByLibraryId(savedLibraryId);
    assertThat(files)
        .hasSize(2)
        .extracting(MediaFile::getStatus)
        .containsOnly(MediaFileStatus.MATCHED);
    assertThat(fakeMovieRepository.findAll())
        .singleElement()
        .satisfies(movie -> {
          assertThat(files).extracting(MediaFile::getMediaId).containsOnly(movie.getId());
          assertThat(movie.getFiles())
              .extracting(MediaFile::getId)
              .containsExactlyInAnyOrderElementsOf(files.stream().map(MediaFile::getId).toList());
        });
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Harbor Relay - S01E10 - The Crossing [1080p].mkv",
        "Harbor Relay - S01E10 - The Crossing (1080p BluRay x265 GRP).mkv",
        "Harbor.Relay.S01E10.The.Crossing.2160p.WEB-DL.mkv",
        "1x10 - The Crossing.mp4"
      })
  @DisplayName("Should use the episode title from the file when TMDB omits the episode")
  void shouldUseTheEpisodeTitleFromTheFileWhenTmdbOmitsTheEpisode(String filename)
      throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var folder = Files.createDirectories(harborRelayFolderIn(library).resolve("Season 01"));
    var path = Files.createFile(folder.resolve(filename));
    var tmdb = new FakeTmdbHttpService();
    listHarborRelaySeasonsOnTmdb(tmdb, 1);

    serviceMatchingSeriesOn(tmdb, new MutableClock()).processDiscoveredFile(library.getId(), path);

    var file =
        fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(path)).orElseThrow();
    assertThat(matchedEpisodes.findById(file.getMediaId()).orElseThrow().getTitle())
        .isEqualTo("The Crossing");
  }

  @Test
  @DisplayName("Should keep both versions unmatched when TMDB omits their episode")
  void shouldKeepBothVersionsUnmatchedWhenTmdbOmitsTheirEpisode() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var folder = Files.createDirectories(harborRelayFolderIn(library).resolve("Season 01"));
    var first = Files.createFile(folder.resolve("Harbor.Relay.S01E10.1080p.mkv"));
    var second = Files.createFile(folder.resolve("Harbor.Relay.S01E10.2160p.mkv"));
    var tmdb = new FakeTmdbHttpService();
    listHarborRelaySeasonsOnTmdb(tmdb, 1);
    var service = serviceMatchingSeriesOn(tmdb, new MutableClock());

    service.processDiscoveredFile(library.getId(), first);
    service.processDiscoveredFile(library.getId(), second);

    var files = fakeMediaFileRepository.findByLibraryId(library.getId());
    assertThat(files)
        .hasSize(2)
        .extracting(MediaFile::getStatus)
        .containsOnly(MediaFileStatus.EPISODE_NOT_LISTED);
    assertThat(matchedEpisodes.findAll())
        .filteredOn(episode -> episode.getEpisodeNumber() == 10)
        .singleElement()
        .satisfies(episode -> {
          assertThat(episode.getTitle()).isEqualTo("Episode 10");
          assertThat(files).extracting(MediaFile::getMediaId).containsOnly(episode.getId());
        });
  }

  @Test
  @DisplayName("Should match a later episode when TMDB failed its season a minute earlier")
  void shouldMatchALaterEpisodeWhenTmdbFailedItsSeasonAMinuteEarlier() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var folder = Files.createDirectories(harborRelayFolderIn(library).resolve("Season 01"));
    var first = Files.createFile(folder.resolve("Harbor.Relay.S01E01.mkv"));
    var later = Files.createFile(folder.resolve("Harbor.Relay.S01E02.mkv"));
    var tmdb = new FakeTmdbHttpService();
    listHarborRelaySeasonsOnTmdb(tmdb, 1);
    tmdb.setTvSeasonDetailsFailure("2001", 1, new IOException("Connection reset"));
    var clock = new MutableClock();
    var service = serviceMatchingSeriesOn(tmdb, clock);
    service.processDiscoveredFile(library.getId(), first);
    tmdb.clearTvSeasonDetailsFailure("2001", 1);

    clock.advance(Duration.ofMinutes(1));
    service.processDiscoveredFile(library.getId(), later);

    assertThat(fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(first)))
        .as("TMDB failed the season when the first episode reached matching")
        .hasValueSatisfying(
            file -> assertThat(file.getStatus()).isEqualTo(MediaFileStatus.ENRICHMENT_FAILED));
    assertMatchedEpisode(later, "Harbor Relay");
  }

  @Test
  @DisplayName(
      "Should match an episode of a newly aired season when the season list is an hour old")
  void shouldMatchAnEpisodeOfANewlyAiredSeasonWhenTheSeasonListIsAnHourOld() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var seasonOne = Files.createDirectories(harborRelayFolderIn(library).resolve("Season 01"));
    var seasonTwo = Files.createDirectories(harborRelayFolderIn(library).resolve("Season 02"));
    var aired = Files.createFile(seasonOne.resolve("Harbor.Relay.S01E01.mkv"));
    var newlyAired = Files.createFile(seasonTwo.resolve("Harbor.Relay.S02E01.mkv"));
    var tmdb = new FakeTmdbHttpService();
    listHarborRelaySeasonsOnTmdb(tmdb, 1);
    var clock = new MutableClock();
    var service = serviceMatchingSeriesOn(tmdb, clock);
    service.processDiscoveredFile(library.getId(), aired);
    listHarborRelaySeasonsOnTmdb(tmdb, 1, 2);

    clock.advance(Duration.ofHours(1));
    service.processDiscoveredFile(library.getId(), newlyAired);

    assertMatchedEpisode(aired, "Harbor Relay");
    assertMatchedEpisode(newlyAired, "Harbor Relay");
  }

  @Test
  @DisplayName(
      "Should attach both versions to one episode when a library discovers the same episode twice")
  void shouldAttachBothVersionsToOneEpisodeWhenLibraryDiscoversSameEpisodeTwice()
      throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var folder = Files.createDirectories(harborRelayFolderIn(library).resolve("Season 01"));
    var first = Files.createFile(folder.resolve("Harbor.Relay.S01E01.1080p.mkv"));
    var second = Files.createFile(folder.resolve("Harbor.Relay.S01E01.2160p.mkv"));
    var provider =
        seriesMetadataProvider(
            library,
            RemoteSearchResult.builder()
                .title("Harbor Relay")
                .externalId("2001")
                .externalSourceType(ExternalSourceType.TMDB)
                .build(),
            seasonDetailsBuilder()
                .seasonNumber(1)
                .episodes(List.of(episodeDetailsBuilder().episodeNumber(1).build()))
                .build());
    var service =
        libraryManagementServiceWith(movieFileProcessor, seriesFileProcessorWith(provider));

    service.processDiscoveredFile(library.getId(), first);
    service.processDiscoveredFile(library.getId(), second);

    assertMatchedEpisode(first, "Harbor Relay");
    assertMatchedEpisode(second, "Harbor Relay");
    assertThat(matchedSeries.findAll()).hasSize(1);
    assertThat(matchedSeasons.findAll()).hasSize(1);
    assertThat(matchedEpisodes.findAll())
        .singleElement()
        .satisfies(episode -> {
          var files = fakeMediaFileRepository.findByLibraryId(library.getId());
          assertThat(files)
              .hasSize(2)
              .extracting(MediaFile::getMediaId)
              .containsOnly(episode.getId());
          assertThat(files)
              .extracting(MediaFile::getFilepathUri)
              .containsExactlyInAnyOrder(FilepathCodec.encode(first), FilepathCodec.encode(second));
        });
  }

  @Test
  @DisplayName(
      "Should leave the file to another library without side effects when that library stores"
          + " the same path first")
  void shouldLeaveTheFileToAnotherLibraryWithoutSideEffectsWhenThatLibraryStoresTheSamePathFirst()
      throws IOException {
    var other = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeLibrary());
    var path = createMovieFile(createRootLibraryDirectory(), "Shared", "Shared (2001).mkv");
    beforeInsertingMediaFile =
        file -> {
          if (savedLibraryId.equals(file.getLibraryId())) {
            fakeMediaFileRepository.save(
                MediaFile.builder()
                    .libraryId(other.getId())
                    .filepathUri(file.getFilepathUri())
                    .filename(file.getFilename())
                    .status(MediaFileStatus.UNMATCHED)
                    .build());
          }
        };
    var service =
        serviceBuilder()
            .libraryFileWalk(
                fileWalkBuilder()
                    .movieFileProcessor(movieFileProcessorWith(new RecordingMetadataProvider<>()))
                    .build())
            .build();

    service.processDiscoveredFile(savedLibraryId, path);

    assertThat(fakeMediaFileRepository.findAll())
        .singleElement()
        .extracting(MediaFile::getLibraryId, MediaFile::getStatus)
        .containsExactly(other.getId(), MediaFileStatus.UNMATCHED);
    assertThat(probeTaskRequests.requests()).isEmpty();
  }

  @Test
  @DisplayName("Should leave a matched file as it is when the file watcher discovers it again")
  void shouldLeaveAMatchedFileAsItIsWhenTheFileWatcherDiscoversItAgain() throws IOException {
    var rootPath = createRootLibraryDirectory();
    var moviePath = createMovieFile(rootPath, "Already Matched", "Already Matched (2024).mkv");

    fakeMediaFileRepository.save(
        MediaFile.builder()
            .libraryId(savedLibraryId)
            .filepathUri(FilepathCodec.encode(moviePath))
            .filename("Already Matched (2024).mkv")
            .status(MediaFileStatus.MATCHED)
            .build());

    libraryManagementService.processDiscoveredFile(savedLibraryId, moviePath);

    assertThat(fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(moviePath)))
        .get()
        .extracting(MediaFile::getStatus)
        .isEqualTo(MediaFileStatus.MATCHED);
    assertThat(fakeMovieRepository.findAll()).isEmpty();
  }

  @Test
  @DisplayName("Should create only one MediaFile when concurrent calls probe same filepath")
  void shouldCreateOnlyOneMediaFileWhenConcurrentCallsProbeSameFilepath() throws Exception {
    var rootPath = createRootLibraryDirectory();
    var path = createMovieFile(rootPath, "Concurrent Test", "Concurrent Test (2024).mkv");
    var barrier = new CyclicBarrier(2);
    BoundedTask.Action discover =
        () -> {
          barrier.await(5, TimeUnit.SECONDS);
          libraryManagementService.processDiscoveredFile(savedLibraryId, path);
        };

    try (var first = BoundedTask.start(discover);
        var second = BoundedTask.start(discover)) {
      first.await(SCAN_BOUND);
      second.await(SCAN_BOUND);
    }

    assertThat(fakeMediaFileRepository.findByLibraryId(savedLibraryId))
        .as("Expected exactly one MediaFile for the same filepath")
        .hasSize(1);
  }

  @Test
  @DisplayName("Should throw IllegalStateException when library has unsupported media type")
  void shouldThrowIllegalStateExceptionWhenLibraryHasUnsupportedMediaType() throws IOException {
    var otherTypeLibrary =
        fakeLibraryRepository.save(
            Library.builder()
                .name("Other Type Library")
                .backend(LibraryBackend.LOCAL)
                .status(LibraryStatus.HEALTHY)
                .filepathUri("file:///library/" + UUID.randomUUID())
                .externalAgentStrategy(ExternalAgentStrategy.TMDB)
                .type(MediaType.OTHER)
                .build());

    var libraryPath = FilepathCodec.decode(fileSystem, otherTypeLibrary.getFilepathUri());
    Files.createDirectories(libraryPath);
    var movieFolder = libraryPath.resolve("Test Movie");
    Files.createDirectory(movieFolder);
    var movieFile = movieFolder.resolve("Test Movie (2024).mkv");
    Files.createFile(movieFile);

    var libraryId = otherTypeLibrary.getId();

    assertThrows(
        IllegalStateException.class,
        () -> libraryManagementService.processDiscoveredFile(libraryId, movieFile));
  }

  @Nested
  @ResourceLock(Resources.LOCALE)
  @DisplayName("Turkish Default Locale Tests")
  class TurkishDefaultLocaleTests {

    private final Locale defaultLocale = Locale.getDefault();

    @BeforeEach
    void useTurkishDefaultLocale() {
      Locale.setDefault(Locale.forLanguageTag("tr-TR"));
    }

    @AfterEach
    void restoreDefaultLocale() {
      Locale.setDefault(defaultLocale);
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
          "Harbor [imdb-tt7654321]/Season 1/Harbor.S01E01.mkv",
          "Harbor/Harbor [imdb-tt7654321] - S01E01.mkv"
        })
    @DisplayName("Should search with the IMDb id when a series path has a lowercase tag")
    void shouldSearchWithImdbIdWhenSeriesPathHasLowercaseTag(String path) throws IOException {
      var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
      var file = FilepathCodec.decode(fileSystem, library.getFilepathUri()).resolve(path);
      var search =
          VideoFileParserResult.builder()
              .title("Harbor")
              .externalSource(ExternalSourceType.IMDB)
              .externalId("tt7654321")
              .build();

      assertDiscoveredEpisode(library, file, new ExpectedEpisode(search, 1, 1));
    }

    @Test
    @DisplayName("Should search with the IMDb id when a movie filename has a lowercase tag")
    void shouldSearchWithImdbIdWhenMovieFilenameHasLowercaseTag() throws IOException {
      assertThat(movieSearchesFor("Harbor (2018)/Harbor (2018) [imdb-tt7654321].mkv"))
          .containsExactly(
              VideoFileParserResult.builder()
                  .title("Harbor")
                  .year("2018")
                  .externalSource(ExternalSourceType.IMDB)
                  .externalId("tt7654321")
                  .build());
    }
  }

  @Nested
  @DisplayName("Add Library Tests")
  class AddLibraryTests {
    @Test
    @DisplayName("Should start the first scan again when the same library folder is added back")
    void shouldStartTheFirstScanAgainWhenTheSameLibraryFolderIsAddedBack() throws IOException {
      var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
      var root = placeTheLibraryIn(Files.createDirectories(fileSystem.getPath("/media/harbor")));
      var original = Instant.parse("2012-05-12T00:00:00Z");
      var file = harborVersion(root, "1080p", original);
      amberHarborService().processDiscoveredFile(savedLibraryId, file);
      library.setFirstScanPeriod(FirstScanPeriod.CLOSED);
      removeFile(library, file);
      assertThat(libraryManagementService.removeLibrary(identity, savedLibraryId))
          .isEqualTo(Outcome.accepted(savedLibraryId));

      var added =
          accepted(
              libraryManagementService.addLibrary(
                  identity,
                  LibraryFixtureCreator.unsavedLibraryBuilder()
                      .name("Returned")
                      .filepathUri(root.toString())
                      .build()));
      assertThat(added.getId()).isNotEqualTo(savedLibraryId);
      savedLibraryId = added.getId();
      var modified = original.plusSeconds(120);
      amberHarborService()
          .processDiscoveredFile(savedLibraryId, harborVersion(root, "720p", modified));

      assertThat(fakeMovieRepository.findAll())
          .extracting(Movie::getAddedAt)
          .containsExactly(modified);
    }

    @Test
    @DisplayName("Should reject with PathRequired when filepath is null")
    void shouldRejectWithPathRequiredWhenFilepathIsNull() {
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("Test Library")
              .filepathUri(null)
              .build();

      assertThat(libraryManagementService.addLibrary(identity, library))
          .isEqualTo(Outcome.rejected(new AddLibraryRejection.PathRequired()));
    }

    @Test
    @DisplayName("Should reject with PathRequired when filepath is blank")
    void shouldRejectWithPathRequiredWhenFilepathIsBlank() {
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("Test Library")
              .filepathUri("   ")
              .build();

      assertThat(libraryManagementService.addLibrary(identity, library))
          .isEqualTo(Outcome.rejected(new AddLibraryRejection.PathRequired()));
    }

    @Test
    @DisplayName("Should report every rejection when both name and path are missing")
    void shouldReportEveryRejectionWhenBothNameAndPathAreMissing() {
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder().name(" ").filepathUri(" ").build();
      var librariesBefore = fakeLibraryRepository.count();

      assertThat(libraryManagementService.addLibrary(identity, library))
          .isEqualTo(
              Outcome.rejected(
                  List.of(
                      new AddLibraryRejection.NameRequired(),
                      new AddLibraryRejection.PathRequired())));
      assertThat(fakeLibraryRepository.count()).isEqualTo(librariesBefore);
    }

    @Test
    @DisplayName("Should reject with NameRequired when the name is blank")
    void shouldRejectWithNameRequiredWhenNameIsBlank() throws IOException {
      var libraryPath = fileSystem.getPath("/media/unnamed-library");
      Files.createDirectories(libraryPath);
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("")
              .filepathUri(libraryPath.toString())
              .build();

      assertThat(libraryManagementService.addLibrary(identity, library))
          .isEqualTo(Outcome.rejected(new AddLibraryRejection.NameRequired()));
    }

    @Test
    @DisplayName("Should reject with NameRequired when the name is null")
    void shouldRejectWithNameRequiredWhenNameIsNull() throws IOException {
      var libraryPath = fileSystem.getPath("/media/null-name-library");
      Files.createDirectories(libraryPath);
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name(null)
              .filepathUri(libraryPath.toString())
              .build();

      assertThat(libraryManagementService.addLibrary(identity, library))
          .isEqualTo(Outcome.rejected(new AddLibraryRejection.NameRequired()));
    }

    @Test
    @DisplayName(
        "Should reject with PathAlreadyRegistered naming the library when another library uses"
            + " the path")
    void shouldRejectWithPathAlreadyRegisteredNamingLibraryWhenAnotherLibraryUsesPath()
        throws IOException {
      var libraryPath = fileSystem.getPath("/media/duplicate-library");
      Files.createDirectories(libraryPath);
      var firstLibrary =
          accepted(
              libraryManagementService.addLibrary(
                  identity,
                  LibraryFixtureCreator.unsavedLibraryBuilder()
                      .name("First Library")
                      .filepathUri(libraryPath.toString())
                      .build()));
      var duplicateLibrary =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("Duplicate Library")
              .filepathUri(libraryPath.toString())
              .build();
      var librariesBefore = fakeLibraryRepository.count();
      var eventsBefore = capturingEventPublisher.getEventsOfType(LibraryAddedEvent.class).size();

      var outcome = libraryManagementService.addLibrary(identity, duplicateLibrary);

      assertThat(outcome)
          .isEqualTo(
              Outcome.rejected(
                  new AddLibraryRejection.PathAlreadyRegistered(firstLibrary, libraryPath)));
      // Refused inside the unit, which rolls back: one commit (the first add), one rollback.
      assertThat(transactionManager.commits()).isEqualTo(1);
      assertThat(transactionManager.rollbacks()).isEqualTo(1);
      assertThat(fakeLibraryRepository.count()).isEqualTo(librariesBefore);
      assertThat(capturingEventPublisher.getEventsOfType(LibraryAddedEvent.class))
          .as("the refused add never reaches its publish")
          .hasSize(eventsBefore);
    }

    @Test
    @DisplayName("Should reject with PathAlreadyRegistered when paths are lexically equivalent")
    void shouldRejectWithPathAlreadyRegisteredWhenPathsAreLexicallyEquivalent() throws IOException {
      var libraryPath = fileSystem.getPath("/media/equivalent-library");
      Files.createDirectories(libraryPath);
      var firstLibrary =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("First Library")
              .filepathUri(libraryPath.toString())
              .build();
      var duplicateLibrary =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("Duplicate Library")
              .filepathUri(libraryPath.resolve(".").toString())
              .build();
      var registered = accepted(libraryManagementService.addLibrary(identity, firstLibrary));

      assertThat(libraryManagementService.addLibrary(identity, duplicateLibrary))
          .isEqualTo(
              Outcome.rejected(
                  new AddLibraryRejection.PathAlreadyRegistered(registered, libraryPath)));
    }

    @Test
    @DisplayName(
        "Should reject with an INSIDE overlap when the path is inside another library's path")
    void shouldRejectWithInsideOverlapWhenPathIsInsideAnotherLibrarysPath() throws IOException {
      var movies = registeredLibrary("Movies", "/media/movies");
      var action = Files.createDirectories(fileSystem.getPath("/media/movies/action"));

      var outcome = libraryManagementService.addLibrary(identity, unsavedLibraryAt(action));

      assertThat(outcome)
          .isEqualTo(
              Outcome.rejected(
                  new AddLibraryRejection.PathOverlap(
                      LibraryPathOverlap.INSIDE, movies, fileSystem.getPath("/media/movies"))));
    }

    @Test
    @DisplayName(
        "Should reject with a CONTAINS overlap when the path contains another library's path")
    void shouldRejectWithContainsOverlapWhenPathContainsAnotherLibrarysPath() throws IOException {
      var movies = registeredLibrary("Movies", "/media/movies");

      var outcome =
          libraryManagementService.addLibrary(
              identity, unsavedLibraryAt(fileSystem.getPath("/media")));

      assertThat(outcome)
          .isEqualTo(
              Outcome.rejected(
                  new AddLibraryRejection.PathOverlap(
                      LibraryPathOverlap.CONTAINS, movies, fileSystem.getPath("/media/movies"))));
    }

    @Test
    @DisplayName(
        "Should name every contained library in name order when the path contains several"
            + " libraries' paths")
    void shouldNameEveryContainedLibraryInNameOrderWhenPathContainsSeveralLibrariesPaths()
        throws IOException {
      var television = registeredLibrary("Television", "/media/tv");
      var movies = registeredLibrary("Movies", "/media/movies");

      var outcome =
          libraryManagementService.addLibrary(
              identity, unsavedLibraryAt(fileSystem.getPath("/media")));

      assertThat(outcome)
          .isEqualTo(
              Outcome.rejected(
                  List.of(
                      new AddLibraryRejection.PathOverlap(
                          LibraryPathOverlap.CONTAINS, movies, fileSystem.getPath("/media/movies")),
                      new AddLibraryRejection.PathOverlap(
                          LibraryPathOverlap.CONTAINS,
                          television,
                          fileSystem.getPath("/media/tv")))));
    }

    @Test
    @DisplayName(
        "Should accept a path when it shares only a name prefix with another library's path")
    void shouldAcceptPathWhenItSharesOnlyNamePrefixWithAnotherLibrarysPath() throws IOException {
      registeredLibrary("Movies", "/media/movies");
      var movies2 = Files.createDirectories(fileSystem.getPath("/media/movies2"));

      var outcome = libraryManagementService.addLibrary(identity, unsavedLibraryAt(movies2));

      assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    }

    @Test
    @DisplayName("Should accept a path when it names the same folders under another root")
    void shouldAcceptPathWhenItNamesSameFoldersUnderAnotherRoot() throws IOException {
      // The shared fixture library has a Unix path, which a Windows file system cannot read.
      fakeLibraryRepository.deleteById(savedLibraryId);
      var twoDrives = Configuration.windows().toBuilder().setRoots("C:\\", "D:\\").build();
      try (var twoDriveFileSystem = Jimfs.newFileSystem(twoDrives)) {
        Files.createDirectories(twoDriveFileSystem.getPath("C:\\media\\movies"));
        Files.createDirectories(twoDriveFileSystem.getPath("D:\\media\\movies"));
        // Every library folder sits in the media root, so the media root moves between the adds.
        accepted(
            serviceWith(twoDriveFileSystem, "C:\\media")
                .addLibrary(identity, libraryNamed("Movies", "C:\\media\\movies")));

        var outcome =
            serviceWith(twoDriveFileSystem, "D:\\media")
                .addLibrary(identity, libraryNamed("Films", "D:\\media\\movies"));

        assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
      }
    }

    @Test
    @DisplayName(
        "Should reject with an INSIDE overlap when the path reaches the library through dot"
            + " segments and a trailing separator")
    void shouldRejectWithInsideOverlapWhenPathReachesLibraryThroughDotSegmentsAndTrailingSeparator()
        throws IOException {
      var movies = registeredLibrary("Movies", "/media/movies");
      Files.createDirectories(fileSystem.getPath("/media/tv"));
      Files.createDirectories(fileSystem.getPath("/media/movies/action"));
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("Action")
              .filepathUri("/media/tv/.././movies/action/")
              .build();

      var outcome = libraryManagementService.addLibrary(identity, library);

      assertThat(outcome)
          .isEqualTo(
              Outcome.rejected(
                  new AddLibraryRejection.PathOverlap(
                      LibraryPathOverlap.INSIDE, movies, fileSystem.getPath("/media/movies"))));
    }

    @Test
    @DisplayName(
        "Should store no library, publish no event and schedule no scan when the path overlaps"
            + " another library's path")
    void shouldStoreNoLibraryPublishNoEventAndScheduleNoScanWhenPathOverlapsAnotherLibrarysPath()
        throws IOException {
      registeredLibrary("Movies", "/media/movies");
      var action = Files.createDirectories(fileSystem.getPath("/media/movies/action"));
      var librariesBefore = fakeLibraryRepository.count();
      var eventsBefore = capturingEventPublisher.getEventsOfType(LibraryAddedEvent.class).size();
      var scansBefore = libraryOperationScheduling.scheduledExecutions().size();

      libraryManagementService.addLibrary(identity, unsavedLibraryAt(action));

      assertThat(fakeLibraryRepository.count()).isEqualTo(librariesBefore);
      assertThat(capturingEventPublisher.getEventsOfType(LibraryAddedEvent.class))
          .hasSize(eventsBefore);
      assertThat(libraryOperationScheduling.scheduledExecutions()).hasSize(scansBefore);
      assertThat(transactionManager.rollbacks()).isEqualTo(1);
    }

    static Stream<Arguments> fileSystemsThatIgnoreLetterCase() {
      var caseFoldingUnix =
          Configuration.unix().toBuilder()
              .setNameCanonicalNormalization(PathNormalization.CASE_FOLD_ASCII)
              .build();
      return Stream.of(
          Arguments.of(Named.of("macOS", Configuration.osX())),
          Arguments.of(Named.of("Linux with case folding", caseFoldingUnix)));
    }

    @ParameterizedTest
    @MethodSource("fileSystemsThatIgnoreLetterCase")
    @DisplayName(
        "Should store the path with the names the file system stores when the given path differs in"
            + " letter case on a file system that ignores letter case")
    void
        shouldStorePathWithNamesFileSystemStoresWhenGivenPathDiffersInLetterCaseOnFileSystemThatIgnoresLetterCase(
            Configuration configuration) throws IOException {
      // The shared fixture library has a path on another file system.
      fakeLibraryRepository.deleteById(savedLibraryId);
      try (var caseIgnoring = Jimfs.newFileSystem(configuration)) {
        var folder = Files.createDirectories(caseIgnoring.getPath("/media/Movies"));
        for (var sibling : List.of("/Archive", "/media/Anime", "/media/Films", "/media/TV")) {
          Files.createDirectories(caseIgnoring.getPath(sibling));
        }

        var library =
            accepted(
                serviceWith(caseIgnoring)
                    .addLibrary(identity, libraryNamed("Movies", "/MEDIA/movies")));

        assertThat(library.getFilepathUri()).isEqualTo(FilepathCodec.encode(folder));
      }
    }

    // Jimfs folds letter case in Path.startsWith, unlike the JDK, so these tests use the real
    // temporary directory and run only where it ignores letter case.
    @Test
    @DisplayName(
        "Should reject with PathAlreadyRegistered when the path names another library's folder in"
            + " other letter case on a file system that ignores letter case")
    void
        shouldRejectWithPathAlreadyRegisteredWhenPathNamesAnotherLibrarysFolderInOtherLetterCaseOnFileSystemThatIgnoresLetterCase(
            @TempDir Path media) throws IOException {
      var folder = Files.createDirectory(media.resolve("Movies"));
      assumeIgnoresLetterCase(media);
      var service = serviceWithMediaRoot(media);
      var movies =
          accepted(service.addLibrary(identity, libraryNamed("Movies", folder.toString())));

      var outcome =
          service.addLibrary(identity, libraryNamed("Films", media.resolve("MOVIES").toString()));

      assertThat(outcome)
          .isEqualTo(
              Outcome.rejected(new AddLibraryRejection.PathAlreadyRegistered(movies, folder)));
    }

    @Test
    @DisplayName(
        "Should reject with an INSIDE overlap when the path names a folder inside another library's"
            + " folder in other letter case on a file system that ignores letter case")
    void
        shouldRejectWithInsideOverlapWhenPathNamesFolderInsideAnotherLibrarysFolderInOtherLetterCaseOnFileSystemThatIgnoresLetterCase(
            @TempDir Path media) throws IOException {
      var folder = Files.createDirectory(media.resolve("Movies"));
      Files.createDirectory(folder.resolve("Action"));
      assumeIgnoresLetterCase(media);
      var service = serviceWithMediaRoot(media);
      var movies =
          accepted(service.addLibrary(identity, libraryNamed("Movies", folder.toString())));

      var outcome =
          service.addLibrary(
              identity, libraryNamed("Action", media.resolve("MOVIES/ACTION").toString()));

      assertThat(outcome)
          .isEqualTo(
              Outcome.rejected(
                  new AddLibraryRejection.PathOverlap(LibraryPathOverlap.INSIDE, movies, folder)));
    }

    @Test
    @DisplayName(
        "Should reject with a CONTAINS overlap when the path names a folder around another"
            + " library's folder in other letter case on a file system that ignores letter case")
    void
        shouldRejectWithContainsOverlapWhenPathNamesFolderAroundAnotherLibrarysFolderInOtherLetterCaseOnFileSystemThatIgnoresLetterCase(
            @TempDir Path media) throws IOException {
      var folder = Files.createDirectories(media.resolve("Movies/Action"));
      assumeIgnoresLetterCase(media);
      var service = serviceWithMediaRoot(media);
      var action =
          accepted(service.addLibrary(identity, libraryNamed("Action", folder.toString())));

      var outcome =
          service.addLibrary(identity, libraryNamed("Movies", media.resolve("MOVIES").toString()));

      assertThat(outcome)
          .isEqualTo(
              Outcome.rejected(
                  new AddLibraryRejection.PathOverlap(
                      LibraryPathOverlap.CONTAINS, action, folder)));
    }

    @Test
    @DisplayName(
        "Should accept a path that differs only in letter case when the file system respects"
            + " letter case")
    void shouldAcceptPathThatDiffersOnlyInLetterCaseWhenFileSystemRespectsLetterCase()
        throws IOException {
      Files.createDirectories(fileSystem.getPath("/media/Movies"));
      Files.createDirectories(fileSystem.getPath("/media/movies"));
      accepted(
          libraryManagementService.addLibrary(identity, libraryNamed("Movies", "/media/Movies")));

      var outcome =
          libraryManagementService.addLibrary(identity, libraryNamed("Films", "/media/movies"));

      assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    }

    @Test
    @DisplayName("Should reject with PathNotFound when path does not exist on disk")
    void shouldRejectWithPathNotFoundWhenPathDoesNotExist() {
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("Test Library")
              .filepathUri("/nonexistent/path")
              .build();

      assertThat(libraryManagementService.addLibrary(identity, library))
          .isEqualTo(Outcome.rejected(new AddLibraryRejection.PathNotFound()));
    }

    @Test
    @DisplayName("Should reject with PathNotFound when the path cannot be parsed")
    void shouldRejectWithPathNotFoundWhenPathCannotBeParsed() {
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("Test Library")
              .filepathUri("bad\u0000path")
              .build();

      assertThat(libraryManagementService.addLibrary(identity, library))
          .isEqualTo(Outcome.rejected(new AddLibraryRejection.PathNotFound()));
    }

    @Test
    @DisplayName("Should reject with PathNotDirectory when path is a file")
    void shouldRejectWithPathNotDirectoryWhenPathIsFile() throws IOException {
      var filePath = fileSystem.getPath("/library/file.txt");
      Files.createDirectories(filePath.getParent());
      Files.createFile(filePath);
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("Test Library")
              .filepathUri(filePath.toString())
              .build();

      assertThat(libraryManagementService.addLibrary(identity, library))
          .isEqualTo(Outcome.rejected(new AddLibraryRejection.PathNotDirectory()));
    }

    // Jimfs diverges from the JDK's link semantics, so these tests use the real file system.
    @Test
    @DisplayName(
        "Should reject with PathThroughSoftLink when a folder between the media root and the path"
            + " is a soft link")
    void shouldRejectWithPathThroughSoftLinkWhenAFolderBetweenTheMediaRootAndThePathIsASoftLink(
        @TempDir Path temp) throws IOException {
      var mediaRoot = Files.createDirectory(temp.resolve("media"));
      var elsewhere = Files.createDirectory(temp.resolve("elsewhere"));
      Files.createDirectory(elsewhere.resolve("Movies"));
      var linkedFolder = Files.createSymbolicLink(mediaRoot.resolve("Linked"), elsewhere);
      var service = serviceWithMediaRoot(mediaRoot);

      var outcome =
          service.addLibrary(
              identity, libraryNamed("Movies", linkedFolder.resolve("Movies").toString()));

      assertThat(outcome)
          .isEqualTo(Outcome.rejected(new AddLibraryRejection.PathThroughSoftLink()));
      assertThat(fakeLibraryRepository.findAll()).hasSize(1);
    }

    @Test
    @DisplayName("Should reject with PathThroughSoftLink when the path is a soft link")
    void shouldRejectWithPathThroughSoftLinkWhenThePathIsASoftLink(@TempDir Path temp)
        throws IOException {
      var mediaRoot = Files.createDirectory(temp.resolve("media"));
      var target = Files.createDirectories(temp.resolve("elsewhere/Movies"));
      var linkedLibraryFolder = Files.createSymbolicLink(mediaRoot.resolve("Movies"), target);
      var service = serviceWithMediaRoot(mediaRoot);

      var outcome =
          service.addLibrary(identity, libraryNamed("Movies", linkedLibraryFolder.toString()));

      assertThat(outcome)
          .isEqualTo(Outcome.rejected(new AddLibraryRejection.PathThroughSoftLink()));
    }

    @Test
    @DisplayName("Should accept the path when only the way to the media root passes a soft link")
    void shouldAcceptThePathWhenOnlyTheWayToTheMediaRootPassesASoftLink(@TempDir Path temp)
        throws IOException {
      var realMediaRoot = Files.createDirectory(temp.resolve("real-media"));
      Files.createDirectory(realMediaRoot.resolve("Movies"));
      var mediaRoot = Files.createSymbolicLink(temp.resolve("media"), realMediaRoot);
      var service = serviceWithMediaRoot(mediaRoot);

      var library =
          accepted(
              service.addLibrary(
                  identity, libraryNamed("Movies", mediaRoot.resolve("Movies").toString())));

      assertThat(library.getFilepathUri())
          .isEqualTo(FilepathCodec.encode(mediaRoot.resolve("Movies")));
    }

    @Test
    @DisplayName(
        "Should reject with PathThroughSoftLink and schedule no scan when the path is the media"
            + " root and the media root is a soft link")
    void shouldRejectWithPathThroughSoftLinkWhenThePathIsTheMediaRootAndTheMediaRootIsASoftLink(
        @TempDir Path temp) throws IOException {
      var realMediaRoot = Files.createDirectory(temp.resolve("real-media"));
      Files.createDirectory(realMediaRoot.resolve("Movies (2001)"));
      var mediaRoot = Files.createSymbolicLink(temp.resolve("media"), realMediaRoot);
      var service = serviceWithMediaRoot(mediaRoot);

      var outcome = service.addLibrary(identity, libraryNamed("Media", mediaRoot.toString()));

      assertThat(outcome)
          .isEqualTo(Outcome.rejected(new AddLibraryRejection.PathThroughSoftLink()));
      assertThat(libraryOperationScheduling.scheduledExecutions()).isEmpty();
    }

    @Test
    @DisplayName(
        "Should reject with PathOutsideMediaRoot and add no library when the folder is outside the"
            + " media root")
    void shouldRejectWithPathOutsideMediaRootAndAddNoLibraryWhenTheFolderIsOutsideTheMediaRoot(
        @TempDir Path temp) throws IOException {
      var mediaRoot = Files.createDirectory(temp.resolve("media"));
      var outside = Files.createDirectories(temp.resolve("elsewhere/Movies"));
      var librariesBefore = fakeLibraryRepository.count();

      var outcome =
          serviceWithMediaRoot(mediaRoot)
              .addLibrary(identity, libraryNamed("Movies", outside.toString()));

      assertThat(outcome)
          .isEqualTo(Outcome.rejected(new AddLibraryRejection.PathOutsideMediaRoot(mediaRoot)));
      assertThat(fakeLibraryRepository.count()).isEqualTo(librariesBefore);
      assertThat(libraryOperationScheduling.scheduledExecutions()).isEmpty();
    }

    @Test
    @DisplayName(
        "Should reject with PathOutsideMediaRoot when the folder's name only begins with the media"
            + " root's name")
    void shouldRejectWithPathOutsideMediaRootWhenTheFolderNameOnlyBeginsWithTheMediaRootName(
        @TempDir Path temp) throws IOException {
      var mediaRoot = Files.createDirectory(temp.resolve("media"));
      var sibling = Files.createDirectory(temp.resolve("media-archive"));

      var outcome =
          serviceWithMediaRoot(mediaRoot)
              .addLibrary(identity, libraryNamed("Archive", sibling.toString()));

      assertThat(outcome)
          .isEqualTo(Outcome.rejected(new AddLibraryRejection.PathOutsideMediaRoot(mediaRoot)));
    }

    @Test
    @DisplayName(
        "Should reject with PathOutsideMediaRoot when dot segments lead out of the media root")
    void shouldRejectWithPathOutsideMediaRootWhenDotSegmentsLeadOutOfTheMediaRoot(
        @TempDir Path temp) throws IOException {
      var mediaRoot = Files.createDirectory(temp.resolve("media"));
      Files.createDirectory(temp.resolve("elsewhere"));

      var outcome =
          serviceWithMediaRoot(mediaRoot)
              .addLibrary(
                  identity,
                  libraryNamed("Elsewhere", mediaRoot.resolve("../elsewhere").toString()));

      assertThat(outcome)
          .isEqualTo(Outcome.rejected(new AddLibraryRejection.PathOutsideMediaRoot(mediaRoot)));
    }

    @Test
    @DisplayName("Should accept the media root itself when it is the library folder")
    void shouldAcceptTheMediaRootItselfWhenItIsTheLibraryFolder(@TempDir Path temp)
        throws IOException {
      var mediaRoot = Files.createDirectory(temp.resolve("media"));

      var library =
          accepted(
              serviceWithMediaRoot(mediaRoot)
                  .addLibrary(identity, libraryNamed("Media", mediaRoot.toString())));

      assertThat(library.getFilepathUri()).isEqualTo(FilepathCodec.encode(mediaRoot));
    }

    @Test
    @DisplayName("Should reject with PathNotReadable when the filesystem denies access")
    void shouldRejectWithPathNotReadableWhenFilesystemDeniesAccess() {
      var deniedService = serviceWith(new SecurityExceptionFileSystem(fileSystem));
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("Test Library")
              .filepathUri("/denied")
              .build();

      assertThat(deniedService.addLibrary(identity, library))
          .isEqualTo(Outcome.rejected(new AddLibraryRejection.PathNotReadable()));
    }

    @Test
    @DisplayName("Should reject with PathNotReadable when a folder above the path cannot be listed")
    void shouldRejectWithPathNotReadableWhenFolderAbovePathCannotBeListed() throws IOException {
      Files.createDirectories(fileSystem.getPath("/media/movies"));
      var unlistableFileSystem = SecurityExceptionFileSystem.unlistingFolders(fileSystem);

      var outcome =
          serviceWith(unlistableFileSystem)
              .addLibrary(identity, libraryNamed("Movies", "/media/movies"));

      assertThat(outcome).isEqualTo(Outcome.rejected(new AddLibraryRejection.PathNotReadable()));
    }

    @Test
    @DisplayName("Should reject with PathNotReadable when the directory is not readable")
    void shouldRejectWithPathNotReadableWhenDirectoryIsNotReadable() throws IOException {
      var unreadablePath = fileSystem.getPath("/unreadable-library");
      Files.createDirectories(unreadablePath);
      var unreadableFileSystem = SecurityExceptionFileSystem.reportingUnreadable(fileSystem);
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("Unreadable Library")
              .filepathUri("/unreadable-library")
              .build();

      assertThat(serviceWith(unreadableFileSystem).addLibrary(identity, library))
          .isEqualTo(Outcome.rejected(new AddLibraryRejection.PathNotReadable()));
    }

    @Test
    @DisplayName("Should save library and return a generated ID when input is valid")
    void shouldSaveLibraryAndReturnGeneratedIdWhenInputIsValid() throws IOException {
      var newLibraryPath = fileSystem.getPath("/media/new-library");
      Files.createDirectories(newLibraryPath);
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("New Library")
              .filepathUri(newLibraryPath.toString())
              .build();

      var savedLibrary = accepted(libraryManagementService.addLibrary(identity, library));

      assertThat(savedLibrary.getId()).isNotNull();
      assertThat(fakeLibraryRepository.findById(savedLibrary.getId())).isPresent();
      assertThat(transactionManager.commits()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should authorize add library with the authenticated identity")
    void shouldAuthorizeAddLibraryWithAuthenticatedIdentity() throws IOException {
      var newLibraryPath = fileSystem.getPath("/media/authorized-library");
      Files.createDirectories(newLibraryPath);
      var library =
          LibraryFixtureCreator.buildUnsavedLibrary(
              "Authorized Library", newLibraryPath.toString());

      libraryManagementService.addLibrary(identity, library);

      assertThat(libraryMutationTransaction.executions())
          .singleElement()
          .satisfies(execution -> {
            assertThat(execution.identity()).isEqualTo(identity);
            assertThat(execution.intent()).isEqualTo(new Intent.AddLibrary());
          });
    }

    @Test
    @DisplayName("Should store filepathUri as encoded URI when adding library")
    void shouldStoreFilepathUriAsEncodedUriWhenAddingLibrary() throws IOException {
      var newLibraryPath = fileSystem.getPath("/media/encoded-library");
      Files.createDirectories(newLibraryPath);
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("Encoded Library")
              .filepathUri(newLibraryPath.toString())
              .build();

      var savedLibrary = accepted(libraryManagementService.addLibrary(identity, library));

      var persisted = fakeLibraryRepository.findById(savedLibrary.getId()).orElseThrow();
      assertThat(persisted.getFilepathUri()).startsWith("jimfs://");
    }

    @Test
    @DisplayName("Should return the library SCANNING with its first scan scheduled when added")
    void shouldReturnTheLibraryScanningWithItsFirstScanScheduledWhenAdded() throws IOException {
      var newLibraryPath = fileSystem.getPath("/media/new-library");
      Files.createDirectories(newLibraryPath);
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("New Library")
              .filepathUri(newLibraryPath.toString())
              .build();

      var savedLibrary = accepted(libraryManagementService.addLibrary(identity, library));

      assertThat(savedLibrary.getStatus()).isEqualTo(LibraryStatus.SCANNING);
      assertThat(fakeLibraryRepository.findById(savedLibrary.getId()).orElseThrow().getStatus())
          .isEqualTo(LibraryStatus.SCANNING);
      var firstScan = libraryOperations.operationFor(savedLibrary.getId()).orElseThrow();
      assertThat(firstScan.kind()).isEqualTo(LibraryOperationKind.SCAN);
      assertThat(firstScan.statusBeforeOperation()).isEqualTo(LibraryStatus.HEALTHY);
      assertThat(libraryOperationScheduling.scheduledExecutions()).containsExactly(firstScan.id());
      assertThat(capturingEventPublisher.getEventsOfType(LibraryStatusChangedEvent.class))
          .extracting(LibraryStatusChangedEvent::libraryId)
          .containsExactly(savedLibrary.getId());
    }

    @Test
    @DisplayName(
        "Should throw LibraryOperationNotStartedException and roll back the add when the first"
            + " scan cannot be scheduled")
    void shouldThrowLibraryOperationNotStartedAndRollBackTheAddWhenTheFirstScanCannotBeScheduled()
        throws IOException {
      var newLibraryPath = fileSystem.getPath("/media/unscheduled-library");
      Files.createDirectories(newLibraryPath);
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("Unscheduled Library")
              .filepathUri(newLibraryPath.toString())
              .build();
      var schedulingFailure =
          new LibraryOperationNotScheduledException(
              UUID.randomUUID(), new IllegalStateException("task table unavailable"));
      libraryOperationScheduling.failNextWith(schedulingFailure);

      var thrown = catchThrowable(() -> libraryManagementService.addLibrary(identity, library));

      assertThat(thrown)
          .isInstanceOf(LibraryOperationNotStartedException.class)
          .hasCause(schedulingFailure);
      assertThat(transactionManager.commits()).isZero();
      assertThat(transactionManager.rollbacks()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should store no first scan when the add is refused for a registered path")
    void shouldStoreNoFirstScanWhenTheAddIsRefusedForARegisteredPath() throws IOException {
      var libraryPath = fileSystem.getPath("/media/registered-library");
      Files.createDirectories(libraryPath);
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("Registered Library")
              .filepathUri(libraryPath.toString())
              .build();
      var registered = accepted(libraryManagementService.addLibrary(identity, library));

      var duplicate =
          libraryManagementService.addLibrary(identity, library.toBuilder().name("Twin").build());

      assertThat(duplicate)
          .isEqualTo(
              Outcome.rejected(
                  new AddLibraryRejection.PathAlreadyRegistered(registered, libraryPath)));
      assertThat(libraryOperationScheduling.scheduledExecutions()).hasSize(1);
    }

    @Test
    @DisplayName("Should publish LibraryAddedEvent with the persisted ID when library is added")
    void shouldPublishLibraryAddedEventWhenLibraryIsAdded() throws IOException {
      var newLibraryPath = fileSystem.getPath("/media/event-library");
      Files.createDirectories(newLibraryPath);
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("Event Library")
              .filepathUri(newLibraryPath.toString())
              .build();
      assertThat(library.getId()).as("Input library should not have an ID").isNull();

      var savedLibrary = accepted(libraryManagementService.addLibrary(identity, library));

      var events = capturingEventPublisher.getEventsOfType(LibraryAddedEvent.class);
      assertThat(events).hasSize(1);
      assertThat(events.getFirst().libraryId()).isEqualTo(savedLibrary.getId()).isNotNull();
    }

    @Test
    @DisplayName("Should not mutate input library when adding")
    void shouldNotMutateInputLibraryWhenAdding() throws IOException {
      var newLibraryPath = fileSystem.getPath("/media/no-mutate");
      Files.createDirectories(newLibraryPath);
      var library =
          LibraryFixtureCreator.unsavedLibraryBuilder()
              .name("Test Library")
              .filepathUri(newLibraryPath.toString())
              .build();

      libraryManagementService.addLibrary(identity, library);

      assertThat(library.getStatus()).as("Input library should not be mutated").isNull();
    }

    private Library accepted(Outcome<Library, AddLibraryRejection> outcome) {
      assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
      return ((Outcome.Accepted<Library, AddLibraryRejection>) outcome).result();
    }

    private Library registeredLibrary(String name, String folder) throws IOException {
      var path = Files.createDirectories(fileSystem.getPath(folder));
      return accepted(
          libraryManagementService.addLibrary(
              identity,
              LibraryFixtureCreator.unsavedLibraryBuilder()
                  .name(name)
                  .filepathUri(path.toString())
                  .build()));
    }

    private static void assumeIgnoresLetterCase(Path folder) {
      var otherLetterCase = folder.resolveSibling(folder.getFileName().toString().toUpperCase());
      assumeTrue(Files.isDirectory(otherLetterCase), "the temporary directory ignores letter case");
    }

    private static Library libraryNamed(String name, String filepath) {
      return LibraryFixtureCreator.unsavedLibraryBuilder().name(name).filepathUri(filepath).build();
    }

    private static Library unsavedLibraryAt(Path folder) {
      return LibraryFixtureCreator.unsavedLibraryBuilder()
          .name("Added")
          .filepathUri(folder.toString())
          .build();
    }
  }

  @Nested
  @DisplayName("Remove Library Tests")
  class RemoveLibraryTests {

    @Test
    @DisplayName(
        "Should publish LibraryRemovedEvent with the library ID and media file IDs when library is"
            + " removed")
    void shouldPublishLibraryRemovedEventWhenLibraryIsRemoved() {
      var mediaFile =
          fakeMediaFileRepository.save(
              MediaFile.builder()
                  .libraryId(savedLibraryId)
                  .filepathUri("/library/movie.mkv")
                  .filename("movie.mkv")
                  .status(MediaFileStatus.MATCHED)
                  .build());

      var outcome = libraryManagementService.removeLibrary(identity, savedLibraryId);

      assertThat(outcome).isEqualTo(Outcome.accepted(savedLibraryId));
      assertThat(fakeLibraryRepository.findById(savedLibraryId)).isEmpty();
      var events = capturingEventPublisher.getEventsOfType(LibraryRemovedEvent.class);
      assertThat(events).hasSize(1);
      assertThat(events.getFirst().libraryId()).isEqualTo(savedLibraryId);
      assertThat(events.getFirst().mediaFileIds()).containsExactly(mediaFile.getId());
    }

    @Test
    @DisplayName(
        "Should publish LibraryRemovedEvent with empty media file IDs when library has no media"
            + " files")
    void shouldPublishLibraryRemovedEventWithEmptyMediaFileIdsWhenNoMediaFiles() {
      libraryManagementService.removeLibrary(identity, savedLibraryId);

      var events = capturingEventPublisher.getEventsOfType(LibraryRemovedEvent.class);
      assertThat(events).hasSize(1);
      assertThat(events.getFirst().mediaFileIds()).isEmpty();
    }

    @Test
    @DisplayName(
        "Should refuse removal and publish no LibraryRemovedEvent when library does not exist")
    void shouldRefuseRemovalAndPublishNoLibraryRemovedEventWhenLibraryDoesNotExist() {
      var nonExistentId = UUID.randomUUID();

      var outcome = libraryManagementService.removeLibrary(identity, nonExistentId);

      assertThat(outcome)
          .isEqualTo(Outcome.rejected(new LibraryOperationRejection.LibraryNotFound()));
      var events = capturingEventPublisher.getEventsOfType(LibraryRemovedEvent.class);
      assertThat(events).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(LibraryOperationKind.class)
    @DisplayName("Should refuse removal and keep the library while a library operation runs")
    void shouldRefuseRemovalAndKeepTheLibraryWhileALibraryOperationRuns(
        LibraryOperationKind runningKind) {
      libraryOperations.storeLibraryOperation(
          switch (runningKind) {
            case SCAN -> NewLibraryOperation.scan(savedLibraryId);
            case REFRESH -> NewLibraryOperation.refresh(savedLibraryId, ImageRefreshMode.PRESERVE);
          });

      var outcome = libraryManagementService.removeLibrary(identity, savedLibraryId);

      assertThat(outcome)
          .isEqualTo(
              Outcome.rejected(
                  new LibraryOperationRejection.LibraryBusy(
                      runningKind.busyStatus(), runningKind)));
      assertThat(fakeLibraryRepository.findById(savedLibraryId)).isPresent();
      assertThat(capturingEventPublisher.getEventsOfType(LibraryRemovedEvent.class)).isEmpty();
    }

    @Test
    @DisplayName(
        "Should let the failure escape and keep the library when the removal breaks a foreign key")
    void shouldLetTheFailureEscapeAndKeepTheLibraryWhenTheRemovalBreaksAForeignKey() {
      var message = "update or delete on table \"library\" violates foreign key constraint";
      var violation =
          new DataIntegrityViolationException(
              message,
              new ConstraintViolationException(
                  message, new SQLException(message, "23503"), "fk_library"));
      beforeDeletingLibrary =
          _ -> {
            throw violation;
          };

      var thrown =
          catchThrowable(() -> libraryManagementService.removeLibrary(identity, savedLibraryId));

      assertThat(thrown).isSameAs(violation);
      assertThat(fakeLibraryRepository.findById(savedLibraryId)).isPresent();
      assertThat(capturingEventPublisher.getEventsOfType(LibraryRemovedEvent.class)).isEmpty();
    }
  }

  private RecordingSeriesMetadataProvider seriesMetadataProvider(
      Library library, RemoteSearchResult searchResult, SeasonDetails season) {
    var provider = new RecordingSeriesMetadataProvider();
    provider.willReturnSearchResultFor(
        VideoFileParserResult.builder().title(searchResult.title()).build(), searchResult);
    provider.willReturnMetadataFor(
        searchResult.externalId(),
        () ->
            MetadataFixture.<Series>metadataResultBuilder()
                .entity(
                    Series.builder()
                        .title(searchResult.title())
                        .library(library)
                        .externalIds(
                            Set.of(
                                ExternalIdentifier.builder()
                                    .externalSourceType(ExternalSourceType.TMDB)
                                    .externalId(searchResult.externalId())
                                    .build()))
                        .build())
                .build());
    provider.willReturnSeasonDetailsFor(searchResult.externalId(), season);
    return provider;
  }

  private Path harborRelayFolderIn(Library library) {
    return FilepathCodec.decode(fileSystem, library.getFilepathUri()).resolve("Harbor Relay");
  }

  private LibraryManagementService serviceMatchingSeriesOn(
      FakeTmdbHttpService tmdb, MutableClock clock) {
    var provider = new TMDBSeriesProvider(tmdb, new TmdbSearchDelegate(tmdb), clock);
    return libraryManagementServiceWith(movieFileProcessor, seriesFileProcessorWith(provider));
  }

  private static void listHarborRelaySeasonsOnTmdb(FakeTmdbHttpService tmdb, int... seasonNumbers) {
    tmdb.setTvSearchResponse(
        null,
        TmdbTvSearchResults.builder()
            .results(
                List.of(
                    TmdbTvSearchResult.builder()
                        .id(2001)
                        .name("Harbor Relay")
                        .popularity(1.0)
                        .build()))
            .build());
    tmdb.setTvSeriesMetadata(
        "2001",
        TmdbTvSeries.builder()
            .id(2001)
            .name("Harbor Relay")
            .seasons(
                Arrays.stream(seasonNumbers)
                    .mapToObj(number -> TmdbTvSeasonSummary.builder().seasonNumber(number).build())
                    .toList())
            .build());
    for (var number : seasonNumbers) {
      tmdb.setTvSeasonDetails(
          "2001",
          number,
          TmdbTvSeason.builder()
              .name("Season " + number)
              .seasonNumber(number)
              .episodes(
                  List.of(
                      TmdbTvEpisode.builder().episodeNumber(1).name("First").build(),
                      TmdbTvEpisode.builder().episodeNumber(2).name("Second").build()))
              .build());
    }
  }

  private RecordingSeriesMetadataProvider threeEpisodeSeriesProvider(
      Library library, VideoFileParserResult search, String externalId) {
    var result =
        RemoteSearchResult.builder()
            .title(search.title())
            .externalId(externalId)
            .externalSourceType(ExternalSourceType.TMDB)
            .build();
    var episodes =
        Stream.of(1, 2, 3)
            .map(number -> episodeDetailsBuilder().episodeNumber(number).build())
            .toList();
    var provider =
        seriesMetadataProvider(
            library, result, seasonDetailsBuilder().seasonNumber(1).episodes(episodes).build());
    provider.willReturnSearchResultFor(search, result);
    return provider;
  }

  private static SeasonDetails.SeasonDetailsBuilder seasonDetailsBuilder() {
    return SeasonDetails.builder().name("Synthetic Season").imageSources(List.of());
  }

  private static SeasonDetails.EpisodeDetails.EpisodeDetailsBuilder episodeDetailsBuilder() {
    return SeasonDetails.EpisodeDetails.builder().name("Synthetic Episode").imageSources(List.of());
  }

  private void assertMatchedEpisode(Path path, String title) {
    var file =
        fakeMediaFileRepository.findFirstByFilepathUri(FilepathCodec.encode(path)).orElseThrow();
    assertThat(file.getStatus()).isEqualTo(MediaFileStatus.MATCHED);
    var episode = matchedEpisodes.findById(file.getMediaId()).orElseThrow();
    assertThat(episode.getSeason().getSeries().getTitle()).isEqualTo(title);
    assertThat(episode.getLibrary().getId()).isEqualTo(file.getLibraryId());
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
    return FileDiscoveryRunsFixture.fileDiscoveryRunsBuilder()
        .artwork(artwork)
        .mediaFiles(fakeMediaFileRepository)
        .outcomes(probeOutcomes)
        .probeTaskRequests(probeTaskRequests)
        .fileSystem(fileSystem)
        .sleeper(probeCheckSleeper)
        .clock(probeClock)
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

  private MovieFileProcessor movieFileProcessorWith(MetadataProvider<Movie> metadataProvider) {
    return new MovieFileProcessor(
        new DefaultVideoFileMetadataParser(new VideoExtensionValidator()),
        new ExternalIdVideoFileMetadataParser(),
        new MovieMetadataProviderResolver(List.of(metadataProvider)),
        movieService,
        fakeMediaFileRepository);
  }

  private SeriesFileProcessor seriesFileProcessorWith(SeriesMetadataProvider metadataProvider) {
    var metadataProviderResolver = new SeriesMetadataProviderResolver(List.of(metadataProvider));
    return SeriesFileProcessor.builder()
        .episodePathMetadataParser(new EpisodePathMetadataParser(new EpisodeRegexFixtures()))
        .seasonPathMetadataParser(new SeasonPathMetadataParser())
        .seriesFolderNameParser(new SeriesFolderNameParser())
        .seriesMetadataProviderResolver(metadataProviderResolver)
        .dateBasedEpisodeResolver(new DateBasedEpisodeResolver(metadataProviderResolver))
        .seriesService(matchingSeriesService())
        .mediaFileRepository(fakeMediaFileRepository)
        .seasonRepository(matchedSeasons)
        .episodeRepository(matchedEpisodes)
        .events(_ -> {})
        .arrivals(
            EpisodeArrivals.builder()
                .episodes(matchedEpisodes)
                .files(fakeMediaFileRepository)
                .events(capturingEventPublisher)
                .clock(probeClock)
                .addedTimes(addedTimes)
                .build())
        .build();
  }

  private SeriesService matchingSeriesService() {
    return SeriesService.builder()
        .seriesRepository(matchedSeries)
        .creditService(creditService)
        .artworkRequestService(artworkRequestService)
        .imageService(
            ImageServiceFixture.imageServiceBuilder()
                .fileSystem(fileSystem)
                .imageRepository(fakeImageRepository)
                .build())
        .seasonRepository(matchedSeasons)
        .episodeRepository(matchedEpisodes)
        .mediaFileRepository(fakeMediaFileRepository)
        .episodeParser(new EpisodePathMetadataParser(new EpisodeRegexFixtures()))
        .events(capturingEventPublisher)
        .addedTimes(addedTimes)
        .build();
  }

  private LibraryManagementService.LibraryManagementServiceBuilder serviceBuilder() {
    return LibraryManagementService.builder()
        .libraryFileWalk(fileWalkBuilder().build())
        .libraryRepository(fakeLibraryRepository)
        .libraryMetadataRepository(new FakeLibraryMetadataRepository())
        .mediaFileRepository(fakeMediaFileRepository)
        .movieService(movieService)
        .seriesService(seriesService)
        .eventPublisher(capturingEventPublisher)
        .fileSystem(fileSystem)
        .libraryMutationTransaction(libraryMutationTransaction)
        .mutationTransactions(mutationTransactions)
        .libraryOperations(libraryOperations)
        .libraryOperationService(libraryOperationService)
        .mediaRoot(mediaRootAt(fileSystem, "/media"));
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
        .skippedFileRepository(new FakeSkippedFileRepository())
        .libraryOperationAdmissions(admissionsWith(new AdaptiveAdmissions()))
        .artworkRunWaiter(artwork.artworkRunWaiter());
  }

  private LibraryOperationAdmissions admissionsWith(AdaptiveAdmissions admissions) {
    return LibraryOperationAdmissions.builder()
        .meterRegistry(meterRegistry)
        .admissions(admissions)
        .build();
  }

  private LibraryManagementService serviceWithMediaRoot(Path mediaRoot) {
    return serviceWith(FileSystems.getDefault(), mediaRoot.toString());
  }

  private LibraryManagementService serviceWith(FileSystem alternateFileSystem) {
    return serviceWith(alternateFileSystem, "/media");
  }

  private LibraryManagementService serviceWith(FileSystem alternateFileSystem, String mediaRoot) {
    return serviceBuilder()
        .fileSystem(alternateFileSystem)
        .libraryFileWalk(fileWalkBuilder().fileSystem(alternateFileSystem).build())
        .mediaRoot(mediaRootAt(alternateFileSystem, mediaRoot))
        .build();
  }

  private static MediaRoot mediaRootAt(FileSystem mediaFileSystem, String mediaRoot) {
    return new MediaRoot(
        mediaFileSystem, new RemoteTranscodeProperties(UUID.randomUUID(), mediaRoot));
  }

  private LibraryManagementService libraryManagementServiceWith(
      MovieFileProcessor movieProcessor, SeriesFileProcessor seriesProcessor) {
    return serviceBuilder()
        .libraryFileWalk(
            fileWalkBuilder()
                .movieFileProcessor(movieProcessor)
                .seriesFileProcessor(seriesProcessor)
                .build())
        .build();
  }

  private Path pathWithDisplayName(String filepathUri, String displayName) throws IOException {
    var path = mock(Path.class);
    var displayedFilename = mock(Path.class);
    var pathFileSystem = mock(FileSystem.class);
    var pathProvider = mock(FileSystemProvider.class);
    var fileAttributes = mock(BasicFileAttributes.class);
    when(path.getFileName()).thenReturn(displayedFilename);
    when(displayedFilename.toString()).thenReturn(displayName);
    when(path.toAbsolutePath()).thenReturn(path);
    when(path.toUri()).thenReturn(URI.create(filepathUri));
    when(path.getFileSystem()).thenReturn(pathFileSystem);
    when(pathFileSystem.provider()).thenReturn(pathProvider);
    when(pathProvider.readAttributes(path, BasicFileAttributes.class)).thenReturn(fileAttributes);
    when(pathProvider.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS))
        .thenReturn(fileAttributes);
    when(fileAttributes.size()).thenReturn(1L);
    return path;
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
  @DisplayName("Should use the modified time when the watcher finds a movie during the first scan")
  void shouldUseTheModifiedTimeWhenTheWatcherFindsAMovieDuringTheFirstScan() throws IOException {
    var path =
        createMovieFile(createRootLibraryDirectory(), "Amber Harbor", "Amber Harbor (2001).mkv");
    var arrival = Instant.parse("2015-01-01T00:00:00Z");
    Files.setLastModifiedTime(path, FileTime.from(arrival));

    amberHarborService().processDiscoveredFile(savedLibraryId, path);

    assertThat(fakeMovieRepository.findAll())
        .extracting(Movie::getAddedAt)
        .containsExactly(arrival);
  }

  private LibraryManagementService amberHarborService() {
    return amberHarborService(fakeLibraryRepository.findById(savedLibraryId).orElseThrow());
  }

  private LibraryManagementService amberHarborService(Library library) {
    var provider = new RecordingMetadataProvider<Movie>();
    provider.willReturnSearchResultFor(
        VideoFileParserResult.builder().title("Amber Harbor").year("2001").build(),
        RemoteSearchResult.builder()
            .title("Amber Harbor")
            .externalId("7001")
            .externalSourceType(ExternalSourceType.TMDB)
            .build());
    provider.willReturnMetadataFor(
        "7001",
        () ->
            MetadataFixture.<Movie>metadataResultBuilder()
                .entity(
                    Movie.builder()
                        .title("Amber Harbor")
                        .library(library)
                        .externalIds(
                            Set.of(
                                ExternalIdentifier.builder()
                                    .externalId("7001")
                                    .externalSourceType(ExternalSourceType.TMDB)
                                    .build()))
                        .build())
                .build());
    return libraryManagementServiceWith(movieFileProcessorWith(provider), seriesFileProcessor);
  }

  @Test
  @DisplayName("Should use discovery time when the modification time is in the future")
  void shouldUseDiscoveryTimeWhenTheModificationTimeIsInTheFuture() throws IOException {
    var path =
        createMovieFile(createRootLibraryDirectory(), "Amber Harbor", "Amber Harbor (2001).mkv");
    Files.setLastModifiedTime(path, FileTime.from(probeClock.instant().plusSeconds(1)));

    amberHarborService().processDiscoveredFile(savedLibraryId, path);

    assertThat(fakeMovieRepository.findAll())
        .extracting(Movie::getAddedAt)
        .containsExactly(probeClock.instant());
  }

  @Test
  @DisplayName("Should use discovery time when the modification time is at the epoch")
  void shouldUseDiscoveryTimeWhenTheModificationTimeIsAtTheEpoch() throws IOException {
    var path =
        createMovieFile(createRootLibraryDirectory(), "Amber Harbor", "Amber Harbor (2001).mkv");
    Files.setLastModifiedTime(path, FileTime.from(Instant.EPOCH));

    amberHarborService().processDiscoveredFile(savedLibraryId, path);

    assertThat(fakeMovieRepository.findAll())
        .extracting(Movie::getAddedAt)
        .containsExactly(probeClock.instant());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @DisplayName("Should keep the earliest version when files arrive across the first scan")
  void shouldKeepTheEarliestVersionWhenFilesArriveAcrossTheFirstScan(boolean earliestFirst)
      throws IOException {
    var service = amberHarborService();
    var root = createRootLibraryDirectory();
    var earliest = Instant.parse("2015-01-01T00:00:00Z");
    var later = earliest.plusSeconds(60);
    var first = harborVersion(root, "1080p", earliestFirst ? earliest : later);
    service.processDiscoveredFile(savedLibraryId, first);
    service.processDiscoveredFile(
        savedLibraryId, harborVersion(root, "2160p", earliestFirst ? later : earliest));
    assertThat(fakeMovieRepository.findAll())
        .extracting(Movie::getAddedAt)
        .containsExactly(earliest);

    fakeLibraryRepository
        .findById(savedLibraryId)
        .orElseThrow()
        .setFirstScanPeriod(FirstScanPeriod.CLOSED);
    Files.setLastModifiedTime(first, FileTime.from(earliest.minusSeconds(5)));
    service.processDiscoveredFile(savedLibraryId, first);
    service.processDiscoveredFile(
        savedLibraryId, harborVersion(root, "720p", earliest.minusSeconds(60)));

    assertThat(fakeMovieRepository.findAll())
        .extracting(Movie::getAddedAt)
        .containsExactly(earliest);
  }

  private Path harborVersion(Path root, String version, Instant modified) throws IOException {
    var path =
        Files.createFile(
            Files.createDirectories(root.resolve("Amber Harbor"))
                .resolve("Amber Harbor (2001) " + version + ".mkv"));
    return Files.setLastModifiedTime(path, FileTime.from(modified));
  }

  @Test
  @DisplayName("Should date parents by the newest playable episode when versions arrive")
  void shouldDateParentsByTheNewestPlayableEpisodeWhenVersionsArrive() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var tmdb = new FakeTmdbHttpService();
    listHarborRelaySeasonsOnTmdb(tmdb, 1, 2);
    var service = serviceMatchingSeriesOn(tmdb, probeClock);
    var first = Instant.parse("2017-01-01T00:00:00Z");
    var newest = first.plusSeconds(60);
    service.processDiscoveredFile(library.getId(), relayFile(library, "S01E01", first));
    service.processDiscoveredFile(
        library.getId(), relayFile(library, "S02E01", newest.plusSeconds(120)));
    service.processDiscoveredFile(library.getId(), relayFile(library, "S02E01.2160p", newest));

    assertThat(firstEpisodes())
        .extracting(Episode::getAddedAt)
        .containsExactlyInAnyOrder(first, newest);
    assertThat(matchedSeasons.findAll())
        .extracting(Season::getAddedAt)
        .containsExactlyInAnyOrder(first, newest);
    assertThat(matchedSeries.findAll()).extracting(Series::getAddedAt).containsExactly(newest);
  }

  // The provider also lists a second episode in each season, which has no file.
  private List<Episode> firstEpisodes() {
    return matchedEpisodes.findAll().stream()
        .filter(episode -> episode.getEpisodeNumber() == 1)
        .toList();
  }

  private Path relayFile(Library library, String numbers, Instant modified) throws IOException {
    var path =
        Files.createFile(
            Files.createDirectories(harborRelayFolderIn(library))
                .resolve("Harbor.Relay." + numbers + ".mkv"));
    return Files.setLastModifiedTime(path, FileTime.from(modified));
  }

  @Test
  @DisplayName("Should fall back when the newest episode loses its last file")
  void shouldFallBackWhenTheNewestEpisodeLosesItsLastFile() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var service = relayService();
    var older = Instant.parse("2017-01-01T00:00:00Z");
    var newest = older.plus(Duration.ofDays(2));
    service.processDiscoveredFile(library.getId(), relayFile(library, "S01E01", older));
    var second = relayFile(library, "S01E02", newest);
    service.processDiscoveredFile(library.getId(), second);

    removeFile(library, second);

    assertThat(matchedSeasons.findAll()).extracting(Season::getAddedAt).containsExactly(older);
    assertThat(matchedSeries.findAll()).extracting(Series::getAddedAt).containsExactly(older);
  }

  private LibraryManagementService relayService() {
    var tmdb = new FakeTmdbHttpService();
    listHarborRelaySeasonsOnTmdb(tmdb, 1, 2);
    return serviceMatchingSeriesOn(tmdb, probeClock);
  }

  private void removeFile(Library library, Path file) throws IOException {
    Files.delete(file);
    var cleanup =
        OrphanedMediaFileCleanupService.builder()
            .mediaFileRepository(fakeMediaFileRepository)
            .movieService(movieService)
            .fileSystem(fileSystem)
            .events(capturingEventPublisher)
            .episodeArrivals(
                EpisodeArrivals.builder()
                    .episodes(matchedEpisodes)
                    .files(fakeMediaFileRepository)
                    .events(capturingEventPublisher)
                    .clock(probeClock)
                    .addedTimes(addedTimes)
                    .build())
            .build();
    cleanup.removeMissingMediaFiles(library, cleanup.findMissingMediaFileIds(library));
  }

  @Test
  @DisplayName("Should keep the episode date only when it returns within one day")
  void shouldKeepTheEpisodeDateOnlyWhenItReturnsWithinOneDay() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var service = relayService();
    var original = Instant.parse("2017-01-01T00:00:00Z");
    var first = relayFile(library, "S01E01", original);
    service.processDiscoveredFile(library.getId(), first);
    library.setFirstScanPeriod(FirstScanPeriod.CLOSED);
    removeFile(library, first);

    probeClock.advance(Duration.ofDays(1));
    var upgrade = relayFile(library, "S01E01.2160p", original);
    service.processDiscoveredFile(library.getId(), upgrade);
    assertThat(firstEpisodes()).extracting(Episode::getAddedAt).containsExactly(original);
    removeFile(library, upgrade);
    probeClock.advance(Duration.ofDays(1).plusNanos(1000));
    service.processDiscoveredFile(library.getId(), relayFile(library, "S01E01", original));

    assertThat(firstEpisodes())
        .extracting(Episode::getAddedAt)
        .containsExactly(probeClock.instant());
    assertThat(matchedSeries.findAll())
        .extracting(Series::getAddedAt)
        .containsExactly(probeClock.instant());
  }

  @Test
  @DisplayName("Should restore only the same library’s movie when it returns within a day")
  void shouldRestoreOnlyTheSameLibrarysMovieWhenItReturnsWithinADay() throws IOException {
    var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
    var root = createRootLibraryDirectory();
    var original = Instant.parse("2018-05-03T00:00:00Z");
    var first = harborVersion(root, "1080p", original);
    var service = amberHarborService();
    service.processDiscoveredFile(savedLibraryId, first);
    library.setFirstScanPeriod(FirstScanPeriod.CLOSED);
    removeFile(library, first);
    assertThat(fakeMovieRepository.findAll()).isEmpty();

    probeClock.advance(Duration.ofDays(1));
    var other =
        fakeLibraryRepository.save(
            LibraryFixtureCreator.buildFakeLibrary().toBuilder()
                .firstScanPeriod(FirstScanPeriod.CLOSED)
                .build());
    var otherRoot = FilepathCodec.decode(fileSystem, other.getFilepathUri());
    amberHarborService(other)
        .processDiscoveredFile(other.getId(), harborVersion(otherRoot, "1080p", original));
    assertThat(fakeMovieRepository.findByLibrary_Id(other.getId()))
        .extracting(Movie::getAddedAt)
        .containsExactly(probeClock.instant());

    var replacement = harborVersion(root, "2160p", original);
    service.processDiscoveredFile(savedLibraryId, replacement);
    assertThat(fakeMovieRepository.findByLibrary_Id(savedLibraryId))
        .extracting(Movie::getAddedAt)
        .containsExactly(original);
    removeFile(library, replacement);
    probeClock.advance(Duration.ofDays(1).plusNanos(1000));
    service.processDiscoveredFile(savedLibraryId, harborVersion(root, "720p", original));

    assertThat(fakeMovieRepository.findByLibrary_Id(savedLibraryId))
        .extracting(Movie::getAddedAt)
        .containsExactly(probeClock.instant());
  }

  @Test
  @DisplayName("Should use discovery time when a migrated movie has no known file loss time")
  void shouldUseDiscoveryTimeWhenAMigratedMovieHasNoKnownFileLossTime() throws IOException {
    var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
    library.setFirstScanPeriod(FirstScanPeriod.CLOSED);
    var original = Instant.parse("2018-05-03T00:00:00Z");
    var movie =
        fakeMovieRepository.save(
            Movie.builder()
                .title("Amber Harbor")
                .library(library)
                .externalIds(
                    Set.of(
                        ExternalIdentifier.builder()
                            .externalId("7001")
                            .externalSourceType(ExternalSourceType.TMDB)
                            .build()))
                .addedAt(original)
                .lostFilesAt(probeClock.instant().minus(Duration.ofDays(2)))
                .build());

    amberHarborService()
        .processDiscoveredFile(
            savedLibraryId, harborVersion(createRootLibraryDirectory(), "720p", original));

    assertThat(movie.getAddedAt()).isEqualTo(probeClock.instant());
    assertThat(movie.getLostFilesAt()).isNull();
  }

  @Test
  @DisplayName("Should publish only new shelf positions when movie versions arrive")
  void shouldPublishOnlyNewShelfPositionsWhenMovieVersionsArrive() throws IOException {
    var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
    var root = createRootLibraryDirectory();
    var original = Instant.parse("2018-05-03T00:00:00Z");
    var service = amberHarborService();
    var first = harborVersion(root, "1080p", original);
    service.processDiscoveredFile(savedLibraryId, first);
    var id = fakeMovieRepository.findAll().getFirst().getId();
    var event = new RecentlyAddedMediaChangedEvent(savedLibraryId, id);

    assertThat(recentlyAddedMediaChanges()).containsExactly(event);
    var second = harborVersion(root, "720p", original.minusSeconds(1));
    service.processDiscoveredFile(savedLibraryId, second);
    assertThat(recentlyAddedMediaChanges()).containsExactly(event, event);
    library.setFirstScanPeriod(FirstScanPeriod.CLOSED);
    var last = harborVersion(root, "2160p", original.minusSeconds(2));
    service.processDiscoveredFile(savedLibraryId, last);
    removeFile(library, first);
    removeFile(library, second);
    assertThat(recentlyAddedMediaChanges()).containsExactly(event, event);
    assertThat(capturingEventPublisher.getEventsOfType(LibraryItemRemovedEvent.class)).isEmpty();

    removeFile(library, last);
    assertThat(capturingEventPublisher.getEventsOfType(LibraryItemRemovedEvent.class))
        .extracting(LibraryItemRemovedEvent::itemId)
        .containsExactly(id);
    assertThat(recentlyAddedMediaChanges()).containsExactly(event, event);
  }

  private List<RecentlyAddedMediaChangedEvent> recentlyAddedMediaChanges() {
    return capturingEventPublisher.getEventsOfType(RecentlyAddedMediaChangedEvent.class);
  }

  @Test
  @DisplayName("Should publish only changes to Recently added media when episodes arrive and leave")
  void shouldPublishOnlyChangesToRecentlyAddedMediaWhenEpisodesArriveAndLeave() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var service = relayService();
    var newest = Instant.parse("2017-01-03T00:00:00Z");
    var first = relayFile(library, "S01E01", newest);
    service.processDiscoveredFile(library.getId(), first);
    var series = matchedSeries.findAll().getFirst();
    var event = new RecentlyAddedMediaChangedEvent(library.getId(), series.getId());
    assertThat(recentlyAddedMediaChanges()).containsExactly(event);

    var old = relayFile(library, "S02E01", newest.minus(Duration.ofDays(2)));
    service.processDiscoveredFile(library.getId(), old);
    assertThat(recentlyAddedMediaChanges()).containsExactly(event);
    var next = relayFile(library, "S01E02", newest);
    service.processDiscoveredFile(library.getId(), next);
    assertThat(recentlyAddedMediaChanges()).containsExactly(event, event);

    capturingEventPublisher.clear();
    removeFile(library, next);
    assertThat(recentlyAddedMediaChanges()).containsExactly(event);
    removeFile(library, first);
    assertThat(recentlyAddedMediaChanges()).containsExactly(event, event);
    assertThat(series.getAddedAt()).isEqualTo(newest.minus(Duration.ofDays(2)));
    removeFile(library, old);
    assertThat(series.getAddedAt()).isNull();
    assertThat(matchedSeasons.findAll()).extracting(Season::getAddedAt).containsOnlyNulls();
    assertThat(recentlyAddedMediaChanges()).containsExactly(event, event, event);
    assertThat(capturingEventPublisher.getEventsOfType(LibraryItemRemovedEvent.class)).isEmpty();

    service.processDiscoveredFile(library.getId(), relayFile(library, "S02E01", newest));
    assertThat(recentlyAddedMediaChanges()).containsExactly(event, event, event, event);
  }

  @Test
  @DisplayName("Should restore each episode independently when a deleted series returns")
  void shouldRestoreEachEpisodeIndependentlyWhenADeletedSeriesReturns() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var service = relayService();
    var first = Instant.parse("2016-05-01T00:00:00Z");
    var second = first.plusSeconds(120);
    service.processDiscoveredFile(library.getId(), relayFile(library, "S01E01", first));
    service.processDiscoveredFile(library.getId(), relayFile(library, "S02E01", second));
    library.setFirstScanPeriod(FirstScanPeriod.CLOSED);
    var id = matchedSeries.findAll().getFirst().getId();
    capturingEventPublisher.clear();

    matchingSeriesService().deleteSeriesById(id);
    assertThat(recentlyAddedMediaChanges()).isEmpty();
    assertThat(capturingEventPublisher.getEventsOfType(LibraryItemRemovedEvent.class))
        .extracting(LibraryItemRemovedEvent::itemId)
        .containsExactly(id);
    probeClock.advance(Duration.ofDays(1));
    service.processDiscoveredFile(library.getId(), relayFile(library, "S02E01.2160p", first));
    service.processDiscoveredFile(library.getId(), relayFile(library, "S01E01.2160p", second));

    assertThat(matchedSeries.findAll()).extracting(Series::getAddedAt).containsExactly(second);
    assertThat(firstEpisodes())
        .extracting(e -> e.getSeason().getSeasonNumber(), Episode::getAddedAt)
        .containsExactlyInAnyOrder(tuple(1, first), tuple(2, second));
  }

  @Test
  @DisplayName("Should move the movie without redating it when refresh changes only its sort title")
  void shouldMoveTheMovieWithoutRedatingItWhenRefreshChangesOnlyItsSortTitle() throws IOException {
    var first = Instant.parse("2016-01-02T00:00:00Z");
    amberHarborService()
        .processDiscoveredFile(
            savedLibraryId, harborVersion(createRootLibraryDirectory(), "1080p", first));
    var movie = fakeMovieRepository.findAll().getFirst();
    capturingEventPublisher.clear();
    try (var run = artworkRequestService.openRun("refresh", ImageRefreshMode.PRESERVE)) {
      for (var title : List.of("Harbor", "HARBOR")) {
        var fresh = Movie.builder().title("Amber Harbor").titleSort(title).summary(title).build();
        movieService.refreshMovieMetadata(
            movie, MetadataFixture.<Movie>metadataResultBuilder().entity(fresh).build(), run);
      }
    }

    assertThat(movie.getAddedAt()).isEqualTo(first);
    assertThat(recentlyAddedMediaChanges())
        .containsExactly(new RecentlyAddedMediaChangedEvent(savedLibraryId, movie.getId()));
  }

  @Test
  @DisplayName("Should name a movie's former certification when a refresh or a deletion ends it")
  void shouldNameFormerCertificationOfMovieWhenRefreshOrDeletionEndsIt() throws IOException {
    amberHarborService()
        .processDiscoveredFile(
            savedLibraryId, harborVersion(createRootLibraryDirectory(), "1080p", Instant.EPOCH));
    var movie = fakeMovieRepository.findAll().getFirst();
    var mild = new ContentRating("MPAA", "PG", "US");
    var strict = new ContentRating("MPAA", "R", "US");
    movie.setContentRating(mild);
    capturingEventPublisher.clear();
    try (var run = artworkRequestService.openRun("refresh", ImageRefreshMode.PRESERVE)) {
      var fresh =
          Movie.builder()
              .title(movie.getTitle())
              .titleSort(movie.getTitleSort())
              .contentRating(strict)
              .build();
      var metadata = MetadataFixture.<Movie>metadataResultBuilder().entity(fresh).build();
      movieService.refreshMovieMetadata(movie, metadata, run);
      movieService.refreshMovieMetadata(movie, metadata, run);
    }

    movieService.tryDeleteMovieById(movie.getId());

    assertThat(recentlyAddedMediaChanges())
        .containsExactly(
            new RecentlyAddedMediaChangedEvent(savedLibraryId, movie.getId(), List.of(mild)));
    assertThat(capturingEventPublisher.getEventsOfType(LibraryItemUpdatedEvent.class))
        .extracting(LibraryItemUpdatedEvent::formerCertifications)
        .containsExactly(List.of(mild), List.of(strict));
    assertThat(capturingEventPublisher.getEventsOfType(LibraryItemRemovedEvent.class))
        .extracting(LibraryItemRemovedEvent::formerCertifications)
        .containsExactly(List.of(strict));
  }

  @Test
  @DisplayName("Should name a series' former certification when a refresh or a deletion ends it")
  void shouldNameFormerCertificationOfSeriesWhenRefreshOrDeletionEndsIt() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    relayService()
        .processDiscoveredFile(library.getId(), relayFile(library, "S01E01", Instant.EPOCH));
    var show = matchedSeries.findAll().getFirst();
    var service = matchingSeriesService();
    var strict = new ContentRating("TV Parental Guidelines", "TV-MA", "US");
    capturingEventPublisher.clear();
    try (var run = artworkRequestService.openRun("refresh", ImageRefreshMode.PRESERVE)) {
      var fresh = Series.builder().titleSort(show.getTitleSort()).contentRating(strict).build();
      service.refreshSeriesMetadata(
          show, MetadataFixture.<Series>metadataResultBuilder().entity(fresh).build(), run);
    }

    service.deleteSeriesById(show.getId());

    assertThat(recentlyAddedMediaChanges())
        .containsExactly(new RecentlyAddedMediaChangedEvent(library.getId(), show.getId()));
    assertThat(capturingEventPublisher.getEventsOfType(LibraryItemUpdatedEvent.class))
        .extracting(LibraryItemUpdatedEvent::formerCertifications)
        .containsExactly(List.of());
    assertThat(capturingEventPublisher.getEventsOfType(LibraryItemRemovedEvent.class))
        .extracting(LibraryItemRemovedEvent::formerCertifications)
        .containsExactly(List.of(strict));
  }

  @Test
  @DisplayName("Should move only a playable series when its sort title changes")
  void shouldMoveOnlyAPlayableSeriesWhenItsSortTitleChanges() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var first = Instant.parse("2018-01-01T00:00:00Z");
    var file = relayFile(library, "S01E01", first);
    relayService().processDiscoveredFile(library.getId(), file);
    var show = matchedSeries.findAll().getFirst();
    var service = matchingSeriesService();
    capturingEventPublisher.clear();

    try (var run = artworkRequestService.openRun("refresh", ImageRefreshMode.PRESERVE)) {
      var metadata =
          MetadataFixture.<Series>metadataResultBuilder()
              .entity(Series.builder().titleSort("Relay").build())
              .build();
      service.refreshSeriesMetadata(show, metadata, run);
      assertThat(show.getAddedAt()).isEqualTo(first);
      assertThat(recentlyAddedMediaChanges())
          .containsExactly(new RecentlyAddedMediaChangedEvent(library.getId(), show.getId()));

      removeFile(library, file);
      capturingEventPublisher.clear();
      service.refreshSeriesMetadata(
          show,
          MetadataFixture.<Series>metadataResultBuilder()
              .entity(Series.builder().titleSort("Harbor Relay").build())
              .build(),
          run);
      assertThat(recentlyAddedMediaChanges()).isEmpty();
      assertThat(show.getAddedAt()).isNull();
    }
  }

  @ParameterizedTest
  @EnumSource(FirstScanPeriod.class)
  @DisplayName("Should date unmatched movies afresh when a title returns after deletion")
  void shouldDateUnmatchedMoviesAfreshWhenATitleReturnsAfterDeletion(FirstScanPeriod period) {
    var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
    var original = Instant.parse("2015-01-01T00:00:00Z");
    var first =
        movieService.saveMovieWithMediaFile(
            Movie.builder().library(library).title("Unknown").build(),
            MediaFile.builder()
                .libraryId(savedLibraryId)
                .filepathUri("file:///library/unknown.mkv")
                .modifiedAt(original)
                .build());
    assertThat(movieService.tryDeleteMovieById(first.getId())).isTrue();
    library.setFirstScanPeriod(period);
    var discovered = original.plusSeconds(60);
    var closed = period == FirstScanPeriod.CLOSED;

    var returned =
        movieService.saveMovieWithMediaFile(
            Movie.builder().library(library).title("Unknown").build(),
            MediaFile.builder()
                .libraryId(savedLibraryId)
                .filepathUri("file:///library/unknown.mkv")
                .modifiedAt(closed ? null : discovered)
                .build());

    assertThat(returned.getAddedAt()).isEqualTo(closed ? probeClock.instant() : discovered);
    assertThat(returned.getId()).isNotEqualTo(first.getId());
  }

  @Test
  @DisplayName("Should use the clock after expiry when the first scan has not finished")
  void shouldUseTheClockAfterExpiryWhenTheFirstScanHasNotFinished() throws IOException {
    var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
    var root = createRootLibraryDirectory();
    var original = Instant.parse("2015-03-02T00:00:00Z");
    var first = harborVersion(root, "1080p", original);
    var service = amberHarborService();
    service.processDiscoveredFile(savedLibraryId, first);
    removeFile(library, first);
    probeClock.advance(Duration.ofDays(1).plusSeconds(1));
    addedTimes.purgeExpiredDeletedItems();

    service.processDiscoveredFile(
        savedLibraryId, harborVersion(root, "720p", original.minusSeconds(5)));

    assertThat(fakeMovieRepository.findAll())
        .extracting(Movie::getAddedAt)
        .containsExactly(probeClock.instant());
  }

  @Test
  @DisplayName("Should preserve the date when probing pushes an on-time return past the deadline")
  void shouldPreserveTheDateWhenProbingPushesAnOnTimeReturnPastTheDeadline() throws IOException {
    var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
    var root = createRootLibraryDirectory();
    var added = Instant.parse("2014-12-02T00:00:00Z");
    var first = harborVersion(root, "1080p", added);
    var service = amberHarborService();
    service.processDiscoveredFile(savedLibraryId, first);
    removeFile(library, first);
    probeClock.advance(Duration.ofDays(1));
    var deadline = probeClock.instant();
    beforeProbeSchedulingReadsMediaFile = () -> probeClock.advance(Duration.ofSeconds(5));

    service.processDiscoveredFile(
        savedLibraryId, harborVersion(root, "2160p", added.plusSeconds(60)));

    assertThat(probeClock.instant()).isAfter(deadline);
    assertThat(fakeMovieRepository.findAll()).extracting(Movie::getAddedAt).containsExactly(added);
  }

  @Test
  @DisplayName("Should use discovery time when the watcher cannot read the modification time")
  void shouldUseDiscoveryTimeWhenTheWatcherCannotReadTheModificationTime() throws IOException {
    var path =
        harborVersion(createRootLibraryDirectory(), "1080p", probeClock.instant().minusSeconds(30));
    beforeInsertingMediaFile =
        _ -> {
          try {
            Files.delete(path);
          } catch (IOException exception) {
            throw new UncheckedIOException(exception);
          }
        };

    amberHarborService().processDiscoveredFile(savedLibraryId, path);

    assertThat(fakeMovieRepository.findAll())
        .extracting(Movie::getAddedAt)
        .containsExactly(probeClock.instant());
  }

  @Test
  @DisplayName("Should keep the original file loss time when deleting an already fileless episode")
  void shouldKeepTheOriginalFileLossTimeWhenDeletingAnAlreadyFilelessEpisode() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var service = relayService();
    var original = Instant.parse("2016-05-01T00:00:00Z");
    var first = relayFile(library, "S01E01", original);
    service.processDiscoveredFile(library.getId(), first);
    removeFile(library, first);
    probeClock.advance(Duration.ofHours(23));

    matchingSeriesService().deleteSeriesById(matchedSeries.findAll().getFirst().getId());
    probeClock.advance(Duration.ofHours(2));
    service.processDiscoveredFile(library.getId(), relayFile(library, "S01E01.2160p", original));

    assertThat(firstEpisodes())
        .extracting(Episode::getAddedAt)
        .containsExactly(probeClock.instant());
  }

  @Test
  @DisplayName("Should use the clock when an unmatched file first matches after the initial scan")
  void shouldUseTheClockWhenAnUnmatchedFileFirstMatchesAfterTheInitialScan() throws IOException {
    var path =
        harborVersion(createRootLibraryDirectory(), "1080p", Instant.parse("2012-03-01T00:00:00Z"));
    var missing = movieFileProcessorWith(new RecordingMetadataProvider<>());
    libraryManagementServiceWith(missing, seriesFileProcessor)
        .processDiscoveredFile(savedLibraryId, path);
    assertThat(fakeMediaFileRepository.findAll())
        .extracting(MediaFile::getStatus)
        .containsExactly(MediaFileStatus.METADATA_NOT_FOUND);
    fakeLibraryRepository
        .findById(savedLibraryId)
        .orElseThrow()
        .setFirstScanPeriod(FirstScanPeriod.CLOSED);
    probeClock.advance(Duration.ofDays(2));

    amberHarborService().processDiscoveredFile(savedLibraryId, path);

    assertThat(fakeMovieRepository.findAll())
        .extracting(Movie::getAddedAt)
        .containsExactly(probeClock.instant());
  }

  @Test
  @DisplayName("Should keep the restored date when a deleted movie returns with two older versions")
  void shouldKeepTheRestoredDateWhenADeletedMovieReturnsWithTwoOlderVersions() throws IOException {
    var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
    var root = createRootLibraryDirectory();
    var service = amberHarborService();
    var original = Instant.parse("2021-02-01T00:00:00Z");
    var first = harborVersion(root, "1080p", original);
    service.processDiscoveredFile(savedLibraryId, first);
    removeFile(library, first);
    probeClock.advance(Duration.ofDays(1));

    service.processDiscoveredFile(
        savedLibraryId, harborVersion(root, "2160p", original.minusSeconds(10)));
    service.processDiscoveredFile(
        savedLibraryId, harborVersion(root, "720p", original.minusSeconds(20)));

    assertThat(fakeMovieRepository.findAll())
        .extracting(Movie::getAddedAt)
        .containsExactly(original);
  }

  @ParameterizedTest
  @CsvSource({"PT24H,true", "PT24H,false", "PT24H0.000001S,true", "PT24H0.000001S,false"})
  @DisplayName("Should keep the return date when a retained episode gets another version")
  void shouldKeepTheReturnDateWhenARetainedEpisodeGetsAnotherVersion(
      Duration absence, boolean oldestFirst) throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var service = relayService();
    var old = Instant.parse("2017-01-01T00:00:00Z");
    var first = relayFile(library, "S01E01", old);
    service.processDiscoveredFile(library.getId(), first);
    removeFile(library, first);
    probeClock.advance(absence);
    var expected = absence.equals(Duration.ofDays(1)) ? old : probeClock.instant();
    var earlier = old.minusSeconds(60);
    var later = old.minusSeconds(30);
    service.processDiscoveredFile(
        library.getId(), relayFile(library, "S01E01.2160p", oldestFirst ? earlier : later));
    probeClock.advance(Duration.ofMinutes(2));
    capturingEventPublisher.clear();

    service.processDiscoveredFile(
        library.getId(), relayFile(library, "S01E01.720p", oldestFirst ? later : earlier));

    assertThat(firstEpisodes()).extracting(Episode::getAddedAt).containsExactly(expected);
    assertThat(matchedSeasons.findAll()).extracting(Season::getAddedAt).containsExactly(expected);
    assertThat(matchedSeries.findAll()).extracting(Series::getAddedAt).containsExactly(expected);
    assertThat(recentlyAddedMediaChanges()).isEmpty();
  }

  @Test
  @DisplayName("Should leave episodes without files undated when cataloguing a season")
  void shouldLeaveEpisodesWithoutFilesUndatedWhenCataloguingASeason() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var search =
        RemoteSearchResult.builder()
            .title("Harbor Relay")
            .externalId("2001")
            .externalSourceType(ExternalSourceType.TMDB)
            .build();
    var details =
        seasonDetailsBuilder()
            .seasonNumber(1)
            .episodes(
                List.of(
                    episodeDetailsBuilder().episodeNumber(1).build(),
                    episodeDetailsBuilder().episodeNumber(2).build()))
            .build();
    var provider = seriesMetadataProvider(library, search, details);
    var service =
        libraryManagementServiceWith(movieFileProcessor, seriesFileProcessorWith(provider));
    var first = Instant.parse("2017-01-01T00:00:00Z");

    service.processDiscoveredFile(library.getId(), relayFile(library, "S01E01", first));

    assertThat(matchedEpisodes.findAll())
        .extracting(Episode::getEpisodeNumber, Episode::getAddedAt)
        .containsExactlyInAnyOrder(tuple(1, first), tuple(2, null));
  }

  @Test
  @DisplayName("Should keep an episode in its first scan when one version remains playable")
  void shouldKeepAnEpisodeInItsFirstScanWhenOneVersionRemainsPlayable() throws IOException {
    var library = fakeLibraryRepository.save(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var service = relayService();
    var first = Instant.parse("2017-01-01T00:00:00Z");
    var removed = relayFile(library, "S01E01", first);
    service.processDiscoveredFile(library.getId(), removed);
    service.processDiscoveredFile(
        library.getId(), relayFile(library, "S01E01.2160p", first.plusSeconds(60)));
    capturingEventPublisher.clear();

    removeFile(library, removed);

    assertThat(recentlyAddedMediaChanges()).isEmpty();
    assertThat(matchedSeries.findAll()).extracting(Series::getAddedAt).containsExactly(first);

    probeClock.advance(Duration.ofDays(2));
    var older = first.minusSeconds(60);
    service.processDiscoveredFile(library.getId(), relayFile(library, "S01E01.720p", older));

    assertThat(firstEpisodes()).extracting(Episode::getAddedAt).containsExactly(older);
    assertThat(matchedSeasons.findAll()).extracting(Season::getAddedAt).containsExactly(older);
    assertThat(matchedSeries.findAll()).extracting(Series::getAddedAt).containsExactly(older);
  }

  @Test
  @DisplayName("Should leave the shelf unchanged when refresh retitles a fileless movie")
  void shouldLeaveTheShelfUnchangedWhenRefreshRetitlesAFilelessMovie() {
    var library = fakeLibraryRepository.findById(savedLibraryId).orElseThrow();
    var movie =
        fakeMovieRepository.save(
            Movie.builder()
                .library(library)
                .titleSort("Amber Harbor")
                .addedAt(Instant.parse("2016-01-02T00:00:00Z"))
                .build());
    var metadata =
        MetadataFixture.<Movie>metadataResultBuilder()
            .entity(Movie.builder().titleSort("Harbor").build())
            .build();

    try (var run = artworkRequestService.openRun("refresh", ImageRefreshMode.PRESERVE)) {
      movieService.refreshMovieMetadata(movie, metadata, run);
    }

    assertThat(fakeMovieRepository.findById(movie.getId()).orElseThrow().getTitleSort())
        .isEqualTo("Harbor");
    assertThat(recentlyAddedMediaChanges()).isEmpty();
  }

  @Test
  @DisplayName("Should use discovery time when the watcher is denied the modification time")
  void shouldUseDiscoveryTimeWhenTheWatcherIsDeniedTheModificationTime() throws IOException {
    var path =
        pathWithDisplayName(
            "file:///library/Amber%20Harbor/Amber%20Harbor%20(2001).mkv",
            "Amber Harbor (2001).mkv");
    var attributes = Files.readAttributes(path, BasicFileAttributes.class);
    when(attributes.lastModifiedTime()).thenThrow(new SecurityException("timestamp denied"));

    amberHarborService().processDiscoveredFile(savedLibraryId, path);

    assertThat(fakeMovieRepository.findAll())
        .extracting(Movie::getAddedAt)
        .containsExactly(probeClock.instant());
  }

  @Test
  @DisplayName("Should use discovery time when a file predates the epoch")
  void shouldUseDiscoveryTimeWhenAFilePredatesTheEpoch() throws IOException {
    var path =
        harborVersion(createRootLibraryDirectory(), "1080p", Instant.parse("1969-12-31T23:59:59Z"));

    amberHarborService().processDiscoveredFile(savedLibraryId, path);

    assertThat(fakeMovieRepository.findAll())
        .extracting(Movie::getAddedAt)
        .containsExactly(probeClock.instant());
  }
}
