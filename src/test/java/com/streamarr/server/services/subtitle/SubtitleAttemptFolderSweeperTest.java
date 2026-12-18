package com.streamarr.server.services.subtitle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.streamarr.server.config.persistence.SecurityAuditActorSource;
import com.streamarr.server.domain.audit.AuditActor;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeSubtitleExtractionRepository;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.SubtitleExtractionFixture;
import com.streamarr.server.properties.SubtitleExtractionProperties;
import com.streamarr.server.properties.SubtitleProperties;
import com.streamarr.server.services.streaming.subtitle.StreamSessionSubtitleAttempts;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import lombok.RequiredArgsConstructor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("UnitTest")
@DisplayName("Subtitle attempt folder sweep")
class SubtitleAttemptFolderSweeperTest {

  private static final Duration ATTEMPT_TIMEOUT = Duration.ofHours(6);
  private static final Duration LESS_THAN_AN_HOUR_PAST_THE_TIMEOUT =
      ATTEMPT_TIMEOUT.plus(Duration.ofMinutes(59));
  private static final Duration MORE_THAN_AN_HOUR_PAST_THE_TIMEOUT =
      ATTEMPT_TIMEOUT.plus(Duration.ofMinutes(61));
  private static final Duration LONG_AGO = Duration.ofDays(2);
  private static final long BOUND_SECONDS = 10;
  private static final String OPEN = "rwx------";
  private static final String UNWRITABLE = "r-x------";
  private static final String UNLISTABLE = "-wx------";
  private static final String UNSEARCHABLE = "r--------";

  @TempDir private Path storagePath;

  private final MutableClock clock = new MutableClock();
  private final FakeSubtitleExtractionRepository extractions =
      new FakeSubtitleExtractionRepository();
  private final FakeRuntimeStreamSessionRegistry sessions = new FakeRuntimeStreamSessionRegistry();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final FakeServerSettingsRepository serverSettings = new FakeServerSettingsRepository();
  private SubtitleDocumentStore store;
  // This database's folder under the storage path, which holds every folder that the store writes.
  private Path root;

  @BeforeEach
  void setUp() throws IOException {
    root = Files.createDirectories(storagePath.resolve(serverSettings.databaseId().toString()));
    store =
        new SubtitleDocumentStore(
            new SubtitleProperties(storagePath.toString(), Duration.ofHours(1)), serverSettings);
  }

  @Test
  @DisplayName(
      "Should delete a superseded attempt's folder at the second sweep when both sweeps find it"
          + " deletable")
  void shouldDeleteASupersededAttemptsFolderAtTheSecondSweepWhenBothSweepsFindItDeletable()
      throws IOException {
    var mediaFileId = UUID.randomUUID();
    var superseded = writtenAttempt(mediaFileId, LONG_AGO);
    var accepted = writtenAttempt(mediaFileId, LONG_AGO);
    accept(accepted);
    var sweeper = newSweeper();

    sweeper.sweep();
    var keptAtTheFirstSweep = Files.isDirectory(pathOf(superseded));
    sweeper.sweep();

    assertThat(keptAtTheFirstSweep).isTrue();
    assertThat(pathOf(superseded)).doesNotExist();
    assertThat(pathOf(accepted)).isDirectory();
  }

  @Test
  @DisplayName(
      "Should delete nothing at a restarted sweeper's first sweep when an earlier sweeper found the"
          + " folder deletable")
  void shouldDeleteNothingAtARestartedSweepersFirstSweepWhenAnEarlierSweeperFoundItDeletable()
      throws IOException {
    var unaccepted = writtenAttempt(UUID.randomUUID(), LONG_AGO);
    newSweeper().sweep();

    newSweeper().sweep();

    assertThat(pathOf(unaccepted)).isDirectory();
  }

  @Test
  @DisplayName(
      "Should keep a superseded attempt's folder until two sweeps without a reader when a stream"
          + " session that reads it registers between the sweeps")
  void shouldKeepAFolderUntilTwoSweepsWithoutAReaderWhenASessionRegistersBetweenTheSweeps()
      throws IOException {
    var mediaFileId = UUID.randomUUID();
    var superseded = writtenAttempt(mediaFileId, LONG_AGO);
    accept(writtenAttempt(mediaFileId, LONG_AGO));
    var sweeper = newSweeper();
    sweeper.sweep();
    var session = sessionReading(superseded);
    sessions.save(session);

    sweeper.sweep();
    var keptWhileTheSessionLives = Files.isDirectory(pathOf(superseded));
    sessions.removeById(session.getSessionId());
    sweeper.sweep();
    var keptAtTheFirstSweepAfterTheEnd = Files.isDirectory(pathOf(superseded));
    sweeper.sweep();

    assertThat(keptWhileTheSessionLives).isTrue();
    assertThat(keptAtTheFirstSweepAfterTheEnd).isTrue();
    assertThat(pathOf(superseded)).doesNotExist();
  }

  @Test
  @DisplayName(
      "Should delete a superseded attempt's folder at the second sweep without a reader when its"
          + " session has ended")
  void shouldDeleteASupersededAttemptsFolderAtTheSecondSweepWithoutAReaderWhenItsSessionHasEnded()
      throws IOException {
    var mediaFileId = UUID.randomUUID();
    var superseded = writtenAttempt(mediaFileId, LONG_AGO);
    accept(writtenAttempt(mediaFileId, LONG_AGO));
    var session = sessionReading(superseded);
    sessions.save(session);
    var sweeper = newSweeper();
    sweeper.sweep();
    sweeper.sweep();
    var keptWhileTheSessionLives = Files.isDirectory(pathOf(superseded));

    sessions.removeById(session.getSessionId());
    sweeper.sweep();
    var keptAtTheFirstSweepAfterTheEnd = Files.isDirectory(pathOf(superseded));
    sweeper.sweep();

    assertThat(keptWhileTheSessionLives).isTrue();
    assertThat(keptAtTheFirstSweepAfterTheEnd).isTrue();
    assertThat(pathOf(superseded)).doesNotExist();
  }

  @Test
  @DisplayName(
      "Should delete a superseded attempt's folder that only another server instance's stream"
          + " session reads when this instance sweeps twice")
  void shouldDeleteAFolderOnlyAnotherInstancesSessionReadsWhenThisInstanceSweepsTwice()
      throws IOException {
    var mediaFileId = UUID.randomUUID();
    var superseded = writtenAttempt(mediaFileId, LONG_AGO);
    var accepted = writtenAttempt(mediaFileId, LONG_AGO);
    accept(accepted);
    sessions.save(sessionReading(superseded));
    var readersInstance = newSweeper();
    var otherInstance =
        sweeperBuilder()
            .foldersInUse(new StreamSessionSubtitleAttempts(new FakeRuntimeStreamSessionRegistry()))
            .build();

    readersInstance.sweep();
    readersInstance.sweep();
    var keptByTheReadersInstance = Files.isDirectory(pathOf(superseded));
    otherInstance.sweep();
    otherInstance.sweep();

    assertThat(keptByTheReadersInstance).isTrue();
    assertThat(pathOf(superseded)).doesNotExist();
    assertThat(pathOf(accepted)).isDirectory();
  }

  @Test
  @DisplayName("Should keep the accepted attempt's folder when every sweep runs")
  void shouldKeepTheAcceptedAttemptsFolderWhenEverySweepRuns() throws IOException {
    var accepted = writtenAttempt(UUID.randomUUID(), LONG_AGO);
    accept(accepted);
    var sweeper = newSweeper();

    sweeper.sweep();
    sweeper.sweep();

    assertThat(pathOf(accepted)).isDirectory();
  }

  @Test
  @DisplayName(
      "Should delete an attempt's folder at the second sweep when its last write is more than an"
          + " hour past the attempt timeout")
  void shouldDeleteAnAttemptsFolderAtTheSecondSweepWhenItsLastWriteIsMoreThanAnHourPastTheTimeout()
      throws IOException {
    var ended = writtenAttempt(UUID.randomUUID(), MORE_THAN_AN_HOUR_PAST_THE_TIMEOUT);
    var sweeper = newSweeper();

    sweeper.sweep();
    sweeper.sweep();

    assertThat(pathOf(ended)).doesNotExist();
  }

  @Test
  @DisplayName(
      "Should keep an attempt's folder when its last write is less than an hour past the attempt"
          + " timeout")
  void shouldKeepAnAttemptsFolderWhenItsLastWriteIsLessThanAnHourPastTheAttemptTimeout()
      throws IOException {
    var running = writtenAttempt(UUID.randomUUID(), LESS_THAN_AN_HOUR_PAST_THE_TIMEOUT);
    var sweeper = newSweeper();

    sweeper.sweep();
    sweeper.sweep();

    assertThat(pathOf(running)).isDirectory();
  }

  @Test
  @DisplayName(
      "Should delete every attempt folder of a media file at the second sweep when it has no stored"
          + " extraction")
  void shouldDeleteEveryAttemptFolderOfAMediaFileAtTheSecondSweepWhenItHasNoStoredExtraction()
      throws IOException {
    var mediaFileId = UUID.randomUUID();
    var first = writtenAttempt(mediaFileId, LONG_AGO);
    var second = writtenAttempt(mediaFileId, LONG_AGO);
    var sweeper = newSweeper();

    sweeper.sweep();
    sweeper.sweep();

    assertThat(pathOf(first)).doesNotExist();
    assertThat(pathOf(second)).doesNotExist();
  }

  @Test
  @DisplayName(
      "Should keep an attempt's folder at the second sweep when only the second sweep finds it"
          + " deletable")
  void shouldKeepAnAttemptsFolderAtTheSecondSweepWhenOnlyTheSecondSweepFindsItDeletable()
      throws IOException {
    var mediaFileId = UUID.randomUUID();
    var earlier = writtenAttempt(mediaFileId, LONG_AGO);
    accept(earlier);
    var sweeper = newSweeper();
    sweeper.sweep();
    accept(writtenAttempt(mediaFileId, Duration.ZERO));

    sweeper.sweep();
    var keptAtTheSecondSweep = Files.isDirectory(pathOf(earlier));
    sweeper.sweep();

    assertThat(keptAtTheSecondSweep).isTrue();
    assertThat(pathOf(earlier)).doesNotExist();
  }

  @Test
  @DisplayName(
      "Should delete an empty media file folder when its last write is more than an hour past the"
          + " attempt timeout")
  void shouldDeleteAnEmptyMediaFileFolderWhenItsLastWriteIsMoreThanAnHourPastTheAttemptTimeout()
      throws IOException {
    var emptied = mediaFileFolderWritten(LONG_AGO);

    newSweeper().sweep();

    assertThat(emptied).doesNotExist();
  }

  @Test
  @DisplayName(
      "Should keep an empty media file folder when its last write is less than an hour past the"
          + " attempt timeout")
  void shouldKeepAnEmptyMediaFileFolderWhenItsLastWriteIsLessThanAnHourPastTheAttemptTimeout()
      throws IOException {
    var starting = mediaFileFolderWritten(LESS_THAN_AN_HOUR_PAST_THE_TIMEOUT);

    newSweeper().sweep();

    assertThat(starting).isDirectory();
  }

  @Test
  @DisplayName("Should leave a folder alone when its name is not an id")
  void shouldLeaveAFolderAloneWhenItsNameIsNotAnId() throws IOException {
    var lostAndFound = written(root.resolve("lost+found"), LONG_AGO);
    var scratch = written(root.resolve(UUID.randomUUID().toString()).resolve("scratch"), LONG_AGO);
    var upperCaseId =
        written(root.resolve(UUID.randomUUID().toString().toUpperCase(Locale.ROOT)), LONG_AGO);
    var sweeper = newSweeper();

    sweeper.sweep();
    sweeper.sweep();

    assertThat(lostAndFound).isDirectory();
    assertThat(scratch).isDirectory();
    assertThat(upperCaseId).isDirectory();
  }

  @Test
  @DisplayName(
      "Should keep a media file folder without counting a failure when it still holds an attempt's"
          + " folder")
  void shouldKeepAMediaFileFolderWithoutCountingAFailureWhenItStillHoldsAnAttemptsFolder()
      throws IOException {
    var accepted = writtenAttempt(UUID.randomUUID(), LONG_AGO);
    accept(accepted);
    var mediaFileFolder = written(pathOf(accepted).getParent(), LONG_AGO);

    newSweeper().sweep();

    assertThat(mediaFileFolder).isDirectory();
    assertThat(sweepFailures()).isZero();
  }

  @Test
  @DisplayName(
      "Should count no failure when another server instance deletes a folder between this"
          + " instance's listing and its delete")
  void shouldCountNoFailureWhenAnotherInstanceDeletesAFolderBetweenThisInstancesListingAndDelete()
      throws IOException {
    var ended = writtenAttempt(UUID.randomUUID(), LONG_AGO);
    var otherInstance = newSweeper();
    var reads = new AtomicInteger();
    var thisInstance =
        sweeperBuilder()
            .foldersInUse(
                () -> {
                  if (reads.incrementAndGet() == 2) {
                    otherInstance.sweep();
                  }

                  return Set.of();
                })
            .build();
    otherInstance.sweep();
    thisInstance.sweep();

    thisInstance.sweep();

    assertThat(pathOf(ended)).doesNotExist();
    assertThat(sweepFailures()).isZero();
    assertThat(failedSweeps()).isZero();
  }

  @Test
  @DisplayName(
      "Should delete the other folders and count the failure when it cannot delete one attempt"
          + " folder")
  void shouldDeleteTheOtherFoldersAndCountTheFailureWhenItCannotDeleteOneAttemptFolder()
      throws IOException {
    var undeletable = writtenAttempt(UUID.randomUUID(), LONG_AGO);
    var deletable = writtenAttempt(UUID.randomUUID(), LONG_AGO);
    var sweeper = newSweeper();
    sweeper.sweep();
    var lockedMediaFileFolder = withPermissions(pathOf(undeletable).getParent(), UNWRITABLE);
    try {
      assumeFalse(
          Files.isWritable(lockedMediaFileFolder), "folder permissions apply to the test user");

      assertThatNoException().isThrownBy(sweeper::sweep);

      assertThat(pathOf(undeletable)).isDirectory();
      assertThat(pathOf(deletable)).doesNotExist();
      assertThat(sweepFailures()).isEqualTo(1.0);
    } finally {
      withPermissions(lockedMediaFileFolder, OPEN);
    }
  }

  @Test
  @DisplayName(
      "Should keep an empty media file folder and count the failure when it cannot delete it")
  void shouldKeepAnEmptyMediaFileFolderAndCountTheFailureWhenItCannotDeleteIt() throws IOException {
    var emptied = mediaFileFolderWritten(LONG_AGO);
    var lockedRoot = withPermissions(root, UNWRITABLE);
    try {
      assumeFalse(Files.isWritable(lockedRoot), "folder permissions apply to the test user");

      assertThatNoException().isThrownBy(newSweeper()::sweep);

      assertThat(emptied).isDirectory();
      assertThat(sweepFailures()).isEqualTo(1.0);
    } finally {
      withPermissions(lockedRoot, OPEN);
    }
  }

  @Test
  @DisplayName("Should count one failure per sweep when it cannot list this database's folder")
  void shouldCountOneFailurePerSweepWhenItCannotListThisDatabasesFolder() throws IOException {
    writtenAttempt(UUID.randomUUID(), LONG_AGO);
    var lockedRoot = withPermissions(root, UNLISTABLE);
    try {
      assumeFalse(Files.isReadable(lockedRoot), "folder permissions apply to the test user");

      assertThatNoException().isThrownBy(newSweeper()::sweep);

      assertThat(sweepFailures()).isEqualTo(1.0);
    } finally {
      withPermissions(lockedRoot, OPEN);
    }
  }

  @Test
  @DisplayName(
      "Should neither fail, count a failure nor create the storage path when it does not exist yet")
  void shouldNeitherFailNorCountAFailureNorCreateTheStoragePathWhenItDoesNotExistYet() {
    var missing = storagePath.resolve("missing");
    store =
        new SubtitleDocumentStore(
            new SubtitleProperties(missing.toString(), Duration.ofHours(1)), serverSettings);

    assertThatNoException().isThrownBy(newSweeper()::sweep);

    assertThat(missing).doesNotExist();
    assertThat(sweepFailures()).isZero();
  }

  @Test
  @DisplayName(
      "Should delete the other folders and count each sweep's failure when it cannot list a media"
          + " file folder")
  void shouldDeleteTheOtherFoldersAndCountEachSweepsFailureWhenItCannotListAMediaFileFolder()
      throws IOException {
    var unlisted = writtenAttempt(UUID.randomUUID(), LONG_AGO);
    var deletable = writtenAttempt(UUID.randomUUID(), LONG_AGO);
    var lockedMediaFileFolder = withPermissions(pathOf(unlisted).getParent(), UNLISTABLE);
    try {
      assumeFalse(
          Files.isReadable(lockedMediaFileFolder), "folder permissions apply to the test user");
      var sweeper = newSweeper();

      sweeper.sweep();
      sweeper.sweep();

      assertThat(pathOf(deletable)).doesNotExist();
      assertThat(sweepFailures()).isEqualTo(2.0);
    } finally {
      withPermissions(lockedMediaFileFolder, OPEN);
    }

    assertThat(pathOf(unlisted)).isDirectory();
  }

  @Test
  @DisplayName(
      "Should delete the other folders and count each sweep's failure when it cannot read a media"
          + " file folder's entries")
  void shouldDeleteTheOtherFoldersAndCountEachSweepsFailureWhenItCannotReadAFoldersEntries()
      throws IOException {
    var unread = writtenAttempt(UUID.randomUUID(), LONG_AGO);
    var deletable = writtenAttempt(UUID.randomUUID(), LONG_AGO);
    var lockedMediaFileFolder = withPermissions(pathOf(unread).getParent(), UNSEARCHABLE);
    try {
      assumeFalse(
          Files.isExecutable(lockedMediaFileFolder), "folder permissions apply to the test user");
      var sweeper = newSweeper();

      sweeper.sweep();
      sweeper.sweep();

      assertThat(pathOf(deletable)).doesNotExist();
      assertThat(sweepFailures()).isEqualTo(2.0);
    } finally {
      withPermissions(lockedMediaFileFolder, OPEN);
    }

    assertThat(pathOf(unread)).isDirectory();
  }

  @Test
  @DisplayName(
      "Should leave another database's folders alone when that database shares the storage path")
  void shouldLeaveAnotherDatabasesFoldersAloneWhenThatDatabaseSharesTheStoragePath()
      throws IOException {
    var otherDatabase = new FakeServerSettingsRepository();
    var otherStore =
        new SubtitleDocumentStore(
            new SubtitleProperties(storagePath.toString(), Duration.ofHours(1)), otherDatabase);
    var accepted = new SubtitleAttemptFolder(UUID.randomUUID(), UUID.randomUUID());
    try (var document = otherStore.create(accepted, new SubtitleAttemptFile.WebVttDocument(0))) {
      document.write("WEBVTT\n".getBytes(StandardCharsets.UTF_8));
    }

    var otherDatabaseFolder = storagePath.resolve(otherDatabase.databaseId().toString());
    var acceptedFolder =
        otherDatabaseFolder
            .resolve(accepted.mediaFileId().toString())
            .resolve(accepted.attemptId().toString());
    var emptyMediaFileFolder =
        written(otherDatabaseFolder.resolve(UUID.randomUUID().toString()), LONG_AGO);
    written(acceptedFolder, LONG_AGO);
    written(acceptedFolder.getParent(), LONG_AGO);
    written(otherDatabaseFolder, LONG_AGO);
    var sweeper = newSweeper();

    sweeper.sweep();
    sweeper.sweep();

    assertThat(acceptedFolder.resolve("track-0.vtt")).isRegularFile();
    assertThat(emptyMediaFileFolder).isDirectory();
  }

  @Test
  @DisplayName("Should leave a file alone when its name is an id")
  void shouldLeaveAFileAloneWhenItsNameIsAnId() throws IOException {
    var inRoot = fileWritten(root.resolve(UUID.randomUUID().toString()));
    var inMediaFileFolder =
        fileWritten(
            root.resolve(UUID.randomUUID().toString()).resolve(UUID.randomUUID().toString()));
    var sweeper = newSweeper();

    sweeper.sweep();
    sweeper.sweep();

    assertThat(inRoot).isRegularFile();
    assertThat(inMediaFileFolder).isRegularFile();
  }

  @Test
  @DisplayName("Should keep the folders that a link points to when a media file folder is a link")
  void shouldKeepTheFoldersThatALinkPointsToWhenAMediaFileFolderIsALink(@TempDir Path elsewhere)
      throws IOException {
    var linkedAttemptFolder = written(elsewhere.resolve(UUID.randomUUID().toString()), LONG_AGO);
    var link = Files.createSymbolicLink(root.resolve(UUID.randomUUID().toString()), elsewhere);
    var sweeper = newSweeper();

    sweeper.sweep();
    sweeper.sweep();

    assertThat(linkedAttemptFolder).isDirectory();
    assertThat(link).isSymbolicLink();
  }

  @Test
  @DisplayName(
      "Should keep another database's folders and count a failure when this database's folder links"
          + " to theirs")
  void shouldKeepAnotherDatabasesFoldersAndCountAFailureWhenThisDatabasesFolderLinksToTheirs()
      throws IOException {
    var otherDatabase = storagePath.resolve(UUID.randomUUID().toString());
    var otherAttemptFolder =
        written(
            otherDatabase
                .resolve(UUID.randomUUID().toString())
                .resolve(UUID.randomUUID().toString()),
            LONG_AGO);
    Files.delete(root);
    Files.createSymbolicLink(root, otherDatabase);
    var sweeper = newSweeper();

    sweeper.sweep();
    sweeper.sweep();

    assertThat(otherAttemptFolder).isDirectory();
    assertThat(sweepFailures()).isEqualTo(2.0);
  }

  @Test
  @DisplayName(
      "Should neither sweep nor change the remembered folders when a firing comes while a sweep"
          + " still runs")
  void shouldNeitherSweepNorChangeTheRememberedFoldersWhenAFiringComesWhileASweepStillRuns()
      throws Exception {
    var mediaFileId = UUID.randomUUID();
    var superseded = writtenAttempt(mediaFileId, LONG_AGO);
    accept(writtenAttempt(mediaFileId, LONG_AGO));
    var reads = new FirstReadParked(new StreamSessionSubtitleAttempts(sessions));
    var sweeper = sweeperBuilder().foldersInUse(reads).build();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var parkedSweep = executor.submit(sweeper::sweep);
      assertThat(reads.parked.await(BOUND_SECONDS, TimeUnit.SECONDS)).isTrue();
      sweeper.sweep();
      reads.release.countDown();
      parkedSweep.get(BOUND_SECONDS, TimeUnit.SECONDS);
    }

    var keptAfterTheParkedSweep = Files.isDirectory(pathOf(superseded));
    sweeper.sweep();

    assertThat(keptAfterTheParkedSweep).isTrue();
    assertThat(pathOf(superseded)).doesNotExist();
  }

  @Test
  @DisplayName("Should sweep again when the sweep before it failed")
  void shouldSweepAgainWhenTheSweepBeforeItFailed() throws IOException {
    var mediaFileId = UUID.randomUUID();
    var superseded = writtenAttempt(mediaFileId, LONG_AGO);
    accept(writtenAttempt(mediaFileId, LONG_AGO));
    var sweeper = sweeperBuilder().foldersInUse(failingAtRead(1)).build();

    sweeper.sweep();
    sweeper.sweep();
    sweeper.sweep();

    assertThat(pathOf(superseded)).doesNotExist();
  }

  @Test
  @DisplayName("Should sweep again when a sweep ended in an error")
  void shouldSweepAgainWhenASweepEndedInAnError() throws IOException {
    var mediaFileId = UUID.randomUUID();
    var superseded = writtenAttempt(mediaFileId, LONG_AGO);
    accept(writtenAttempt(mediaFileId, LONG_AGO));
    var sweeper = sweeperBuilder().foldersInUse(erringAtFirstRead()).build();

    assertThatThrownBy(sweeper::sweep).isInstanceOf(RegistryError.class);
    sweeper.sweep();
    sweeper.sweep();

    assertThat(pathOf(superseded)).doesNotExist();
  }

  @Test
  @DisplayName(
      "Should delete nothing and keep the remembered folders when a sweep cannot read the live"
          + " stream sessions")
  void shouldDeleteNothingAndKeepTheRememberedFoldersWhenASweepCannotReadTheLiveStreamSessions()
      throws IOException {
    var mediaFileId = UUID.randomUUID();
    var superseded = writtenAttempt(mediaFileId, LONG_AGO);
    accept(writtenAttempt(mediaFileId, LONG_AGO));
    var sweeper = sweeperBuilder().foldersInUse(failingAtRead(2)).build();
    sweeper.sweep();

    sweeper.sweep();
    var keptAtTheFailedSweep = Files.isDirectory(pathOf(superseded));
    sweeper.sweep();

    assertThat(keptAtTheFailedSweep).isTrue();
    assertThat(pathOf(superseded)).doesNotExist();
  }

  @Test
  @DisplayName(
      "Should count a failed sweep under its own operation when the sweep cannot read the live"
          + " stream sessions")
  void shouldCountAFailedSweepUnderItsOwnOperationWhenTheSweepCannotReadTheLiveStreamSessions() {
    var sweeper = sweeperBuilder().foldersInUse(failingAtRead(1)).build();

    sweeper.sweep();

    assertThat(failedSweeps()).isEqualTo(1.0);
    assertThat(sweepFailures()).isZero();
  }

  @Test
  @DisplayName("Should read the live stream sessions as the System actor when the sweep runs")
  void shouldReadTheLiveStreamSessionsAsTheSystemActorWhenTheSweepRuns() {
    var actorOfTheRead = new AtomicReference<Optional<AuditActor>>(Optional.empty());
    var sweeper =
        sweeperBuilder()
            .foldersInUse(
                () -> {
                  actorOfTheRead.set(new SecurityAuditActorSource().currentActor());
                  return Set.of();
                })
            .build();

    sweeper.sweep();

    assertThat(actorOfTheRead.get()).contains(new AuditActor.System());
  }

  private SubtitleAttemptFolderSweeper newSweeper() {
    return sweeperBuilder().build();
  }

  private SubtitleAttemptFolderSweeper.SubtitleAttemptFolderSweeperBuilder sweeperBuilder() {
    return SubtitleAttemptFolderSweeper.builder()
        .store(store)
        .repository(extractions)
        .foldersInUse(new StreamSessionSubtitleAttempts(sessions))
        .extraction(SubtitleExtractionProperties.builder().timeout(ATTEMPT_TIMEOUT).build())
        .clock(clock)
        .failureMetrics(new SubtitleSweepFailureMetrics(meters));
  }

  private SubtitleAttemptFolder writtenAttempt(UUID mediaFileId, Duration age) throws IOException {
    var folder = new SubtitleAttemptFolder(mediaFileId, UUID.randomUUID());
    try (var document = store.create(folder, new SubtitleAttemptFile.WebVttDocument(0))) {
      document.write("WEBVTT\n".getBytes(StandardCharsets.UTF_8));
    }

    Files.setLastModifiedTime(pathOf(folder), FileTime.from(clock.instant().minus(age)));
    return folder;
  }

  private Path mediaFileFolderWritten(Duration age) throws IOException {
    return written(root.resolve(UUID.randomUUID().toString()), age);
  }

  private Path written(Path folder, Duration age) throws IOException {
    Files.createDirectories(folder);
    Files.setLastModifiedTime(folder, FileTime.from(clock.instant().minus(age)));
    return folder;
  }

  private void accept(SubtitleAttemptFolder folder) {
    extractions.storeProbeOutcome(folder.mediaFileId(), SubtitleExtractionFixture.SNAPSHOT);
    var extraction =
        SubtitleExtractionFixture.extractedBuilder(folder.mediaFileId())
            .attemptId(folder.attemptId())
            .build();
    assertThat(extractions.publish(extraction)).isTrue();
  }

  private static StreamSession sessionReading(SubtitleAttemptFolder folder) {
    var rendition =
        SubtitleRendition.builder()
            .trackNumber(0)
            .name(new RenditionName("English", Set.of()))
            .languageTag(Optional.of("en"))
            .build();
    return StreamSessionFixture.defaultSessionBuilder()
        .mediaFileId(folder.mediaFileId())
        .subtitles(StreamSessionSubtitles.of(folder.attemptId(), List.of(rendition)))
        .build();
  }

  private Path pathOf(SubtitleAttemptFolder folder) {
    return root.resolve(folder.mediaFileId().toString()).resolve(folder.attemptId().toString());
  }

  private Path fileWritten(Path file) throws IOException {
    Files.createDirectories(file.getParent());
    Files.writeString(file, "");
    Files.setLastModifiedTime(file, FileTime.from(clock.instant().minus(LONG_AGO)));
    return file;
  }

  private double sweepFailures() {
    return meters
        .get("streamarr.streaming.contained_failures")
        .tag("operation", "subtitle_attempt_folder_sweep")
        .counter()
        .count();
  }

  private double failedSweeps() {
    return meters
        .get("streamarr.streaming.contained_failures")
        .tag("operation", "subtitle_attempt_folder_sweep_run")
        .counter()
        .count();
  }

  // Reads no live stream session, and fails at the given read, counted from 1.
  private static SubtitleAttemptFoldersInUse failingAtRead(int failingRead) {
    var reads = new AtomicInteger();
    return () -> {
      if (reads.incrementAndGet() == failingRead) {
        throw new IllegalStateException("The stream session registry failed");
      }

      return Set.of();
    };
  }

  // Reads no live stream session, and ends the first read in an error that is not an exception.
  private static SubtitleAttemptFoldersInUse erringAtFirstRead() {
    var reads = new AtomicInteger();
    return () -> {
      if (reads.incrementAndGet() == 1) {
        throw new RegistryError();
      }

      return Set.of();
    };
  }

  private static Path withPermissions(Path folder, String permissions) throws IOException {
    return Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString(permissions));
  }

  // Parks the first sweep inside its read until the test releases it.
  @RequiredArgsConstructor
  private static final class FirstReadParked implements SubtitleAttemptFoldersInUse {

    private final SubtitleAttemptFoldersInUse reads;
    private final AtomicBoolean firstRead = new AtomicBoolean(true);
    private final CountDownLatch parked = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @Override
    public Set<SubtitleAttemptFolder> attemptFoldersInUse() {
      if (firstRead.getAndSet(false)) {
        parked.countDown();
        awaitRelease();
      }

      return reads.attemptFoldersInUse();
    }

    private void awaitRelease() {
      try {
        assertThat(release.await(BOUND_SECONDS, TimeUnit.SECONDS)).isTrue();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }
  }

  private static final class RegistryError extends Error {

    private RegistryError() {
      super("The stream session registry ended in an error");
    }
  }
}
