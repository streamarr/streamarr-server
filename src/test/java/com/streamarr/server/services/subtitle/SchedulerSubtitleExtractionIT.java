package com.streamarr.server.services.subtitle;

import static com.streamarr.server.fixtures.SubtitleAttemptFixture.reportingEveryTrackExtracted;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.probedWith;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.subtitleStream;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtractionTaskRequest.SUBTITLE_EXTRACTION_TASK_REQUEST;
import static com.streamarr.server.support.ExecutionThreads.SYSTEM_WORK;
import static com.streamarr.server.support.PostgresLockTestSupport.awaitBlockedBackendPid;
import static com.streamarr.server.support.PostgresLockTestSupport.backendPid;
import static com.streamarr.server.support.PostgresLockTestSupport.waitersBehind;
import static com.streamarr.server.support.StoppedInstanceExecution.FEWER_THAN_FOUR_MISSED_HEARTBEATS;
import static com.streamarr.server.support.StoppedInstanceExecution.MORE_THAN_FOUR_MISSED_HEARTBEATS;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.config.ProbeCapacityJdbcCustomization;
import com.streamarr.server.config.ProbeSchedulingConfiguration;
import com.streamarr.server.config.SchedulerOverridesFactory;
import com.streamarr.server.config.SubtitleExtractionScheduler;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileContainerInfo;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionScheduledTasks;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSubtitleExtractor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.properties.SubtitleExtractionProperties;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import com.streamarr.server.services.audit.SystemWork;
import com.streamarr.server.services.events.subtitle.ProbeOutcomeStoredEvent;
import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.probe.PersistedProbeReader;
import com.streamarr.server.services.probe.PlaybackProbeClaims;
import com.streamarr.server.services.streaming.ProbeCapacity;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.ExecutionThreads;
import com.streamarr.server.support.HeldDatabaseRead;
import com.streamarr.server.support.ScheduledExecutionRow;
import com.streamarr.server.support.StoppedInstanceExecution;
import com.streamarr.server.support.UnstartedSchedulerConfiguration;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.search.Search;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.jooq.Record1;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Subtitle extraction scheduling")
class SchedulerSubtitleExtractionIT extends AbstractIntegrationTest {

  private static final Duration COMPLETION_WAIT = Duration.ofSeconds(30);
  // The stop interrupts a running extraction after this wait.
  private static final Duration SHUTDOWN_WAIT = Duration.ofMillis(200);
  private static final String CUE = "1\n00:00:01,000 --> 00:00:02,000\nA line\n";

  @Autowired private SchedulerOverridesFactory overridesFactory;
  @Autowired private DataSource dataSource;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private Environment environment;
  @Autowired private DSLContext dsl;
  @Autowired private ProbeSchedulingProperties probeScheduling;
  @Autowired private SubtitleExtractionExecution execution;
  @Autowired private PlaybackProbeClaims playbackProbeClaims;
  @Autowired private SubtitleExtractionRepository extractions;
  @Autowired private MediaFileContainerInfoRepository outcomes;
  @Autowired private MediaFileRepository mediaFiles;
  @Autowired private LibraryRepository libraries;
  @Autowired private ApplicationEventPublisher events;
  @Autowired private SubtitleExtractionQueue queue;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private SubtitleDocumentStore documents;
  @Autowired private PersistedProbeReader probes;
  @Autowired private JdbcTemplate jdbcTemplate;

  @TempDir private Path folder;

  private final FakeSubtitleExtractor extractor = new FakeSubtitleExtractor();
  private final BlockingQueue<ExecutionComplete> completions = new LinkedBlockingQueue<>();
  private final ExecutionThreads extractionThreads = new ExecutionThreads();
  private final List<MediaFile> createdFiles = new ArrayList<>();
  private final List<UUID> createdLibraries = new ArrayList<>();
  private SubtitleExtractionScheduler scheduler;

  @BeforeEach
  void clearScheduledExtractions() {
    dsl.deleteFrom(DSL.table(SubtitleExtractionScheduledTasks.TABLE_NAME)).execute();
  }

  @AfterEach
  void stopSchedulerAndRemoveFiles() {
    if (scheduler != null) {
      scheduler.stop();
    }

    dsl.deleteFrom(DSL.table(SubtitleExtractionScheduledTasks.TABLE_NAME)).execute();
    mediaFiles.deleteAll(createdFiles);
    libraries.deleteAllById(createdLibraries);
  }

  @Test
  @DisplayName("Should store the reported extraction when a requested extraction runs")
  void shouldStoreTheReportedExtractionWhenARequestedExtractionRuns() throws Exception {
    var file = probedFile();
    extractor.answerWith(attempt -> Optional.of(reportingEveryTrackExtracted(attempt)));
    scheduler = newScheduler(Clock.systemUTC());
    scheduler.request(file, SubtitleExtractionPriority.PROBED);

    scheduler.start();

    assertThat(completions.poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(extractions.findCurrent(file.mediaFileId(), file.snapshot()))
        .hasValueSatisfying(stored ->
            assertThat(stored.outcome()).isInstanceOf(SubtitleExtractionOutcome.Extracted.class));
    assertThat(scheduledExtractions()).isZero();
  }

  @Test
  @DisplayName(
      "Should queue the extraction at the probed priority when the probe publication that stored"
          + " its outcome commits")
  void shouldQueueTheExtractionAtTheProbedPriorityWhenTheProbePublicationCommits()
      throws Exception {
    var file = probedFile();

    announceProbeOutcome(file);

    assertThat(awaitScheduledPriorityOf(file)).isEqualTo(SubtitleExtractionPriority.PROBED.value());
  }

  @Test
  @DisplayName(
      "Should queue no extraction when the probe publication that stored the outcome rolls back")
  void shouldQueueNoExtractionWhenTheProbePublicationThatStoredTheOutcomeRollsBack()
      throws Exception {
    var rolledBack = probedFile();
    var committed = probedFile();
    var requestsBefore = probeRequestsCounted();

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(publication -> {
          events.publishEvent(
              new ProbeOutcomeStoredEvent(rolledBack.mediaFileId(), rolledBack.filepathUri()));
          publication.setRollbackOnly();
        });
    announceProbeOutcome(committed);
    awaitScheduledPriorityOf(committed);
    awaitProbeRequestsCounted(requestsBefore + 1);

    assertThat(scheduledPriorityOf(rolledBack)).isEmpty();
    assertThat(probeRequestsCounted()).isEqualTo(requestsBefore + 1);
  }

  @Test
  @DisplayName(
      "Should commit the probe publication and queue one extraction when another request schedules"
          + " the extraction first and commits while the probe's request waits")
  void
      shouldCommitTheProbePublicationAndQueueOneExtractionWhenAnotherRequestSchedulesTheExtractionFirst()
          throws Exception {
    var file = probedFile();
    var reprobed = new SourceFileSnapshot(file.snapshot().size() + 1, file.snapshot().modifiedAt());
    var requestsBefore = probeRequestsCounted();
    var requestedBefore = probeRequestsCounted("requested");
    try (var backfill = dataSource.getConnection();
        var observer = dataSource.getConnection()) {
      backfill.setAutoCommit(false);
      scheduleWithoutCommit(backfill, file);

      assertThat(
              CompletableFuture.runAsync(
                  () -> publishProbeOutcome(file, reprobed), Thread.ofVirtual()::start))
          .succeedsWithin(COMPLETION_WAIT);
      awaitBlockedBackendPid(observer, backendPid(backfill), "transactionid");
      backfill.commit();
    }

    awaitProbeRequestsCounted(requestsBefore + 1);
    assertThat(probeRequestsCounted("requested")).isEqualTo(requestedBefore + 1);
    assertThat(outcomes.findByMediaFileId(file.mediaFileId()))
        .map(MediaFileContainerInfo::getSnapshot)
        .contains(reprobed);
    assertThat(scheduledExtractions()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should keep one scheduled extraction when a media file is requested twice")
  void shouldKeepOneScheduledExtractionWhenAMediaFileIsRequestedTwice() throws Exception {
    var file = probedFile();
    scheduler = newScheduler(Clock.systemUTC());

    scheduler.request(file, SubtitleExtractionPriority.BACKFILL);
    scheduler.request(file, SubtitleExtractionPriority.STREAM_SESSION);

    assertThat(scheduledExtractions()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should store the failure and take no further attempt when three attempts fail")
  void shouldStoreTheFailureAndTakeNoFurtherAttemptWhenThreeAttemptsFail() throws Exception {
    var file = probedFile();
    scheduler = newScheduler(Clock.systemUTC());
    scheduler.request(file, SubtitleExtractionPriority.PROBED);

    scheduler.start();
    awaitFailedAttempts(3);

    assertThat(extractor.attempts()).hasSize(3);
    assertThat(storedOutcome(file))
        .contains(
            new SubtitleExtractionOutcome.Failed(
                SubtitleExtractionFailureReason.ENDED_WITHOUT_REPORT));
    assertThat(scheduledExtractions()).isZero();
  }

  @Test
  @DisplayName(
      "Should store the pending extraction with its failed attempts until the extraction ends")
  void shouldStoreThePendingExtractionWithItsFailedAttemptsUntilTheExtractionEnds()
      throws Exception {
    var file = probedFile();
    scheduler = newScheduler(Clock.systemUTC());
    scheduler.request(file, SubtitleExtractionPriority.PROBED);
    var requested = failedAttemptsOf(file);

    scheduler.start();
    var counted = new ArrayList<Optional<Integer>>();
    for (var attempt = 1; attempt <= 3; attempt++) {
      assertThat(completions.poll(30, TimeUnit.SECONDS)).isNotNull();
      counted.add(failedAttemptsOf(file));
      if (attempt < 3) {
        retryPendingExtractionsNow();
      }
    }

    assertThat(requested).contains(0);
    assertThat(counted).containsExactly(Optional.of(1), Optional.of(2), Optional.empty());
  }

  @Test
  @DisplayName(
      "Should give new inputs three attempts of their own when the inputs change after two failed"
          + " attempts")
  void shouldGiveNewInputsThreeAttemptsOfTheirOwnWhenTheInputsChangeAfterTwoFailedAttempts()
      throws Exception {
    var file = probedFile();
    scheduler = newScheduler(Clock.systemUTC());
    scheduler.request(file, SubtitleExtractionPriority.PROBED);
    scheduler.start();
    awaitFailedAttempts(2);

    relabelTheStreamFrench(file);
    retryPendingExtractionsNow();
    awaitFailedAttempts(3);

    assertThat(extractor.attempts()).hasSize(5);
    assertThat(extractions.findCurrent(file.mediaFileId(), file.snapshot()))
        .map(SubtitleExtraction::inputsDigest)
        .contains(extractor.attempts().getLast().inputs().digest());
    assertThat(scheduledExtractions()).isZero();
  }

  @Test
  @DisplayName("Should keep the extraction pending for the busy retry delay when no worker is free")
  void shouldKeepTheExtractionPendingForTheBusyRetryDelayWhenNoWorkerIsFree() throws Exception {
    var file = probedFile();
    extractor.freeCapacity(false);
    // A frozen clock makes the delay that the completion adds exact.
    var frozen =
        new MutableClock(
            new AtomicReference<>(Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(1)));
    scheduler = newScheduler(frozen);
    scheduler.request(file, SubtitleExtractionPriority.PROBED);

    scheduler.start();
    var deferred = completions.poll(30, TimeUnit.SECONDS);

    assertThat(deferred).isNotNull();
    assertThat(deferred.getResult()).isEqualTo(ExecutionComplete.Result.OK);
    assertThat(pendingExecutionTime())
        .isEqualTo(deferred.getTimeDone().plus(probeScheduling.busyWorkerRetryDelay()));
    assertThat(extractor.attempts()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should leave the extraction unclaimed until an extraction unit frees when no unit is free")
  void shouldLeaveTheExtractionUnclaimedUntilAnExtractionUnitFreesWhenNoUnitIsFree()
      throws Exception {
    var file = probedFile();
    extractor.answerWith(attempt -> Optional.of(reportingEveryTrackExtracted(attempt)));
    var freeUnits = new AtomicInteger();
    var capacityReads = new Semaphore(0);
    scheduler =
        schedulerBuilder(Clock.systemUTC())
            .overridesFactory(
                overridesFactoryWith(() -> {
                  capacityReads.release();
                  return SubtitleExtractionCapacity.builder().freeUnits(freeUnits.get()).build();
                }))
            .eventPublisher(_ -> {})
            .build();
    scheduler.request(file, SubtitleExtractionPriority.PROBED);
    scheduler.start();
    // Each claim reads the capacity first, so the second read follows a whole claim.
    assertThat(capacityReads.tryAcquire(2, 30, TimeUnit.SECONDS)).isTrue();
    var waitingWithoutAFreeUnit = waitingExtractions();

    freeUnits.set(1);

    awaitCompletions(1);
    assertThat(waitingWithoutAFreeUnit).isOne();
    assertThat(extractor.attempts()).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should run each extraction on a virtual thread as the System actor when the scheduler"
          + " starts again after a stop")
  void shouldRunEachExtractionOnAVirtualThreadAsTheSystemActorWhenTheSchedulerStartsAgain()
      throws Exception {
    var first = probedFile();
    var second = probedFile();
    extractor.answerWith(attempt -> Optional.of(reportingEveryTrackExtracted(attempt)));
    scheduler = newScheduler(Clock.systemUTC());
    scheduler.request(first, SubtitleExtractionPriority.PROBED);
    scheduler.start();
    awaitCompletions(1);
    scheduler.stop();
    scheduler.request(second, SubtitleExtractionPriority.PROBED);

    scheduler.start();

    awaitCompletions(1);
    assertThat(extractionThreads.started()).containsExactly(SYSTEM_WORK, SYSTEM_WORK);
  }

  @Test
  @DisplayName(
      "Should release the extraction without a failure when the scheduler shuts down while the"
          + " extraction's first read waits for the database")
  void shouldReleaseTheExtractionWithoutAFailureWhenTheSchedulerShutsDownWhileItsFirstReadWaits()
      throws Exception {
    var file = probedFile();
    var held = new HeldDatabaseRead();
    var properties = UnstartedSchedulerConfiguration.schedulerProperties(environment);
    properties.setShutdownMaxWait(SHUTDOWN_WAIT);
    scheduler =
        schedulerBuilder(Clock.systemUTC())
            .schedulerProperties(properties)
            .execution(
                execution.toBuilder()
                    .extractor(extractor)
                    .inputs(inputsWhoseFirstReadIsHeld(held))
                    .build())
            .eventPublisher(_ -> {})
            .build();
    scheduler.request(file, SubtitleExtractionPriority.PROBED);
    scheduler.start();
    try {
      held.awaitHeld(COMPLETION_WAIT);
    } finally {
      BoundedTask.runWithin(COMPLETION_WAIT, scheduler::stop);
    }

    ScheduledExecutionRow.onlyRowOf(jdbcTemplate, SubtitleExtractionScheduledTasks.TABLE_NAME)
        .assertClaimableWithoutAFailureAt(Instant.now());
  }

  @Test
  @DisplayName("Should count no failed attempt when no worker was free for an extraction")
  void shouldCountNoFailedAttemptWhenNoWorkerWasFreeForAnExtraction() throws Exception {
    var file = probedFile();
    extractor.freeCapacity(false);
    scheduler = newScheduler(Clock.systemUTC());
    scheduler.request(file, SubtitleExtractionPriority.PROBED);
    scheduler.start();
    assertThat(completions.poll(30, TimeUnit.SECONDS)).isNotNull();

    extractor.freeCapacity(true);
    retryPendingExtractionsNow();
    awaitFailedAttempts(3);

    assertThat(extractor.attempts()).hasSize(3);
    assertThat(storedOutcome(file)).isPresent();
  }

  @Test
  @DisplayName(
      "Should remove the extraction without an attempt when the media file has no stored outcome")
  void shouldRemoveTheExtractionWithoutAnAttemptWhenTheMediaFileHasNoStoredOutcome()
      throws Exception {
    var unprobed = probedFile().toBuilder().mediaFileId(UUID.randomUUID()).build();
    scheduler = newScheduler(Clock.systemUTC());
    scheduler.request(unprobed, SubtitleExtractionPriority.PROBED);

    scheduler.start();

    assertThat(completions.poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(extractor.attempts()).isEmpty();
    assertThat(scheduledExtractions()).isZero();
  }

  @Test
  @DisplayName("Should keep the count of failed attempts when the scheduler restarts")
  void shouldKeepTheCountOfFailedAttemptsWhenTheSchedulerRestarts() throws Exception {
    var file = probedFile();
    scheduler = newScheduler(Clock.systemUTC());
    scheduler.request(file, SubtitleExtractionPriority.PROBED);
    scheduler.start();
    awaitFailedAttempts(2);
    scheduler.stop();

    scheduler = newScheduler(Clock.systemUTC());
    scheduler.start();
    retryPendingExtractionsNow();
    awaitFailedAttempts(1);

    assertThat(extractor.attempts()).hasSize(3);
    assertThat(storedOutcome(file)).isPresent();
    assertThat(scheduledExtractions()).isZero();
  }

  @Test
  @DisplayName(
      "Should extract again only the extraction whose server instance missed four heartbeats when"
          + " another instance starts")
  void shouldExtractAgainOnlyTheExtractionWhoseServerInstanceMissedFourHeartbeatsWhenAnotherStarts()
      throws Exception {
    var stopped = probedFile();
    var recent = probedFile();
    extractor.answerWith(attempt -> Optional.of(reportingEveryTrackExtracted(attempt)));
    scheduler = newScheduler(Clock.systemUTC());
    scheduler.request(stopped, SubtitleExtractionPriority.PROBED);
    scheduler.request(recent, SubtitleExtractionPriority.PROBED);
    leftPicked(stopped, MORE_THAN_FOUR_MISSED_HEARTBEATS).leave(jdbcTemplate);
    var stillHeartbeating = leftPicked(recent, FEWER_THAN_FOUR_MISSED_HEARTBEATS);
    stillHeartbeating.leave(jdbcTemplate);

    scheduler.start();

    assertThat(completions.poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(storedOutcome(stopped))
        .hasValueSatisfying(
            outcome -> assertThat(outcome).isInstanceOf(SubtitleExtractionOutcome.Extracted.class));
    assertThat(storedOutcome(recent)).isEmpty();
    assertThat(stillHeartbeating.stillPicked(jdbcTemplate)).isTrue();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("uncountedAttemptEnds")
  @DisplayName(
      "Should count no failed attempt when an attempt is stopped or ends with an I/O error")
  void shouldCountNoFailedAttemptWhenAnAttemptIsStoppedOrEndsWithAnIoError(
      Function<SubtitleExtractionAttempt, Optional<SubtitleExtractionAttemptEnd>> firstEnd)
      throws Exception {
    var file = probedFile();
    extractor.answerWith(attempt ->
        extractor.attempts().size() == 1
            ? firstEnd.apply(attempt)
            : Optional.of(new SubtitleExtractionAttemptEnd.EndedWithoutReport()));
    scheduler = newScheduler(Clock.systemUTC());
    scheduler.request(file, SubtitleExtractionPriority.PROBED);

    scheduler.start();
    awaitFailedAttempts(4);

    assertThat(extractor.attempts()).hasSize(4);
    assertThat(storedOutcome(file))
        .contains(
            new SubtitleExtractionOutcome.Failed(
                SubtitleExtractionFailureReason.ENDED_WITHOUT_REPORT));
  }

  private static Stream<Arguments> uncountedAttemptEnds() {
    Function<SubtitleExtractionAttempt, Optional<SubtitleExtractionAttemptEnd>> stopped =
        _ -> Optional.empty();
    Function<SubtitleExtractionAttempt, Optional<SubtitleExtractionAttemptEnd>> ioError =
        _ -> {
          throw new UncheckedIOException(new IOException("The source share dropped"));
        };
    return Stream.of(
        arguments(named("a cancelled or shut down attempt", stopped)),
        arguments(named("an I/O error", ioError)));
  }

  @Test
  @DisplayName(
      "Should extract the new source snapshot when the stored outcome changes during an attempt")
  void shouldExtractTheNewSourceSnapshotWhenTheStoredOutcomeChangesDuringAnAttempt()
      throws Exception {
    var file = probedFile();
    var changed = new AtomicReference<SourceFileSnapshot>();
    extractor.answerWith(attempt -> {
      if (extractor.attempts().size() == 1) {
        changed.set(reprobeChangedSource(file));
      }

      return Optional.of(reportingEveryTrackExtracted(attempt));
    });
    scheduler = newScheduler(Clock.systemUTC());
    scheduler.request(file, SubtitleExtractionPriority.PROBED);

    scheduler.start();

    awaitCompletions(2);
    assertThat(extractions.findCurrent(file.mediaFileId(), changed.get())).isPresent();
    assertThat(extractor.attempts()).hasSize(2);
    assertThat(extractor.attempts().getLast().inputs().snapshot()).isEqualTo(changed.get());
    assertThat(extractions.findCurrent(file.mediaFileId(), file.snapshot())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should extract the new inputs at once when the stored outcome's streams change during an"
          + " attempt")
  void shouldExtractTheNewInputsAtOnceWhenTheStoredOutcomesStreamsChangeDuringAnAttempt()
      throws Exception {
    var file = probedFile();
    var secondAttemptStart = new AtomicReference<Instant>();
    extractor.answerWith(attempt -> {
      if (extractor.attempts().size() == 1) {
        relabelTheStreamFrench(file);
      } else {
        secondAttemptStart.set(Instant.now());
      }

      return Optional.of(reportingEveryTrackExtracted(attempt));
    });
    scheduler = newScheduler(Clock.systemUTC());
    scheduler.request(file, SubtitleExtractionPriority.PROBED);

    scheduler.start();
    var changed = completions.poll(30, TimeUnit.SECONDS);

    assertThat(changed).isNotNull();
    awaitCompletions(1);
    var newInputs = extractor.attempts().getLast().inputs();
    assertThat(newInputs).isNotEqualTo(extractor.attempts().getFirst().inputs());
    assertThat(extractions.findCurrent(file.mediaFileId(), file.snapshot()))
        .map(SubtitleExtraction::inputsDigest)
        .contains(newInputs.digest());
    // A busy worker's delay and a failure's backoff are both longer.
    assertThat(secondAttemptStart.get())
        .isBefore(changed.getTimeDone().plus(probeScheduling.busyWorkerRetryDelay()));
  }

  @Test
  @DisplayName(
      "Should remove the extraction without an attempt when the stored extraction read the same"
          + " inputs")
  void shouldRemoveTheExtractionWithoutAnAttemptWhenTheStoredExtractionReadTheSameInputs()
      throws Exception {
    var file = probedFile();
    var stored = storedExtractionOf(file);
    scheduler = newScheduler(Clock.systemUTC());
    scheduler.request(file, SubtitleExtractionPriority.STREAM_SESSION);

    scheduler.start();

    assertThat(completions.poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(extractor.attempts()).hasSize(1);
    assertThat(extractions.findCurrent(file.mediaFileId(), file.snapshot()))
        .map(SubtitleExtraction::attemptId)
        .contains(stored.attemptId());
    assertThat(scheduledExtractions()).isZero();
  }

  // A stream session's request drops a stored extraction whose files are missing, then finds the
  // execution that read the extraction still scheduled, so that execution must run again.
  @Test
  @DisplayName(
      "Should take a new attempt when the stored extraction is dropped while the execution that"
          + " found it waits for the media file")
  void shouldTakeANewAttemptWhenTheStoredExtractionIsDroppedWhileTheExecutionThatFoundItWaits()
      throws Exception {
    var file = probedFile();
    var stored = storedExtractionOf(file);
    scheduler = newScheduler(Clock.systemUTC());
    scheduler.start();

    try (var requests = Executors.newVirtualThreadPerTaskExecutor();
        var observer = dataSource.getConnection()) {
      new TransactionTemplate(transactionManager)
          .executeWithoutResult(_ -> {
            assertThat(extractions.lockStoredSnapshot(file.mediaFileId()))
                .contains(file.snapshot());
            var holder =
                dsl.select(DSL.field("pg_backend_pid()", Integer.class)).fetchSingle().value1();
            assertThat(
                    requests.submit(
                        () -> scheduler.request(file, SubtitleExtractionPriority.STREAM_SESSION)))
                .succeedsWithin(COMPLETION_WAIT);
            await()
                .atMost(COMPLETION_WAIT)
                .until(() -> waitersBehind(observer, holder, "%media_file%") == 1);
            assertThat(extractions.drop(file.mediaFileId(), stored.attemptId())).isTrue();
          });
    }

    awaitCompletions(2);
    assertThat(extractor.attempts()).hasSize(2);
    assertThat(extractions.findCurrent(file.mediaFileId(), file.snapshot()))
        .map(SubtitleExtraction::attemptId)
        .contains(extractor.attempts().getLast().attemptId());
    assertThat(scheduledExtractions()).isZero();
  }

  @Test
  @DisplayName("Should run the extraction of higher priority first when one thread runs them")
  void shouldRunTheExtractionOfHigherPriorityFirstWhenOneThreadRunsThem() throws Exception {
    var backfilled = probedFile();
    var played = probedFile();
    extractor.answerWith(attempt -> Optional.of(reportingEveryTrackExtracted(attempt)));
    scheduler = newScheduler(Clock.systemUTC());
    scheduler.request(backfilled, SubtitleExtractionPriority.BACKFILL);
    scheduler.request(played, SubtitleExtractionPriority.STREAM_SESSION);

    scheduler.start();

    awaitCompletions(2);
    assertThat(extractor.attempts())
        .extracting(SubtitleExtractionAttempt::mediaFileId)
        .containsExactly(played.mediaFileId(), backfilled.mediaFileId());
  }

  // The execution parks at its publication, after its last read of the folder. The watcher's
  // request for the deleted subtitle file then finds the execution's row and schedules nothing.
  @Test
  @DisplayName(
      "Should extract again when a subtitle file is deleted after the execution's last read of the"
          + " folder and its request comes before the execution is removed")
  void shouldExtractAgainWhenASubtitleFileIsDeletedAfterTheExecutionsLastReadOfTheFolder()
      throws Exception {
    var file = probedFile();
    var subtitleFile = Files.writeString(subtitleFileBeside(file), CUE);
    extractor.answerWith(this::reportingEveryTrackWithItsDocument);
    scheduler = schedulerAnnouncingRemovals();
    scheduler.start();
    var watcherRequests = requestsCounted("watcher", "requested");
    var before = completionRequestCounts();

    try (var requests = Executors.newVirtualThreadPerTaskExecutor();
        var observer = dataSource.getConnection()) {
      new TransactionTemplate(transactionManager)
          .executeWithoutResult(_ -> {
            assertThat(extractions.lockStoredSnapshot(file.mediaFileId()))
                .contains(file.snapshot());
            var holder =
                dsl.select(DSL.field("pg_backend_pid()", Integer.class)).fetchSingle().value1();
            assertThat(
                    requests.submit(
                        () -> scheduler.request(file, SubtitleExtractionPriority.PROBED)))
                .succeedsWithin(COMPLETION_WAIT);
            await()
                .atMost(COMPLETION_WAIT)
                .until(() -> waitersBehind(observer, holder, "%media_file%") == 1);
            deleteAndReport(requests, subtitleFile);
            assertThat(requestsCounted("watcher", "requested")).isEqualTo(watcherRequests + 1);
          });
    }

    awaitCompletions(2);
    awaitRequestsCounted("completion", "not_needed", before.notNeeded() + 1);
    assertThat(requestsCounted("completion", "requested")).isEqualTo(before.requested() + 1);
    assertThat(extractor.attempts().getLast().inputs().tracks())
        .extracting(SubtitleExtractionTrack::source)
        .containsExactly(new SubtitleTrackSource.InFileStream(2));
    assertThat(extractions.findCurrent(file.mediaFileId(), file.snapshot()))
        .map(SubtitleExtraction::attemptId)
        .contains(extractor.attempts().getLast().attemptId());
  }

  @Test
  @DisplayName(
      "Should schedule nothing once an extraction finishes when its inputs have not changed since")
  void shouldScheduleNothingOnceAnExtractionFinishesWhenItsInputsHaveNotChangedSince()
      throws Exception {
    var file = probedFile();
    Files.writeString(subtitleFileBeside(file), CUE);
    extractor.answerWith(this::reportingEveryTrackWithItsDocument);
    var before = completionRequestCounts();
    scheduler = schedulerAnnouncingRemovals();
    scheduler.request(file, SubtitleExtractionPriority.PROBED);

    scheduler.start();
    awaitCompletions(1);

    assertNothingRequestedSince(before);
    assertThat(extractor.attempts()).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should schedule nothing once an execution that found its inputs' extraction stored is"
          + " removed")
  void shouldScheduleNothingOnceAnExecutionThatFoundItsInputsExtractionStoredIsRemoved()
      throws Exception {
    var file = probedFile();
    extractor.answerWith(this::reportingEveryTrackWithItsDocument);
    assertThat(execution.toBuilder().extractor(extractor).build().execute(file))
        .isEqualTo(new SubtitleExtractionResult.Completed());
    var before = completionRequestCounts();
    scheduler = schedulerAnnouncingRemovals();
    scheduler.request(file, SubtitleExtractionPriority.PROBED);

    scheduler.start();
    awaitCompletions(1);

    assertNothingRequestedSince(before);
    assertThat(extractor.attempts()).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should schedule nothing once the third failed attempt is stored when its inputs have not"
          + " changed since")
  void shouldScheduleNothingOnceTheThirdFailedAttemptIsStoredWhenItsInputsHaveNotChangedSince()
      throws Exception {
    var file = probedFile();
    var before = completionRequestCounts();
    scheduler = schedulerAnnouncingRemovals();
    scheduler.request(file, SubtitleExtractionPriority.PROBED);

    scheduler.start();
    awaitFailedAttempts(3);

    assertNothingRequestedSince(before);
    assertThat(extractor.attempts()).hasSize(3);
  }

  // A request after the removal would read the same stored probe outcome and run again at once.
  @ParameterizedTest(name = "{0}")
  @MethodSource("mediaFileChanges")
  @DisplayName(
      "Should remove the extraction without announcing it when the media file no longer matches"
          + " its stored probe outcome")
  void
      shouldRemoveTheExtractionWithoutAnnouncingItWhenTheMediaFileNoLongerMatchesItsStoredProbeOutcome(
          MediaFileChange change) throws Exception {
    var file = probedFile();
    change.apply(FilepathCodec.decode(file.filepathUri()));
    var announcements = new CapturingEventPublisher();
    scheduler = schedulerBuilder(Clock.systemUTC()).eventPublisher(announcements).build();
    scheduler.request(file, SubtitleExtractionPriority.PROBED);

    scheduler.start();
    awaitCompletions(1);

    assertThat(announcements.getEventsOfType(SubtitleExtractionFinishedEvent.class)).isEmpty();
    assertThat(extractor.attempts()).isEmpty();
    assertThat(scheduledExtractions()).isZero();
  }

  private static Stream<Arguments> mediaFileChanges() {
    return Stream.of(
        arguments(named("the media file is deleted", (MediaFileChange) Files::delete)),
        arguments(
            named(
                "the media file is replaced by one of another size",
                (MediaFileChange) source -> Files.writeString(source, "other media bytes"))));
  }

  private interface MediaFileChange {
    void apply(Path source) throws IOException;
  }

  // The fake worker of the other tests writes no document, so a request after each removal would
  // drop the stored extraction and extract again.
  private SubtitleExtractionInputsReader inputsWhoseFirstReadIsHeld(HeldDatabaseRead held) {
    return new SubtitleExtractionInputsReader(probes, FileSystems.getDefault()) {
      @Override
      public Optional<SubtitleExtractionInputs> inputsOf(UUID mediaFileId, String filepathUri) {
        throw held.failureAtTheInterrupt();
      }
    };
  }

  private SubtitleExtractionScheduler newScheduler(Clock clock) {
    return schedulerBuilder(clock).eventPublisher(_ -> {}).build();
  }

  private SubtitleExtractionScheduler schedulerAnnouncingRemovals() {
    return schedulerBuilder(Clock.systemUTC()).eventPublisher(events).build();
  }

  private SubtitleExtractionScheduler.SubtitleExtractionSchedulerBuilder schedulerBuilder(
      Clock clock) {
    return SubtitleExtractionScheduler.builder()
        .schedulerProperties(UnstartedSchedulerConfiguration.schedulerProperties(environment))
        .overridesFactory(overridesFactoryWithFreeUnits())
        .dataSource(dataSource)
        .transactionManager(transactionManager)
        .execution(execution.toBuilder().extractor(extractor).build())
        .extractions(extractions)
        .probeProperties(probeScheduling)
        .properties(SubtitleExtractionProperties.builder().schedulerThreads(1).build())
        .clock(clock)
        .listeners(List.of(recordingCompletions(), extractionThreads));
  }

  private Optional<SubtitleExtractionAttemptEnd> reportingEveryTrackWithItsDocument(
      SubtitleExtractionAttempt attempt) {
    attempt.inputs().tracks().forEach(track -> writeDocument(attempt, track.trackNumber()));
    return Optional.of(reportingEveryTrackExtracted(attempt));
  }

  private void writeDocument(SubtitleExtractionAttempt attempt, int trackNumber) {
    try (var output =
        documents.create(attempt.folder(), new SubtitleAttemptFile.WebVttDocument(trackNumber))) {
      output.write("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nA line\n".getBytes(UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  // The library watcher's report is applied outside the test's transaction (ReportedFileChanges).
  private void deleteAndReport(ExecutorService reporter, Path subtitleFile) {
    try {
      Files.delete(subtitleFile);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }

    var subtitleFileUri = FilepathCodec.encode(subtitleFile);
    var report =
        reporter.submit(() ->
            SystemWork.runAsSystemActor(() -> queue.requestExtractionsBeside(subtitleFileUri)));
    assertThat(report).succeedsWithin(COMPLETION_WAIT);
  }

  private static Path subtitleFileBeside(SubtitleExtractionTaskRequest file) {
    var source = FilepathCodec.decode(file.filepathUri());
    var baseName = source.getFileName().toString().replaceFirst("\\.mkv$", "");
    return source.resolveSibling(baseName + ".en.srt");
  }

  private CompletionRequests completionRequestCounts() {
    return new CompletionRequests(
        requestsCounted("completion", "requested"), requestsCounted("completion", "not_needed"));
  }

  // The completion's request counts not_needed only once it has read the inputs again.
  private void assertNothingRequestedSince(CompletionRequests before) {
    awaitRequestsCounted("completion", "not_needed", before.notNeeded() + 1);
    assertThat(requestsCounted("completion", "requested")).isEqualTo(before.requested());
    assertThat(scheduledExtractions()).isZero();
  }

  private record CompletionRequests(double requested, double notNeeded) {}

  private void awaitRequestsCounted(String trigger, String outcome, double requests) {
    await().atMost(COMPLETION_WAIT).until(() -> requestsCounted(trigger, outcome) >= requests);
  }

  private double requestsCounted(String trigger, String outcome) {
    return meterRegistry
        .find(SubtitleExtractionQueue.REQUESTS_METRIC)
        .tag("trigger", trigger)
        .tag("outcome", outcome)
        .counters()
        .stream()
        .mapToDouble(Counter::count)
        .sum();
  }

  // The fake extractor stands in for the workers, so every claim finds a free unit.
  private SchedulerOverridesFactory overridesFactoryWithFreeUnits() {
    return overridesFactoryWith(
        () -> SubtitleExtractionCapacity.builder().freeUnits(1_000).build());
  }

  private SchedulerOverridesFactory overridesFactoryWith(
      SubtitleExtractionCapacitySource extractionCapacity) {
    return new ProbeSchedulingConfiguration()
        .schedulerOverridesFactory(
            overridesFactory.getSerializer(),
            dataSource,
            ProbeCapacityJdbcCustomization.builder()
                .capacitySource(() -> ProbeCapacity.NONE)
                .playbackProbeClaims(playbackProbeClaims)
                .extractionCapacitySource(extractionCapacity)
                .extractionSchedulerUpperLimit(1)
                .build());
  }

  private AbstractSchedulerListener recordingCompletions() {
    return new AbstractSchedulerListener() {
      @Override
      public void onExecutionComplete(ExecutionComplete executionComplete) {
        completions.add(executionComplete);
      }
    };
  }

  private void awaitFailedAttempts(int attempts) throws InterruptedException {
    for (var attempt = 1; attempt <= attempts; attempt++) {
      assertThat(completions.poll(30, TimeUnit.SECONDS)).isNotNull();
      if (attempt < attempts) {
        retryPendingExtractionsNow();
      }
    }
  }

  // The extraction an earlier run of the execution stored for the file's snapshot.
  private SubtitleExtraction storedExtractionOf(SubtitleExtractionTaskRequest file) {
    extractor.answerWith(attempt -> Optional.of(reportingEveryTrackExtracted(attempt)));
    assertThat(execution.toBuilder().extractor(extractor).build().execute(file))
        .isEqualTo(new SubtitleExtractionResult.Completed());
    return extractions.findCurrent(file.mediaFileId(), file.snapshot()).orElseThrow();
  }

  private void awaitCompletions(int count) throws InterruptedException {
    for (var completion = 1; completion <= count; completion++) {
      assertThat(completions.poll(30, TimeUnit.SECONDS)).isNotNull();
    }
  }

  // Stands in for the retry delay elapsing, once the completion has rescheduled the execution.
  private void retryPendingExtractionsNow() {
    await()
        .atMost(COMPLETION_WAIT)
        .until(() ->
            dsl.update(DSL.table(SubtitleExtractionScheduledTasks.TABLE_NAME))
                    .set(DSL.field("execution_time", Instant.class), Instant.now())
                    .where(DSL.field("picked", Boolean.class).isFalse())
                    .execute()
                == 1);
  }

  private Instant pendingExecutionTime() {
    return dsl.select(DSL.field("execution_time", Instant.class))
        .from(DSL.table(SubtitleExtractionScheduledTasks.TABLE_NAME))
        .where(DSL.field("picked", Boolean.class).isFalse())
        .fetchSingle()
        .value1();
  }

  private Optional<Integer> scheduledPriorityOf(SubtitleExtractionTaskRequest file) {
    return dsl.select(DSL.field("priority", Integer.class))
        .from(DSL.table(SubtitleExtractionScheduledTasks.TABLE_NAME))
        .where(DSL.field("task_instance", String.class).eq(file.mediaFileId().toString()))
        .fetchOptional(Record1::value1);
  }

  private Optional<Integer> failedAttemptsOf(SubtitleExtractionTaskRequest file) {
    var pending = SUBTITLE_EXTRACTION_TASK_REQUEST;
    return dsl.select(pending.FAILED_ATTEMPTS)
        .from(pending)
        .where(pending.MEDIA_FILE_ID.eq(file.mediaFileId()))
        .fetchOptional(Record1::value1);
  }

  private int scheduledExtractions() {
    return dsl.fetchCount(DSL.table(SubtitleExtractionScheduledTasks.TABLE_NAME));
  }

  private int waitingExtractions() {
    return dsl.fetchCount(
        DSL.table(SubtitleExtractionScheduledTasks.TABLE_NAME),
        DSL.field(DSL.name("picked"), Boolean.class).isFalse());
  }

  // Stands in for a backfill or stream session request whose transaction has not committed yet.
  private static void scheduleWithoutCommit(
      Connection connection, SubtitleExtractionTaskRequest file) {
    DSL.using(connection, SQLDialect.POSTGRES)
        .insertInto(DSL.table(DSL.name(SubtitleExtractionScheduledTasks.TABLE_NAME)))
        .set(
            DSL.field(DSL.name("task_name"), String.class),
            SubtitleExtractionScheduledTasks.TASK_NAME)
        .set(DSL.field(DSL.name("task_instance"), String.class), file.mediaFileId().toString())
        .set(DSL.field(DSL.name("execution_time"), Instant.class), Instant.now())
        .set(DSL.field(DSL.name("picked"), Boolean.class), false)
        .set(DSL.field(DSL.name("version"), Long.class), 1L)
        .set(
            DSL.field(DSL.name("priority"), Integer.class),
            SubtitleExtractionPriority.BACKFILL.value())
        .execute();
  }

  private void announceProbeOutcome(SubtitleExtractionTaskRequest file) {
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(_ ->
            events.publishEvent(
                new ProbeOutcomeStoredEvent(file.mediaFileId(), file.filepathUri())));
  }

  // The queue requests the extraction on its own thread in the shared context, which no test hook
  // reaches, so these two poll.
  private int awaitScheduledPriorityOf(SubtitleExtractionTaskRequest file) {
    return await()
        .atMost(COMPLETION_WAIT)
        .until(() -> scheduledPriorityOf(file), Optional::isPresent)
        .orElseThrow();
  }

  private void awaitProbeRequestsCounted(double requests) {
    await().atMost(COMPLETION_WAIT).until(() -> probeRequestsCounted() >= requests);
  }

  private double probeRequestsCounted() {
    return probeRequests().counters().stream().mapToDouble(Counter::count).sum();
  }

  private double probeRequestsCounted(String outcome) {
    return probeRequests().tag("outcome", outcome).counters().stream()
        .mapToDouble(Counter::count)
        .sum();
  }

  private Search probeRequests() {
    return meterRegistry.find(SubtitleExtractionQueue.REQUESTS_METRIC).tag("trigger", "probe");
  }

  // Stores the outcome and announces it in one transaction, as a probe publication does.
  private void publishProbeOutcome(
      SubtitleExtractionTaskRequest file, SourceFileSnapshot snapshot) {
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(_ -> {
          assertThat(
                  outcomes.publish(
                      probedWith(file.mediaFileId(), snapshot, subtitleStream(2, "subrip", "eng"))))
              .isTrue();
          events.publishEvent(new ProbeOutcomeStoredEvent(file.mediaFileId(), file.filepathUri()));
        });
  }

  private static StoppedInstanceExecution leftPicked(
      SubtitleExtractionTaskRequest file, Duration ago) {
    return StoppedInstanceExecution.builder()
        .table(SubtitleExtractionScheduledTasks.TABLE_NAME)
        .instance(
            TaskInstanceId.of(
                SubtitleExtractionScheduledTasks.TASK_NAME, file.mediaFileId().toString()))
        .lastHeartbeatAgo(ago)
        .build();
  }

  private Optional<SubtitleExtractionOutcome> storedOutcome(SubtitleExtractionTaskRequest file) {
    return extractions
        .findCurrent(file.mediaFileId(), file.snapshot())
        .map(SubtitleExtraction::outcome);
  }

  /** A media file whose source is on disk and whose stored outcome lists one SubRip stream. */
  private SubtitleExtractionTaskRequest probedFile() throws IOException {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    createdLibraries.add(library.getId());
    var source = Files.writeString(folder.resolve(UUID.randomUUID() + ".mkv"), "media bytes");
    var file =
        mediaFiles.saveAndFlush(
            MediaFile.builder()
                .libraryId(library.getId())
                .status(MediaFileStatus.MATCHED)
                .filename(source.getFileName().toString())
                .filepathUri(FilepathCodec.encode(source))
                .size(Files.size(source))
                .build());
    createdFiles.add(file);
    var snapshot = snapshotOf(source);
    assertThat(
            outcomes.publish(
                probedWith(file.getId(), snapshot, subtitleStream(2, "subrip", "eng"))))
        .isTrue();
    return SubtitleExtractionTaskRequest.builder()
        .mediaFileId(file.getId())
        .filepathUri(file.getFilepathUri())
        .snapshot(snapshot)
        .build();
  }

  private SourceFileSnapshot reprobeChangedSource(SubtitleExtractionTaskRequest file) {
    try {
      var source = FilepathCodec.decode(file.filepathUri());
      Files.writeString(source, "media bytes that changed");
      var snapshot = snapshotOf(source);
      outcomes.publish(
          probedWith(file.mediaFileId(), snapshot, subtitleStream(2, "subrip", "eng")));
      return snapshot;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void relabelTheStreamFrench(SubtitleExtractionTaskRequest file) {
    assertThat(
            outcomes.publish(
                probedWith(
                    file.mediaFileId(), file.snapshot(), subtitleStream(2, "subrip", "fre"))))
        .isTrue();
  }

  private static SourceFileSnapshot snapshotOf(Path source) throws IOException {
    return SourceFileSnapshot.of(Files.readAttributes(source, BasicFileAttributes.class));
  }
}
