package com.streamarr.server.services.artwork;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.streamarr.server.fakes.TestImages.createTestImage;
import static com.streamarr.server.support.PostgresLockTestSupport.awaitLatch;
import static com.streamarr.server.support.PostgresLockTestSupport.awaitWaitersBehind;
import static com.streamarr.server.support.PostgresLockTestSupport.backendPid;
import static com.streamarr.server.support.PostgresLockTestSupport.lockRow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

import com.streamarr.server.AbstractWireMockIntegrationTest;
import com.streamarr.server.domain.media.ArtworkPriority;
import com.streamarr.server.domain.media.ArtworkSources;
import com.streamarr.server.domain.media.ArtworkTarget;
import com.streamarr.server.domain.media.Image;
import com.streamarr.server.domain.media.ImageEntityType;
import com.streamarr.server.domain.media.ImageRefreshMode;
import com.streamarr.server.domain.media.ImageSize;
import com.streamarr.server.domain.media.ImageSource.TmdbImageSource;
import com.streamarr.server.domain.media.ImageType;
import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.ItemOutcome;
import com.streamarr.server.domain.media.ItemResult;
import com.streamarr.server.domain.media.ItemStep;
import com.streamarr.server.domain.media.NewArtworkRequest;
import com.streamarr.server.exceptions.ImageDownloadException;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.SavedMediaFixture;
import com.streamarr.server.properties.ImageProperties;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.ArtworkRequestRepository;
import com.streamarr.server.repositories.media.ImageRepository;
import com.streamarr.server.repositories.media.ItemResultRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.MovieService;
import com.streamarr.server.services.artwork.events.ArtworkResultsStoredEvent;
import com.streamarr.server.services.concurrency.CpuPermits;
import com.streamarr.server.services.concurrency.ResultWait;
import com.streamarr.server.services.concurrency.Sleeper;
import com.streamarr.server.services.metadata.TmdbImageDownloader;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.TestFixtureWork;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Artwork Steps Runner Integration Tests")
class ArtworkStepsRunnerIT extends AbstractWireMockIntegrationTest {

  @Autowired private ArtworkStepsRunner artworkStepsRunner;
  @Autowired private ArtworkRequestRepository requests;
  @Autowired private ImageRepository imageRepository;
  @Autowired private ItemResultRepository itemResults;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private MovieService movieService;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private DataSource dataSource;
  @Autowired private ImageProperties imageProperties;
  @Autowired private ImageService imageService;
  @Autowired private TmdbImageDownloader imageDownloader;
  @Autowired private CpuPermits cpuPermits;
  @Autowired private ArtworkResultsAnnouncer announcer;
  @Autowired private ArtworkAttemptEnds attemptEnds;
  @Autowired private ConfigurableApplicationContext context;
  @Autowired private MeterRegistry meterRegistry;

  private UUID entityId;
  private ArtworkTarget movie;

  @BeforeEach
  void setUp() {
    wireMock.resetAll();
    entityId = SavedMediaFixture.saveMovie(libraryRepository, movieRepository).getId();
    movie = new ArtworkTarget(entityId, ImageEntityType.MOVIE);
  }

  @Test
  @DisplayName(
      "Should save the image and its result for the request's generation when the download succeeds")
  void shouldSaveTheImageAndItsResultForTheRequestsGenerationWhenTheDownloadSucceeds() {
    stubImage("/poster.jpg");
    var generation = request("/poster.jpg", ImageRefreshMode.PRESERVE);

    var outcome = artworkStepsRunner.runSteps(movie);

    assertThat(outcome).isEqualTo(new ArtworkStepsOutcome.Finished(generation));
    assertThat(storedPosterKeys()).containsOnly("/poster.jpg");
    assertThat(posterResult().outcome()).isEqualTo(new ItemOutcome.Succeeded());
    assertThat(posterResult().artworkGeneration()).isEqualTo(generation);
  }

  @Test
  @DisplayName(
      "Should end a wait for the target's primary artwork when the steps store its results")
  void shouldEndAWaitForTheTargetsPrimaryArtworkWhenTheStepsStoreItsResults() throws Exception {
    stubImage("/poster.jpg");
    request("/poster.jpg", ImageRefreshMode.PRESERVE);
    var fullReads = new Semaphore(0);
    UnaryOperator<Set<UUID>> readResults =
        pending ->
            itemResults.findByItem(entityId, ImageEntityType.MOVIE).isEmpty() ? pending : Set.of();
    // The wait's clock stands still, so after its first read only an event prompts a read.
    var wait =
        ResultWait.<UUID>builder()
            .events(attemptEnds.events())
            .clock(Clock.fixed(Instant.now(), ZoneOffset.UTC))
            .sleeper(Sleeper.parking())
            .checkInterval(Duration.ofHours(1))
            .pending(Set.of(entityId))
            .readAll(pending -> {
              var stillPending = readResults.apply(pending);
              fullReads.release();
              return stillPending;
            })
            .readNamed(readResults)
            .build();

    try (var waiting = BoundedTask.start(wait::await)) {
      assertThat(fullReads.tryAcquire(10, TimeUnit.SECONDS)).isTrue();

      artworkStepsRunner.runSteps(movie);

      assertThat(waiting.await(Duration.ofSeconds(10))).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should end an operation's wait before the replaced files are deleted when the last"
          + " replacement of its artwork commits")
  void
      shouldEndAnOperationsWaitBeforeTheReplacedFilesAreDeletedWhenTheLastReplacementOfItsArtworkCommits()
          throws Exception {
    stubImage("/poster.jpg");
    stubImage("/backdrop.jpg");
    saveRequest(posterAndBackdropRequest().refreshMode(ImageRefreshMode.PRESERVE));
    artworkStepsRunner.runSteps(movie);
    var replacedFiles = storedArtworkFiles();
    var operation = UUID.randomUUID();
    saveRequest(
        posterAndBackdropRequest()
            .refreshMode(ImageRefreshMode.FORCE_REFRESH)
            .libraryOperationId(Optional.of(operation)));
    var fullReads = new Semaphore(0);
    var wait = operationWait(operation, fullReads);
    var waitEnded = new CountDownLatch(1);
    var announcements = new CopyOnWriteArrayList<Announcement>();

    try (var waiting =
        BoundedTask.start(() -> {
          var stillPending = wait.await();
          waitEnded.countDown();
          return stillPending;
        })) {
      assertThat(fullReads.tryAcquire(10, TimeUnit.SECONDS)).isTrue();

      onEachStoredResultAnnouncementWhile(
          () -> announcements.add(holdLastAnnouncement(operation, waitEnded, replacedFiles)),
          () -> artworkStepsRunner.runSteps(movie));

      assertThat(waiting.await(Duration.ofSeconds(10))).isEmpty();
    }

    assertThat(replacedFiles).isNotEmpty();
    assertThat(announcements).hasSize(2);
    assertThat(announcements.getFirst().pendingElsewhere()).containsExactly(entityId);
    assertThat(announcements.getFirst().replacedFilesLeft()).hasSameElementsAs(replacedFiles);
    var last = announcements.getLast();
    assertThat(last.pendingElsewhere()).isEmpty();
    assertThat(last.waitEnded()).isTrue();
    assertThat(last.replacedFilesLeft()).isNotEmpty();
    assertThat(storedArtworkFiles()).doesNotContainAnyElementsOf(replacedFiles);
  }

  @Test
  @DisplayName("Should run no step when the target has no artwork request")
  void shouldRunNoStepWhenTheTargetHasNoArtworkRequest() {
    assertThat(artworkStepsRunner.runSteps(movie))
        .isEqualTo(new ArtworkStepsOutcome.NotRequested());
    assertThat(wireMock.getAllServeEvents()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should delete written files and keep the step pending when the saved image's result cannot"
          + " be stored")
  void shouldDeleteWrittenFilesAndKeepTheStepPendingWhenTheSavedImagesResultCannotBeStored()
      throws IOException {
    stubImage("/poster.jpg");
    var generation = request("/poster.jpg", ImageRefreshMode.PRESERVE);

    var rejected = rejectSucceededResultsWhile(() -> artworkStepsRunner.runSteps(movie));

    assertThat(rejected).isInstanceOf(ArtworkStepsOutcome.Unfinished.class);
    assertThat(storedPosterKeys()).isEmpty();
    assertThat(storedArtworkFiles()).isEmpty();
    assertThat(posterResult().outcome())
        .isInstanceOfSatisfying(
            ItemOutcome.Failed.class,
            failed -> assertThat(failed.reason()).isEqualTo(ItemFailureReason.TEMPORARY));

    assertThat(artworkStepsRunner.runSteps(movie))
        .isEqualTo(new ArtworkStepsOutcome.Finished(generation));
    assertThat(storedPosterKeys()).containsOnly("/poster.jpg");
    assertThat(posterResult().outcome()).isEqualTo(new ItemOutcome.Succeeded());
  }

  @Test
  @DisplayName(
      "Should keep the saved image's files when a listener of its stored results first fails after"
          + " the commit")
  void shouldKeepTheSavedImagesFilesWhenAListenerOfItsStoredResultsFirstFailsAfterTheCommit()
      throws IOException {
    stubImage("/poster.jpg");
    var generation = request("/poster.jpg", ImageRefreshMode.PRESERVE);

    var run = runStepsWhileTheStoredResultListenerFailsAt(Set.of(1));

    assertThat(run.outcome()).isEqualTo(new ArtworkStepsOutcome.Finished(generation));
    assertThat(run.listenerFailures()).isOne();
    assertThat(run.failuresCounted()).isEqualTo(1.0);
    assertThat(storedPosterKeys()).containsOnly("/poster.jpg");
    assertThat(posterResult().outcome()).isEqualTo(new ItemOutcome.Succeeded());
    assertThat(storedArtworkFiles()).isNotEmpty().hasSameElementsAs(filesOfStoredImages());
  }

  @Test
  @DisplayName(
      "Should count no announcement failure when the listener of the stored results succeeds at"
          + " each announcement")
  void
      shouldCountNoAnnouncementFailureWhenTheListenerOfTheStoredResultsSucceedsAtEachAnnouncement() {
    stubImage("/poster.jpg");
    var generation = request("/poster.jpg", ImageRefreshMode.PRESERVE);

    var run = runStepsWhileTheStoredResultListenerFailsAt(Set.of());

    assertThat(run.outcome()).isEqualTo(new ArtworkStepsOutcome.Finished(generation));
    assertThat(run.announcements()).isEqualTo(2);
    assertThat(run.listenerFailures()).isZero();
    assertThat(run.failuresCounted()).isZero();
  }

  @Test
  @DisplayName(
      "Should finish with both results stored when a listener fails at the announcement of the"
          + " remaining results")
  void shouldFinishWithBothResultsStoredWhenAListenerFailsAtTheAnnouncementOfTheRemainingResults() {
    stubImage("/poster.jpg");
    var generation = request("/poster.jpg", ImageRefreshMode.PRESERVE);

    var run = runStepsWhileTheStoredResultListenerFailsAt(Set.of(2));

    assertThat(run.outcome()).isEqualTo(new ArtworkStepsOutcome.Finished(generation));
    assertThat(run.listenerFailures()).isOne();
    assertThat(run.failuresCounted()).isEqualTo(1.0);
    assertThat(artworkOutcomes())
        .containsOnly(
            entry(ImageType.POSTER, new ItemOutcome.Succeeded()),
            entry(ImageType.BACKDROP, new ItemOutcome.Unavailable()));
  }

  @Test
  @DisplayName(
      "Should keep the new files and delete the replaced files when a listener of the replacement's"
          + " stored results first fails after the commit")
  void
      shouldKeepTheNewFilesAndDeleteTheReplacedFilesWhenAListenerOfTheReplacementsStoredResultsFirstFailsAfterTheCommit()
          throws IOException {
    stubImage("/poster.jpg");
    wireMock.stubFor(
        get(urlEqualTo("/new-poster.jpg"))
            .willReturn(aResponse().withStatus(200).withBody(createTestImage(400, 600))));
    request("/poster.jpg", ImageRefreshMode.PRESERVE);
    artworkStepsRunner.runSteps(movie);
    var replacedFiles = storedArtworkFiles();
    var generation = request("/new-poster.jpg", ImageRefreshMode.FORCE_REFRESH);

    var run = runStepsWhileTheStoredResultListenerFailsAt(Set.of(1));

    assertThat(run.outcome()).isEqualTo(new ArtworkStepsOutcome.Finished(generation));
    assertThat(run.listenerFailures()).isOne();
    assertThat(run.failuresCounted()).isEqualTo(1.0);
    assertThat(storedPosterKeys()).containsOnly("/new-poster.jpg");
    assertThat(replacedFiles).isNotEmpty();
    assertThat(storedArtworkFiles())
        .isNotEmpty()
        .hasSameElementsAs(filesOfStoredImages())
        .doesNotContainAnyElementsOf(replacedFiles);
  }

  @Test
  @DisplayName(
      "Should save nothing when a newer generation replaces the attempt's while it waits to save")
  void shouldSaveNothingWhenANewerGenerationReplacesTheAttemptsWhileItWaitsToSave()
      throws Exception {
    stubImage("/poster.jpg");
    var generation = request("/poster.jpg", ImageRefreshMode.PRESERVE);

    try (var connection = dataSource.getConnection();
        var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      connection.setAutoCommit(false);
      try (var replace =
          connection.prepareStatement(
              "UPDATE artwork_request SET generation = nextval('artwork_request_generation')"
                  + " WHERE target_id = ?")) {
        replace.setObject(1, entityId);
        replace.executeUpdate();
      }

      var attempt = executor.submit(() -> artworkStepsRunner.runSteps(movie));
      awaitWaitersBehind(jdbcTemplate, backendPid(connection), 1);
      connection.commit();

      assertThat(attempt.get(10, TimeUnit.SECONDS))
          .isEqualTo(new ArtworkStepsOutcome.Finished(generation));
    }

    assertThat(storedPosterKeys()).isEmpty();
    assertThat(itemResults.findByItem(entityId, ImageEntityType.MOVIE)).isEmpty();
    assertThat(storedArtworkFiles()).isEmpty();
  }

  @Test
  @DisplayName("Should discard saved artwork when a delete of its movie commits first")
  void shouldDiscardSavedArtworkWhenADeleteOfItsMovieCommitsFirst() throws Exception {
    stubImage("/poster.jpg");
    var generation = request("/poster.jpg", ImageRefreshMode.PRESERVE);
    var deletePid = new CompletableFuture<Integer>();
    var commitDelete = new CountDownLatch(1);

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      var delete =
          executor.submit(() ->
              transactionTemplate.executeWithoutResult(_ -> {
                movieService.tryDeleteMovieById(entityId);
                deletePid.complete(
                    jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class));
                awaitLatch(commitDelete);
              }));
      var blockerPid = deletePid.get(10, TimeUnit.SECONDS);

      var attempt = executor.submit(() -> artworkStepsRunner.runSteps(movie));
      awaitWaitersBehind(jdbcTemplate, blockerPid, 1);
      commitDelete.countDown();
      delete.get(10, TimeUnit.SECONDS);

      assertThat(attempt.get(10, TimeUnit.SECONDS))
          .isEqualTo(new ArtworkStepsOutcome.Finished(generation));
    }

    assertThat(storedPosterKeys()).isEmpty();
    assertThat(itemResults.findByItem(entityId, ImageEntityType.MOVIE)).isEmpty();
    assertThat(storedArtworkFiles()).isEmpty();
  }

  @Test
  @DisplayName("Should delete saved artwork when it commits while a delete of its movie waits")
  void shouldDeleteSavedArtworkWhenItCommitsWhileADeleteOfItsMovieWaits() throws Exception {
    stubImage("/poster.jpg");
    var generation = request("/poster.jpg", ImageRefreshMode.PRESERVE);
    itemResults.trySave(
        ItemResult.builder()
            .itemId(entityId)
            .itemType(ImageEntityType.MOVIE)
            .step(ItemStep.ARTWORK)
            .imageType(ImageType.POSTER)
            .outcome(new ItemOutcome.Unavailable())
            .attemptedAt(Instant.parse("2026-09-23T10:00:00Z"))
            .artworkGeneration(0L)
            .build());
    var posterResult =
        RowLockTarget.builder()
            .dataSource(dataSource)
            .table("item_result")
            .keyColumn("item_id")
            .rowId(entityId)
            .build();

    try (var resultLock = lockRow(posterResult);
        var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      var attempt = executor.submit(() -> artworkStepsRunner.runSteps(movie));
      awaitWaitersBehind(jdbcTemplate, resultLock.backendPid(), 1);
      var delete = executor.submit(() -> movieService.tryDeleteMovieById(entityId));
      awaitWaitersBehind(jdbcTemplate, resultLock.backendPid(), 2);
      resultLock.release();

      assertThat(attempt.get(10, TimeUnit.SECONDS))
          .isEqualTo(new ArtworkStepsOutcome.Finished(generation));
      delete.get(10, TimeUnit.SECONDS);
    }

    assertThat(storedPosterKeys()).isEmpty();
    assertThat(itemResults.findByItem(entityId, ImageEntityType.MOVIE)).isEmpty();
    assertThat(storedArtworkFiles()).isEmpty();
  }

  @Test
  @DisplayName("Should store the image once when two attempts download it before either saves it")
  void shouldStoreTheImageOnceWhenTwoAttemptsDownloadItBeforeEitherSavesIt() throws Exception {
    stubImage("/poster.jpg");
    var generation = request("/poster.jpg", ImageRefreshMode.PRESERVE);
    var bothDownloaded = new CyclicBarrier(2);
    var stepsRunner =
        stepsDownloadingWith(
            key -> {
              var image = imageDownloader.downloadImage(key);
              awaitBarrier(bothDownloaded);
              return image;
            },
            Clock.systemUTC());

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      var first = executor.submit(() -> stepsRunner.runSteps(movie));
      var second = executor.submit(() -> stepsRunner.runSteps(movie));

      assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
          .containsOnly(new ArtworkStepsOutcome.Finished(generation));
    }

    assertThat(storedPosterKeys()).hasSize(ImageSize.values().length).containsOnly("/poster.jpg");
    assertThat(posterResult().outcome()).isEqualTo(new ItemOutcome.Succeeded());
    assertThat(storedArtworkFiles()).hasSize(ImageSize.values().length);
  }

  @Test
  @DisplayName(
      "Should keep the saved image's result when a later overlapping attempt of the same"
          + " generation fails to download it")
  void shouldKeepTheSavedImagesResultWhenALaterOverlappingAttemptFailsToDownloadIt()
      throws Exception {
    stubImage("/poster.jpg");
    var generation = request("/poster.jpg", ImageRefreshMode.PRESERVE);
    var clock = new MutableClock(new AtomicReference<>(Instant.parse("2026-10-14T10:00:00Z")));
    var earlierDownloading = new CountDownLatch(1);
    var laterDownloading = new CountDownLatch(1);
    var earlierFinished = new CountDownLatch(1);
    var downloads = new AtomicInteger();
    var stepsRunner =
        stepsDownloadingWith(
            key -> {
              if (downloads.incrementAndGet() == 1) {
                earlierDownloading.countDown();
                awaitLatch(laterDownloading);
                return imageDownloader.downloadImage(key);
              }

              laterDownloading.countDown();
              awaitLatch(earlierFinished);
              throw new ImageDownloadException(404, key, Optional.empty());
            },
            clock);

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      var earlier = executor.submit(() -> stepsRunner.runSteps(movie));
      assertThat(earlierDownloading.await(10, TimeUnit.SECONDS)).isTrue();
      clock.advance(Duration.ofSeconds(1));
      var later = executor.submit(() -> stepsRunner.runSteps(movie));

      assertThat(earlier.get(10, TimeUnit.SECONDS))
          .isEqualTo(new ArtworkStepsOutcome.Finished(generation));
      earlierFinished.countDown();
      later.get(10, TimeUnit.SECONDS);
    }

    assertThat(storedPosterKeys()).hasSize(ImageSize.values().length);
    assertThat(posterResult().outcome()).isEqualTo(new ItemOutcome.Succeeded());
  }

  @Test
  @DisplayName(
      "Should report the saved, failed and pending images of a partly finished request when a new"
          + " reporter starts after a restart")
  void shouldReportThePartlyFinishedRequestsImagesWhenANewReporterStartsAfterARestart() {
    jdbcTemplate.update("DELETE FROM artwork_request");
    stubImage("/poster.jpg");
    wireMock.stubFor(get(urlEqualTo("/backdrop.jpg")).willReturn(aResponse().withStatus(503)));
    var requestedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    transactionTemplate.execute(_ ->
        requests.saveRequest(
            NewArtworkRequest.builder()
                .artwork(
                    ArtworkSources.builder()
                        .targetId(entityId)
                        .targetType(ImageEntityType.MOVIE)
                        .sources(
                            List.of(
                                new TmdbImageSource(ImageType.POSTER, "/poster.jpg"),
                                new TmdbImageSource(ImageType.BACKDROP, "/backdrop.jpg")))
                        .build())
                .refreshMode(ImageRefreshMode.PRESERVE)
                .requestedAt(requestedAt)
                .build()));
    artworkStepsRunner.runSteps(movie);
    var clock = new MutableClock(new AtomicReference<>(Instant.now()));

    var afterRestart = new ArtworkProgressReporter(requests, itemResults, clock);

    assertThat(afterRestart.reportProgress())
        .filteredOn(report -> report.priority() == ArtworkPriority.PRIMARY)
        .singleElement()
        .isEqualTo(
            ArtworkProgressReport.builder()
                .priority(ArtworkPriority.PRIMARY)
                .counts(FinishedImageCounts.builder().saved(1).failed(1).build())
                .pending(1)
                .elapsed(Duration.between(requestedAt, clock.instant()))
                .build());
  }

  private ArtworkStepsRunner stepsDownloadingWith(TmdbImageDownloader downloader, Clock clock) {
    return ArtworkStepsRunner.builder()
        .requests(requests)
        .itemResults(itemResults)
        .imageService(imageService)
        .imageDownloader(downloader)
        .cpuPermits(cpuPermits)
        .clock(clock)
        .announcer(announcer)
        .build();
  }

  private static void awaitBarrier(CyclicBarrier barrier) throws InterruptedException {
    try {
      barrier.await(10, TimeUnit.SECONDS);
    } catch (BrokenBarrierException | TimeoutException e) {
      throw new IllegalStateException("The other attempt never downloaded the image", e);
    }
  }

  private long request(String key, ImageRefreshMode refreshMode) {
    return transactionTemplate.execute(_ ->
        requests
            .saveRequest(
                NewArtworkRequest.builder()
                    .artwork(posterArtwork(key))
                    .refreshMode(refreshMode)
                    .requestedAt(Instant.now())
                    .build())
            .generation());
  }

  private void saveRequest(NewArtworkRequest.NewArtworkRequestBuilder request) {
    transactionTemplate.executeWithoutResult(_ -> requests.saveRequest(request.build()));
  }

  private NewArtworkRequest.NewArtworkRequestBuilder posterAndBackdropRequest() {
    return NewArtworkRequest.builder()
        .artwork(
            ArtworkSources.builder()
                .targetId(entityId)
                .targetType(ImageEntityType.MOVIE)
                .sources(
                    List.of(
                        new TmdbImageSource(ImageType.POSTER, "/poster.jpg"),
                        new TmdbImageSource(ImageType.BACKDROP, "/backdrop.jpg")))
                .build())
        .requestedAt(Instant.now());
  }

  private ArtworkSources posterArtwork(String key) {
    return ArtworkSources.builder()
        .targetId(entityId)
        .targetType(ImageEntityType.MOVIE)
        .sources(List.of(new TmdbImageSource(ImageType.POSTER, key)))
        .build();
  }

  private void stubImage(String key) {
    wireMock.stubFor(
        get(urlEqualTo(key))
            .willReturn(aResponse().withStatus(200).withBody(createTestImage(600, 900))));
  }

  private List<String> storedPosterKeys() {
    return imageRepository
        .findByEntityIdAndEntityTypeAndImageType(entityId, ImageEntityType.MOVIE, ImageType.POSTER)
        .stream()
        .map(Image::getKey)
        .toList();
  }

  private ItemResult posterResult() {
    return itemResults.findByItem(entityId, ImageEntityType.MOVIE).stream()
        .filter(result -> result.step() == ItemStep.ARTWORK)
        .filter(result -> result.imageType() == ImageType.POSTER)
        .findFirst()
        .orElseThrow();
  }

  private Map<ImageType, ItemOutcome> artworkOutcomes() {
    return itemResults.findByItem(entityId, ImageEntityType.MOVIE).stream()
        .filter(result -> result.step() == ItemStep.ARTWORK)
        .collect(Collectors.toMap(ItemResult::imageType, ItemResult::outcome));
  }

  private List<Path> storedArtworkFiles() throws IOException {
    var directory = Path.of(imageProperties.storagePath(), "movie", entityId.toString());
    if (Files.notExists(directory)) {
      return List.of();
    }

    try (var files = Files.walk(directory)) {
      return files.filter(Files::isRegularFile).toList();
    }
  }

  private List<Path> filesOfStoredImages() {
    return imageRepository.findByEntityIdAndEntityType(entityId, ImageEntityType.MOVIE).stream()
        .map(image -> Path.of(imageProperties.storagePath()).resolve(image.getPath()))
        .toList();
  }

  // The listener hears each announcement of the target's stored results and throws at the given
  // ones; the run keeps how often it threw and how many failures the announcements counted.
  private ListenedRun runStepsWhileTheStoredResultListenerFailsAt(Set<Integer> failing) {
    var announcements = new AtomicInteger();
    var listenerFailures = new AtomicInteger();
    var countedBefore = countedAnnouncementFailures();
    var outcome =
        onEachStoredResultAnnouncementWhile(
            () -> {
              if (failing.contains(announcements.incrementAndGet())) {
                listenerFailures.incrementAndGet();
                throw new IllegalStateException("A listener of stored results failed");
              }
            },
            () -> artworkStepsRunner.runSteps(movie));
    return new ListenedRun(
        outcome,
        announcements.get(),
        listenerFailures.get(),
        countedAnnouncementFailures() - countedBefore);
  }

  private record ListenedRun(
      ArtworkStepsOutcome outcome,
      int announcements,
      int listenerFailures,
      double failuresCounted) {}

  private double countedAnnouncementFailures() {
    return Optional.ofNullable(
            meterRegistry.find(ArtworkResultsAnnouncer.FAILURES_METRIC).counter())
        .map(Counter::count)
        .orElse(0.0);
  }

  private <T> T onEachStoredResultAnnouncementWhile(Runnable listener, Supplier<T> action) {
    ApplicationListener<ApplicationEvent> listening =
        event -> {
          if (event instanceof PayloadApplicationEvent<?> payload
              && payload.getPayload() instanceof ArtworkResultsStoredEvent stored
              && stored.targetId().equals(entityId)) {
            listener.run();
          }
        };
    context.addApplicationListener(listening);
    try {
      return action.get();
    } finally {
      context.removeApplicationListener(listening);
    }
  }

  // Reads on another connection. The last write leaves nothing pending, and its announcement waits
  // for the wait to end, which holds the deletion of the files it replaced.
  private Announcement holdLastAnnouncement(
      UUID libraryOperationId, CountDownLatch waitEnded, List<Path> replacedFiles) {
    var pendingElsewhere =
        CompletableFuture.supplyAsync(() ->
                requests.findPrimaryTargetsAwaitingResultForLibraryOperation(libraryOperationId))
            .orTimeout(10, TimeUnit.SECONDS)
            .join();
    var ended = pendingElsewhere.isEmpty() && awaitWithinBound(waitEnded);
    var replacedFilesLeft = replacedFiles.stream().filter(Files::exists).toList();
    return new Announcement(pendingElsewhere, ended, replacedFilesLeft);
  }

  private record Announcement(
      Set<UUID> pendingElsewhere, boolean waitEnded, List<Path> replacedFilesLeft) {}

  private static boolean awaitWithinBound(CountDownLatch latch) {
    try {
      return latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  // As a library operation waits for its artwork. Before the 30 s full read, only events prompt a
  // read.
  private ResultWait<UUID> operationWait(UUID libraryOperationId, Semaphore fullReads) {
    return ResultWait.<UUID>builder()
        .events(attemptEnds.events())
        .clock(Clock.systemUTC())
        .sleeper(Sleeper.parking())
        .checkInterval(Duration.ofMillis(50))
        .pending(Set.of())
        .readAll(_ -> {
          var pending =
              requests.findPrimaryTargetsAwaitingResultForLibraryOperation(libraryOperationId);
          fullReads.release();
          return pending;
        })
        .readNamed(targetIds ->
            requests.findPrimaryTargetsAwaitingResultForLibraryOperation(
                libraryOperationId, targetIds))
        .keysCanJoin(true)
        .build();
  }

  private <T> T rejectSucceededResultsWhile(Supplier<T> action) {
    jdbcTemplate.execute(
        """
        CREATE FUNCTION reject_succeeded_item_result() RETURNS trigger AS $$
        BEGIN
          RAISE EXCEPTION 'simulated item result write failure';
        END
        $$ LANGUAGE plpgsql
        """);
    jdbcTemplate.execute(
        """
        CREATE TRIGGER reject_succeeded_item_result
        BEFORE INSERT OR UPDATE ON item_result
        FOR EACH ROW WHEN (NEW.outcome = 'SUCCEEDED' AND NEW.item_id = '%s')
        EXECUTE FUNCTION reject_succeeded_item_result()
        """
            .formatted(entityId));
    try {
      return action.get();
    } finally {
      jdbcTemplate.execute("DROP TRIGGER reject_succeeded_item_result ON item_result");
      jdbcTemplate.execute("DROP FUNCTION reject_succeeded_item_result()");
    }
  }
}
