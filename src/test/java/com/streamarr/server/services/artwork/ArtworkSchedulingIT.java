package com.streamarr.server.services.artwork;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static com.streamarr.server.fakes.TestImages.createTestImage;
import static com.streamarr.server.fixtures.ImageFixture.imageBuilder;
import static com.streamarr.server.support.HeldResponses.held;
import static com.streamarr.server.support.StoppedInstanceExecution.FEWER_THAN_FOUR_MISSED_HEARTBEATS;
import static com.streamarr.server.support.StoppedInstanceExecution.MORE_THAN_FOUR_MISSED_HEARTBEATS;
import static com.streamarr.server.support.StoppedInstanceExecution.completingWhenStoppedInstancesAreChecked;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.github.tomakehurst.wiremock.client.MappingBuilder;
import com.streamarr.server.AbstractWireMockIntegrationTest;
import com.streamarr.server.config.ArtworkPrioritySchedulers;
import com.streamarr.server.config.ArtworkScheduler;
import com.streamarr.server.domain.media.ArtworkBacklog;
import com.streamarr.server.domain.media.ArtworkCompletionEvidence;
import com.streamarr.server.domain.media.ArtworkPriority;
import com.streamarr.server.domain.media.ArtworkSources;
import com.streamarr.server.domain.media.ArtworkTarget;
import com.streamarr.server.domain.media.Image;
import com.streamarr.server.domain.media.ImageEntityType;
import com.streamarr.server.domain.media.ImageRefreshMode;
import com.streamarr.server.domain.media.ImageSource;
import com.streamarr.server.domain.media.ImageSource.TmdbImageSource;
import com.streamarr.server.domain.media.ImageType;
import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.ItemOutcome;
import com.streamarr.server.domain.media.ItemResult;
import com.streamarr.server.domain.media.ItemStep;
import com.streamarr.server.domain.media.NewArtworkRequest;
import com.streamarr.server.domain.media.PendingArtworkRequest;
import com.streamarr.server.domain.media.StoredArtworkRequest;
import com.streamarr.server.domain.metadata.Person;
import com.streamarr.server.fakes.AdvanceableSystemClock;
import com.streamarr.server.fixtures.SavedMediaFixture;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.PersonRepository;
import com.streamarr.server.repositories.media.ArtworkRequestRepository;
import com.streamarr.server.repositories.media.ImageRepository;
import com.streamarr.server.repositories.media.ItemResultRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.concurrency.CpuPermits;
import com.streamarr.server.services.metadata.TmdbImageDownloader;
import com.streamarr.server.support.ArtworkSchedulerStarter;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.ExecutionEnd;
import com.streamarr.server.support.HeldDatabaseRead;
import com.streamarr.server.support.ScheduledExecutionRow;
import com.streamarr.server.support.StoppedInstanceExecution;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import lombok.Builder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Artwork Scheduling Integration Tests")
class ArtworkSchedulingIT extends AbstractWireMockIntegrationTest {

  private static final Duration BOUND = Duration.ofSeconds(20);
  private static final Duration FIRST_RETRY_DELAY = Duration.ofSeconds(5);
  private static final Duration LONGER_THAN_THE_FIRST_RETRY_DELAY = Duration.ofSeconds(6);
  private static final String PRIMARY_TABLE = ArtworkSchedulerStarter.PRIMARY_TABLE;
  private static final String BACKGROUND_TABLE = ArtworkSchedulerStarter.BACKGROUND_TABLE;
  private static final String PROBE_TABLE = "scheduled_tasks";
  private static final ImageSource POSTER = new TmdbImageSource(ImageType.POSTER, "/poster.jpg");
  private static final ImageSource BACKDROP =
      new TmdbImageSource(ImageType.BACKDROP, "/backdrop.jpg");

  @Autowired private ArtworkPrioritySchedulers contextSchedulers;
  @Autowired private ArtworkRequestService artworkRequestService;
  @Autowired private ArtworkRunWaiter artworkRunWaiter;
  @Autowired private ArtworkStepsRunner artworkStepsRunner;
  @Autowired private ImageService imageService;
  @Autowired private TmdbImageDownloader imageDownloader;
  @Autowired private CpuPermits cpuPermits;
  @Autowired private ArtworkRequestRepository requests;
  @Autowired private ItemResultRepository itemResults;
  @Autowired private ImageRepository imageRepository;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private PersonRepository personRepository;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private ApplicationContext applicationContext;
  @Autowired private ArtworkResultsAnnouncer announcer;

  private final List<ArtworkScheduler> startedSchedulers = new ArrayList<>();
  private UUID movieId;

  // Each test runs its own artwork schedulers against the shared tables, so the context's
  // schedulers must not pick the test's executions.
  @BeforeEach
  void setUp() {
    contextSchedulers.stop();
    deleteArtworkRequestsAndTasks();
    wireMock.resetAll();
    movieId = SavedMediaFixture.saveMovie(libraryRepository, movieRepository).getId();
  }

  // Requests left pending would run on the context's schedulers in later test classes.
  @AfterEach
  void tearDown() {
    startedSchedulers.forEach(ArtworkScheduler::stop);
    deleteArtworkRequestsAndTasks();
    contextSchedulers.start();
  }

  private void deleteArtworkRequestsAndTasks() {
    jdbcTemplate.update("DELETE FROM artwork_request");
    jdbcTemplate.update("DELETE FROM " + PRIMARY_TABLE);
    jdbcTemplate.update("DELETE FROM " + BACKGROUND_TABLE);
  }

  @Test
  @DisplayName(
      "Should save the poster and backdrop with their results when the server restarts before the"
          + " downloads finish")
  void shouldSaveThePosterAndBackdropWithTheirResultsWhenTheServerRestartsBeforeDownloadsFinish()
      throws Exception {
    stubHeldImage("/poster.jpg");
    stubHeldImage("/backdrop.jpg");
    var beforeRestart = startPrimaryScheduler(new AbstractSchedulerListener() {});
    var run = requestMovieArtwork(ImageRefreshMode.PRESERVE, POSTER, BACKDROP);
    heldResponses.awaitHeldResponses(1, BOUND);

    beforeRestart.stop();

    assertThat(imageRepository.findByEntityIdAndEntityType(movieId, ImageEntityType.MOVIE))
        .isEmpty();
    heldResponses.release();
    startPrimaryScheduler(new AbstractSchedulerListener() {});

    var summary = awaitRun(run);

    assertThat(summary.counts()).isEqualTo(FinishedImageCounts.builder().saved(2).build());
    assertThat(artworkOutcomes())
        .containsOnly(new ItemOutcome.Succeeded(), new ItemOutcome.Succeeded())
        .hasSize(2);
    assertThat(imageRepository.findByEntityIdAndEntityType(movieId, ImageEntityType.MOVIE))
        .extracting(Image::getImageType)
        .containsOnly(ImageType.POSTER, ImageType.BACKDROP);
  }

  @ParameterizedTest
  @EnumSource(ArtworkPriority.class)
  @DisplayName(
      "Should run the steps again when a stopped server instance left their execution picked")
  void shouldRunTheStepsAgainWhenAStoppedServerInstanceLeftTheirExecutionPicked(
      ArtworkPriority priority) throws Exception {
    stubImage("/poster.jpg");
    stubImage("/profile.jpg");
    var target = requestArtwork(priority);
    var stopped = leftPicked(priority, target, MORE_THAN_FOUR_MISSED_HEARTBEATS);
    stopped.leave(jdbcTemplate);
    var completed = new CompletableFuture<ExecutionComplete>();

    startedSchedulers.add(primaryScheduler().build().start(priority, completedInto(completed)));
    completed.get(BOUND.toSeconds(), TimeUnit.SECONDS);

    assertThat(imageRepository.findByEntityIdAndEntityType(target.targetId(), target.targetType()))
        .isNotEmpty();
    assertThat(scheduledArtworkTasks(stopped.table())).isZero();
  }

  @ParameterizedTest
  @EnumSource(ArtworkPriority.class)
  @DisplayName(
      "Should leave the steps to the server instance that picked them when that instance missed"
          + " fewer than four heartbeats")
  void shouldLeaveTheStepsToTheServerInstanceThatPickedThemWhenItMissedFewerThanFourHeartbeats(
      ArtworkPriority priority) throws Exception {
    var target = requestArtwork(priority);
    var stillHeartbeating = leftPicked(priority, target, FEWER_THAN_FOUR_MISSED_HEARTBEATS);
    stillHeartbeating.leave(jdbcTemplate);
    var checked = new CompletableFuture<Void>();

    startedSchedulers.add(
        primaryScheduler()
            .build()
            .start(priority, completingWhenStoppedInstancesAreChecked(checked)));
    checked.get(BOUND.toSeconds(), TimeUnit.SECONDS);

    assertThat(stillHeartbeating.stillPicked(jdbcTemplate)).isTrue();
  }

  @Test
  @DisplayName(
      "Should store a temporary failure and save the image later when the host answers too many requests")
  void shouldStoreATemporaryFailureAndSaveTheImageLaterWhenTheHostAnswersTooManyRequests()
      throws Exception {
    stubTooManyRequestsThenImage(
        RateLimitedImage.builder()
            .path("/poster.jpg")
            .tooManyRequests(6)
            .lastWait(Duration.ZERO)
            .build());
    stubImage("/backdrop.jpg");
    var failed = new CompletableFuture<ExecutionComplete>();
    var saved = new CompletableFuture<ExecutionComplete>();
    var clock = new AdvanceableSystemClock();
    startPrimaryScheduler(
        primaryScheduler().clock(clock).build(),
        new AbstractSchedulerListener() {
          @Override
          public void onExecutionComplete(ExecutionComplete completed) {
            if (!failed.isDone()) {
              failed.complete(completed);
              return;
            }

            saved.complete(completed);
          }
        });
    var run = requestMovieArtwork(ImageRefreshMode.PRESERVE, POSTER, BACKDROP);

    var firstAttempt = awaitRun(run);
    failed.get(BOUND.toSeconds(), TimeUnit.SECONDS);

    assertThat(firstAttempt.counts())
        .isEqualTo(FinishedImageCounts.builder().saved(1).failed(1).build());
    assertThat(posterResult().outcome())
        .isInstanceOfSatisfying(
            ItemOutcome.Failed.class,
            outcome -> assertThat(outcome.reason()).isEqualTo(ItemFailureReason.TEMPORARY));
    assertThat(consecutiveFailures()).isOne();
    assertThat(retryDelay()).isEqualTo(FIRST_RETRY_DELAY);

    clock.advance(FIRST_RETRY_DELAY);

    saved.get(BOUND.toSeconds(), TimeUnit.SECONDS);

    assertThat(posterResult().outcome()).isEqualTo(new ItemOutcome.Succeeded());
    assertThat(
            imageRepository.findByEntityIdAndEntityTypeAndImageType(
                movieId, ImageEntityType.MOVIE, ImageType.POSTER))
        .isNotEmpty();
  }

  // Polls an hour apart leave the retry to the timer that its reschedule sets.
  @Test
  @DisplayName(
      "Should save the image at the host's Retry-After without another poll when the host answers"
          + " too many requests")
  void shouldSaveTheImageAtTheHostsRetryAfterWithoutAnotherPollWhenTheHostAnswersTooManyRequests()
      throws Exception {
    stubTooManyRequestsThenImage(
        RateLimitedImage.builder()
            .path("/poster.jpg")
            .tooManyRequests(6)
            .lastWait(LONGER_THAN_THE_FIRST_RETRY_DELAY)
            .build());
    var failed = new CompletableFuture<ExecutionComplete>();
    var saved = new CompletableFuture<ExecutionComplete>();
    startPrimaryScheduler(
        primaryScheduler().pollingInterval(Duration.ofHours(1)).build(),
        new AbstractSchedulerListener() {
          @Override
          public void onExecutionComplete(ExecutionComplete completed) {
            if (!failed.isDone()) {
              failed.complete(completed);
              return;
            }

            saved.complete(completed);
          }
        });
    requestMovieArtwork(ImageRefreshMode.PRESERVE, POSTER);

    failed.get(BOUND.toSeconds(), TimeUnit.SECONDS);

    assertThat(retryDelay()).isEqualTo(LONGER_THAN_THE_FIRST_RETRY_DELAY);

    saved.get(BOUND.toSeconds(), TimeUnit.SECONDS);

    assertThat(posterResult().outcome()).isEqualTo(new ItemOutcome.Succeeded());
  }

  // Polls an hour apart leave each retry to the timer that its reschedule sets. The host asks
  // for no wait, so each retry waits the exponential backoff.
  @Test
  @DisplayName(
      "Should save the image after two exponential delays when two scheduled attempts are rate"
          + " limited")
  void shouldSaveTheImageAfterTwoExponentialDelaysWhenTwoScheduledAttemptsAreRateLimited()
      throws Exception {
    stubTooManyRequestsThenImage(
        RateLimitedImage.builder()
            .path("/poster.jpg")
            .tooManyRequests(12)
            .lastWait(Duration.ZERO)
            .build());
    var attempts = new LinkedBlockingQueue<ExecutionComplete>();
    startPrimaryScheduler(
        primaryScheduler().pollingInterval(Duration.ofHours(1)).build(),
        new AbstractSchedulerListener() {
          @Override
          public void onExecutionComplete(ExecutionComplete completed) {
            attempts.add(completed);
          }
        });
    requestMovieArtwork(ImageRefreshMode.PRESERVE, POSTER);

    assertThat(attempts.poll(BOUND.toSeconds(), TimeUnit.SECONDS)).as("First attempt").isNotNull();
    assertThat(retryDelay()).isEqualTo(FIRST_RETRY_DELAY);
    assertThat(attempts.poll(BOUND.toSeconds(), TimeUnit.SECONDS)).as("Second attempt").isNotNull();
    assertThat(consecutiveFailures()).isEqualTo(2);
    assertThat(retryDelay()).isEqualTo(FIRST_RETRY_DELAY.multipliedBy(2));
    assertThat(attempts.poll(BOUND.toSeconds(), TimeUnit.SECONDS)).as("Third attempt").isNotNull();

    assertThat(posterResult().outcome()).isEqualTo(new ItemOutcome.Succeeded());
  }

  @Test
  @DisplayName(
      "Should save nothing from a preserving attempt when it finishes after a forced refresh")
  void shouldSaveNothingFromAPreservingAttemptWhenItFinishesAfterAForcedRefresh() throws Exception {
    imageRepository.save(
        imageBuilder(movieId).key("/poster.jpg").path("movie/poster-small.jpg").build());
    stubImage("/poster.jpg");
    stubHeldImage("/backdrop.jpg");
    startPrimaryScheduler(new AbstractSchedulerListener() {});
    requestMovieArtwork(ImageRefreshMode.PRESERVE, POSTER, BACKDROP);
    var preserveGeneration = requests.findRequest(movie()).orElseThrow().generation();
    heldResponses.awaitHeldResponses(1, BOUND);

    var forced = requestMovieArtwork(ImageRefreshMode.FORCE_REFRESH, POSTER, BACKDROP);
    heldResponses.release();

    assertThat(awaitRun(forced).counts()).isEqualTo(FinishedImageCounts.builder().saved(2).build());
    assertThat(itemResults.findByItem(movieId, ImageEntityType.MOVIE))
        .filteredOn(result -> result.step() == ItemStep.ARTWORK)
        .hasSize(2)
        .allSatisfy(
            result -> assertThat(result.artworkGeneration()).isGreaterThan(preserveGeneration));
  }

  @Test
  @DisplayName("Should remove the scheduled task when its target was deleted before the steps ran")
  void shouldRemoveTheScheduledTaskWhenItsTargetWasDeletedBeforeTheStepsRan() throws Exception {
    requestMovieArtwork(ImageRefreshMode.PRESERVE, POSTER);
    movieRepository.deleteById(movieId);
    var completed = new CompletableFuture<ExecutionComplete>();

    startPrimaryScheduler(completedInto(completed));

    completed.get(BOUND.toSeconds(), TimeUnit.SECONDS);
    assertThat(scheduledArtworkTasks(PRIMARY_TABLE)).isZero();
    assertThat(wireMock.getAllServeEvents()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep the request and retry after a backoff when an attempt fails unexpectedly")
  void shouldKeepTheRequestAndRetryAfterABackoffWhenAnAttemptFailsUnexpectedly() throws Exception {
    requestMovieArtwork(ImageRefreshMode.PRESERVE, POSTER);
    var unreadable = new DataAccessResourceFailureException("database unavailable");
    var failingSteps = stepsReadingRequestsFrom(new UnreadableRequests(requests, () -> unreadable));
    var completed = new CompletableFuture<ExecutionComplete>();

    startPrimaryScheduler(
        primaryScheduler().stepsRunner(failingSteps).build(), completedInto(completed));

    assertThat(completed.get(BOUND.toSeconds(), TimeUnit.SECONDS).getCause()).contains(unreadable);
    assertThat(requests.findRequest(movie())).isPresent();
    assertThat(consecutiveFailures()).isOne();
    assertThat(retryDelay()).isEqualTo(FIRST_RETRY_DELAY);
  }

  @ParameterizedTest
  @EnumSource(ArtworkPriority.class)
  @DisplayName(
      "Should release the steps without a failure when their scheduler shuts down while the steps'"
          + " first read waits for the database")
  void shouldReleaseTheStepsWithoutAFailureWhenTheirSchedulerShutsDownWhileTheirFirstReadWaits(
      ArtworkPriority priority) throws Exception {
    requestArtwork(priority);
    var held = new HeldDatabaseRead();
    var heldSteps =
        stepsReadingRequestsFrom(new UnreadableRequests(requests, held::failureAtTheInterrupt));
    var executionEnd = new ExecutionEnd();
    var scheduler =
        startScheduler(
            ArtworkSchedulerStarter.fromContext(applicationContext).toBuilder()
                .stepsRunner(heldSteps)
                .build(),
            priority,
            executionEnd);
    try {
      held.awaitHeld(BOUND);
    } finally {
      BoundedTask.runWithin(BOUND, scheduler::stop);
    }

    executionEnd.await(BOUND);
    ScheduledExecutionRow.onlyRowOf(jdbcTemplate, ArtworkSchedulerStarter.tableOf(priority))
        .assertClaimableWithoutAFailureAt(Instant.now());
  }

  @Test
  @DisplayName(
      "Should save the artwork when its steps are scheduled again outside a transaction while a"
          + " starting scheduler picks them")
  void shouldSaveTheArtworkWhenItsStepsAreScheduledAgainWhileAStartingSchedulerPicksThem()
      throws Exception {
    stubImage("/poster.jpg");
    var run = requestMovieArtwork(ImageRefreshMode.PRESERVE, POSTER);
    var completed = new CompletableFuture<ExecutionComplete>();
    var scheduler = startPrimaryScheduler(completedInto(completed));

    scheduler.scheduleSteps(movie());

    completed.get(BOUND.toSeconds(), TimeUnit.SECONDS);
    assertThat(awaitRun(run).counts())
        .isEqualTo(FinishedImageCounts.builder().saved(1).unavailable(1).build());
  }

  @Test
  @DisplayName("Should keep one running scheduler when started twice and none when stopped twice")
  void shouldKeepOneRunningSchedulerWhenStartedTwiceAndNoneWhenStoppedTwice() {
    var scheduler = startPrimaryScheduler(new AbstractSchedulerListener() {});

    scheduler.start();
    var runningAfterSecondStart = scheduler.isRunning();
    scheduler.stop();
    scheduler.stop();

    assertThat(runningAfterSecondStart).isTrue();
    assertThat(scheduler.isRunning()).isFalse();
    assertThat(contextSchedulers.isRunning()).isFalse();
  }

  @Test
  @DisplayName("Should keep artwork executions out of the probe table when artwork is requested")
  void shouldKeepArtworkExecutionsOutOfTheProbeTableWhenArtworkIsRequested() {
    var probeExecutionsBefore = scheduledArtworkTasks(PROBE_TABLE);

    requestMovieArtwork(ImageRefreshMode.PRESERVE, POSTER);
    requestPersonArtwork();

    assertThat(scheduledArtworkTasks(PRIMARY_TABLE)).isOne();
    assertThat(scheduledArtworkTasks(BACKGROUND_TABLE)).isOne();
    assertThat(scheduledArtworkTasks(PROBE_TABLE)).isEqualTo(probeExecutionsBefore);
  }

  @Test
  @DisplayName(
      "Should store no request and schedule no steps when the metadata transaction rolls back")
  void shouldStoreNoRequestAndScheduleNoStepsWhenTheMetadataTransactionRollsBack() {
    var run =
        artworkRequestService.openLibraryOperationRun(
            "scan", ImageRefreshMode.PRESERVE, UUID.randomUUID());

    transactionTemplate.executeWithoutResult(status -> {
      artworkRequestService.requestPrimaryArtwork(run, movieArtwork(POSTER));
      status.setRollbackOnly();
    });

    assertThat(requests.findRequest(movie())).isEmpty();
    assertThat(scheduledArtworkTasks(PRIMARY_TABLE)).isZero();
  }

  private ArtworkScheduler startPrimaryScheduler(AbstractSchedulerListener listener) {
    return startPrimaryScheduler(primaryScheduler().build(), listener);
  }

  private ArtworkScheduler startPrimaryScheduler(
      ArtworkSchedulerStarter starter, AbstractSchedulerListener listener) {
    return startScheduler(starter, ArtworkPriority.PRIMARY, listener);
  }

  private ArtworkScheduler startScheduler(
      ArtworkSchedulerStarter starter,
      ArtworkPriority priority,
      AbstractSchedulerListener listener) {
    var scheduler = starter.start(priority, listener);
    startedSchedulers.add(scheduler);
    return scheduler;
  }

  private ArtworkStepsRunner stepsReadingRequestsFrom(ArtworkRequestRepository requests) {
    return ArtworkStepsRunner.builder()
        .requests(requests)
        .itemResults(itemResults)
        .imageService(imageService)
        .imageDownloader(imageDownloader)
        .cpuPermits(cpuPermits)
        .clock(Clock.systemUTC())
        .announcer(announcer)
        .build();
  }

  private ArtworkSchedulerStarter.ArtworkSchedulerStarterBuilder primaryScheduler() {
    return ArtworkSchedulerStarter.fromContext(applicationContext).toBuilder()
        .stepsRunner(artworkStepsRunner);
  }

  private ArtworkTarget requestArtwork(ArtworkPriority priority) {
    return switch (priority) {
      case PRIMARY -> {
        requestMovieArtwork(ImageRefreshMode.PRESERVE, POSTER);
        yield movie();
      }
      case BACKGROUND -> requestPersonArtwork();
    };
  }

  private ArtworkTarget requestPersonArtwork() {
    var personId =
        personRepository
            .saveAndFlush(
                Person.builder()
                    .name("Artwork Person")
                    .sourceId(UUID.randomUUID().toString())
                    .build())
            .getId();
    transactionTemplate.executeWithoutResult(_ ->
        artworkRequestService.requestBackgroundArtwork(
            ArtworkSources.builder()
                .targetId(personId)
                .targetType(ImageEntityType.PERSON)
                .sources(List.of(new TmdbImageSource(ImageType.PROFILE, "/profile.jpg")))
                .build(),
            ImageRefreshMode.PRESERVE));
    return new ArtworkTarget(personId, ImageEntityType.PERSON);
  }

  private static StoppedInstanceExecution leftPicked(
      ArtworkPriority priority, ArtworkTarget target, Duration lastHeartbeatAgo) {
    var leftPicked = StoppedInstanceExecution.builder().lastHeartbeatAgo(lastHeartbeatAgo);
    var instanceId = ArtworkStepsTask.instanceId(target);
    return switch (priority) {
      case PRIMARY ->
          leftPicked
              .table(PRIMARY_TABLE)
              .instance(TaskInstanceId.of("primary-artwork-steps", instanceId))
              .build();
      case BACKGROUND ->
          leftPicked
              .table(BACKGROUND_TABLE)
              .instance(TaskInstanceId.of("background-artwork-steps", instanceId))
              .build();
    };
  }

  private ArtworkRun requestMovieArtwork(ImageRefreshMode refreshMode, ImageSource... sources) {
    var run = artworkRequestService.openLibraryOperationRun("scan", refreshMode, UUID.randomUUID());
    transactionTemplate.executeWithoutResult(
        _ -> artworkRequestService.requestPrimaryArtwork(run, movieArtwork(sources)));
    run.close();
    return run;
  }

  private ArtworkRunSummary awaitRun(ArtworkRun run) throws Exception {
    try (var wait = BoundedTask.start(() -> artworkRunWaiter.awaitLibraryOperationResults(run))) {
      return wait.await(BOUND);
    }
  }

  private ArtworkSources movieArtwork(ImageSource... sources) {
    return ArtworkSources.builder()
        .targetId(movieId)
        .targetType(ImageEntityType.MOVIE)
        .sources(List.of(sources))
        .build();
  }

  private ArtworkTarget movie() {
    return new ArtworkTarget(movieId, ImageEntityType.MOVIE);
  }

  private List<ItemOutcome> artworkOutcomes() {
    return itemResults.findByItem(movieId, ImageEntityType.MOVIE).stream()
        .filter(result -> result.step() == ItemStep.ARTWORK)
        .map(ItemResult::outcome)
        .toList();
  }

  private ItemResult posterResult() {
    return itemResults.findByItem(movieId, ImageEntityType.MOVIE).stream()
        .filter(result -> result.imageType() == ImageType.POSTER)
        .findFirst()
        .orElseThrow();
  }

  private int consecutiveFailures() {
    return jdbcTemplate.queryForObject(
        "SELECT consecutive_failures FROM " + PRIMARY_TABLE, Integer.class);
  }

  private Duration retryDelay() {
    return jdbcTemplate.queryForObject(
        "SELECT execution_time, last_failure FROM " + PRIMARY_TABLE,
        (row, _) ->
            Duration.between(
                row.getObject("last_failure", OffsetDateTime.class),
                row.getObject("execution_time", OffsetDateTime.class)));
  }

  private static AbstractSchedulerListener completedInto(
      CompletableFuture<ExecutionComplete> completed) {
    return new AbstractSchedulerListener() {
      @Override
      public void onExecutionComplete(ExecutionComplete complete) {
        completed.complete(complete);
      }
    };
  }

  /** Fails every read of a pending request with the failure that {@code failure} returns. */
  private record UnreadableRequests(
      ArtworkRequestRepository delegate, Supplier<RuntimeException> failure)
      implements ArtworkRequestRepository {

    @Override
    public SavedArtworkRequest saveRequest(NewArtworkRequest request) {
      return delegate.saveRequest(request);
    }

    @Override
    public Optional<StoredArtworkRequest> findRequest(ArtworkTarget target) {
      throw failure.get();
    }

    @Override
    public Optional<PendingArtworkRequest> lockPendingRequest(ArtworkTarget target) {
      return delegate.lockPendingRequest(target);
    }

    @Override
    public long countPrimaryImagesAwaitingResultForLibraryOperation(UUID libraryOperationId) {
      return delegate.countPrimaryImagesAwaitingResultForLibraryOperation(libraryOperationId);
    }

    @Override
    public Set<UUID> findPrimaryTargetsAwaitingResultForLibraryOperation(UUID libraryOperationId) {
      return delegate.findPrimaryTargetsAwaitingResultForLibraryOperation(libraryOperationId);
    }

    @Override
    public Set<UUID> findPrimaryTargetsAwaitingResultForLibraryOperation(
        UUID libraryOperationId, Collection<UUID> targetIds) {
      return delegate.findPrimaryTargetsAwaitingResultForLibraryOperation(
          libraryOperationId, targetIds);
    }

    @Override
    public boolean tryCompleteGeneration(ArtworkTarget target, long generation) {
      return delegate.tryCompleteGeneration(target, generation);
    }

    @Override
    public List<ArtworkCompletionEvidence> findCompletionEvidence(
        Collection<ArtworkTarget> targets) {
      return delegate.findCompletionEvidence(targets);
    }

    @Override
    public Map<ImageEntityType, ArtworkBacklog> findArtworkBacklogByTargetType() {
      return delegate.findArtworkBacklogByTargetType();
    }
  }

  private int scheduledArtworkTasks(String table) {
    return jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Integer.class);
  }

  private void stubImage(String path) {
    wireMock.stubFor(imageAt(path));
  }

  private void stubHeldImage(String path) {
    wireMock.stubFor(held(imageAt(path)));
  }

  private static MappingBuilder imageAt(String path) {
    return get(urlPathEqualTo(path))
        .willReturn(
            aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "image/jpeg")
                .withBody(createTestImage(600, 900)));
  }

  // The HTTP client retries a 429 five times, so the first attempt ends with the sixth answer. Only
  // that answer asks the artwork steps to wait: the client waits for the others' Retry-After.
  private void stubTooManyRequestsThenImage(RateLimitedImage image) {
    var path = image.path();
    var state = STARTED;
    for (var answer = 1; answer <= image.tooManyRequests(); answer++) {
      var next = "answer-" + answer;
      var wait = answer == image.tooManyRequests() ? image.lastWait() : Duration.ZERO;
      wireMock.stubFor(
          get(urlPathEqualTo(path))
              .inScenario("rate limited " + path)
              .whenScenarioStateIs(state)
              .willReturn(
                  aResponse()
                      .withStatus(429)
                      .withHeader("Retry-After", String.valueOf(wait.toSeconds())))
              .willSetStateTo(next));
      state = next;
    }

    wireMock.stubFor(
        get(urlPathEqualTo(path))
            .inScenario("rate limited " + path)
            .whenScenarioStateIs(state)
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "image/jpeg")
                    .withBody(createTestImage(600, 900))));
  }

  @Builder
  private record RateLimitedImage(String path, int tooManyRequests, Duration lastWait) {}
}
