package com.streamarr.server.repositories.media;

import static com.streamarr.server.jooq.generated.tables.MediaFile.MEDIA_FILE;
import static com.streamarr.server.jooq.generated.tables.MediaFileContainerInfo.MEDIA_FILE_CONTAINER_INFO;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtraction.SUBTITLE_EXTRACTION;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtractionFont.SUBTITLE_EXTRACTION_FONT;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtractionLostLines.SUBTITLE_EXTRACTION_LOST_LINES;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtractionTrack.SUBTITLE_EXTRACTION_TRACK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframesUnavailableReason;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.subtitle.LostLineReason;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.domain.task.ProbeInputs;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.SubtitleExtractionFixture;
import com.streamarr.server.jooq.generated.tables.records.SubtitleExtractionFontRecord;
import com.streamarr.server.jooq.generated.tables.records.SubtitleExtractionLostLinesRecord;
import com.streamarr.server.jooq.generated.tables.records.SubtitleExtractionTrackRecord;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.support.ConstraintViolations;
import com.streamarr.server.support.PostgresLockTestSupport;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.InsertSetMoreStep;
import org.jooq.Query;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Subtitle extraction repository")
class SubtitleExtractionRepositoryIT extends AbstractIntegrationTest {

  private static final SourceFileSnapshot SNAPSHOT = SubtitleExtractionFixture.SNAPSHOT;
  private static final SourceFileSnapshot CHANGED_SNAPSHOT =
      new SourceFileSnapshot(4_200_001_024L, Instant.parse("2026-12-02T08:30:00Z"));

  @Autowired private SubtitleExtractionRepository repository;
  @Autowired private MediaFileContainerInfoRepository probeRepository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private DSLContext dsl;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private DataSource dataSource;

  private final List<MediaFile> createdFiles = new ArrayList<>();

  @AfterEach
  void cleanUp() {
    mediaFileRepository.deleteAll(createdFiles);
    createdFiles.clear();
  }

  @Test
  @DisplayName("Should read back every track, lost line and font when an extraction is published")
  void shouldReadBackEveryTrackLostLineAndFontWhenAnExtractionIsPublished() {
    var file = probedMediaFile(SNAPSHOT);
    var extraction = SubtitleExtractionFixture.extractedBuilder(file.getId()).build();

    var published = repository.publish(extraction);

    assertThat(published).isTrue();
    assertThat(repository.findCurrent(file.getId(), SNAPSHOT)).contains(extraction);
  }

  @Test
  @DisplayName(
      "Should read back a caption track at version 2 when an extraction lists a video stream's"
          + " captions")
  void shouldReadBackACaptionTrackAtVersion2WhenAnExtractionListsAVideoStreamsCaptions() {
    var file = probedMediaFile(SNAPSHOT);
    var captions =
        new SubtitleTrackResult(
            SubtitleExtractionFixture.captionTrack(0, 0).languageTag(Optional.of("en")).build(),
            SubtitleTrackOutcome.Extracted.builder().cueCount(48).build());
    var extraction =
        SubtitleExtractionFixture.extractedBuilder(file.getId())
            .extractionVersion(SubtitleExtractionVersion.CAPTIONS)
            .outcome(new SubtitleExtractionOutcome.Extracted(List.of(captions), List.of()))
            .build();

    var published = repository.publish(extraction);

    assertThat(published).isTrue();
    assertThat(repository.findCurrent(file.getId(), SNAPSHOT)).contains(extraction);
  }

  @Test
  @DisplayName(
      "Should read back each PGS track at version 3 when an extraction lists a file's PGS streams")
  void shouldReadBackEachPgsTrackAtVersion3WhenAnExtractionListsAFilesPgsStreams() {
    var file = probedMediaFile(SNAPSHOT);
    var extraction = SubtitleExtractionFixture.withPgsTracksBuilder(file.getId()).build();

    var published = repository.publish(extraction);

    assertThat(published).isTrue();
    assertThat(repository.findCurrent(file.getId(), SNAPSHOT)).contains(extraction);
  }

  @Test
  @DisplayName("Should read back the failure when an extraction that failed is published")
  void shouldReadBackTheFailureWhenAnExtractionThatFailedIsPublished() {
    var file = probedMediaFile(SNAPSHOT);
    var extraction = SubtitleExtractionFixture.failedBuilder(file.getId()).build();

    var published = repository.publish(extraction);

    assertThat(published).isTrue();
    assertThat(repository.findCurrent(file.getId(), SNAPSHOT)).contains(extraction);
  }

  @Test
  @DisplayName(
      "Should read back an extraction without tracks when the media file has no text track")
  void shouldReadBackAnExtractionWithoutTracksWhenTheMediaFileHasNoTextTrack() {
    var file = probedMediaFile(SNAPSHOT);
    var extraction = SubtitleExtractionFixture.withoutTracksBuilder(file.getId()).build();

    var published = repository.publish(extraction);

    assertThat(published).isTrue();
    assertThat(repository.findCurrent(file.getId(), SNAPSHOT)).contains(extraction);
  }

  @Test
  @DisplayName(
      "Should read back only the reasons that lost lines when a track reports a count of zero")
  void shouldReadBackOnlyTheReasonsThatLostLinesWhenATrackReportsACountOfZero() {
    var file = probedMediaFile(SNAPSHOT);
    var damaged =
        new SubtitleTrackResult(
            SubtitleExtractionFixture.inFileTrack(0, 2).build(),
            SubtitleTrackOutcome.Extracted.builder()
                .cueCount(120)
                .lostLines(
                    Map.of(
                        LostLineReason.NOT_UTF8, 0L,
                        LostLineReason.ASS_DRAWING, 2L,
                        LostLineReason.OTHER, 0L))
                .build());
    var extraction =
        SubtitleExtractionFixture.extractedBuilder(file.getId())
            .outcome(new SubtitleExtractionOutcome.Extracted(List.of(damaged), List.of()))
            .build();

    var published = repository.publish(extraction);

    assertThat(published).isTrue();
    assertThat(repository.findCurrent(file.getId(), SNAPSHOT))
        .get()
        .extracting(SubtitleExtraction::outcome)
        .isEqualTo(
            new SubtitleExtractionOutcome.Extracted(
                List.of(
                    new SubtitleTrackResult(
                        damaged.track(),
                        SubtitleTrackOutcome.Extracted.builder()
                            .cueCount(120)
                            .lostLines(Map.of(LostLineReason.ASS_DRAWING, 2L))
                            .build())),
                List.of()));
  }

  @Test
  @DisplayName("Should keep only the later extraction's rows when a later attempt is published")
  void shouldKeepOnlyTheLaterExtractionsRowsWhenALaterAttemptIsPublished() {
    var file = probedMediaFile(SNAPSHOT);
    var earlier = SubtitleExtractionFixture.extractedBuilder(file.getId()).build();
    var earlierOutcome = (SubtitleExtractionOutcome.Extracted) earlier.outcome();
    var later =
        SubtitleExtractionFixture.extractedBuilder(file.getId())
            .outcome(
                new SubtitleExtractionOutcome.Extracted(
                    List.of(earlierOutcome.tracks().getFirst()), List.of()))
            .build();
    repository.publish(earlier);

    var published = repository.publish(later);

    assertThat(published).isTrue();
    assertThat(repository.findCurrent(file.getId(), SNAPSHOT)).contains(later);
  }

  @Test
  @DisplayName(
      "Should keep the extraction when a new probe of the unchanged source replaces the stored"
          + " outcome")
  void shouldKeepTheExtractionWhenANewProbeOfTheUnchangedSourceReplacesTheStoredOutcome() {
    var file = createMediaFile();
    storeProbeOutcome(probePublication(file.getId(), SNAPSHOT).probeVersion(1).build());
    var extraction = SubtitleExtractionFixture.extractedBuilder(file.getId()).build();
    repository.publish(extraction);

    storeProbeOutcome(
        probePublication(file.getId(), SNAPSHOT).probeVersion(ProbeVersion.CURRENT).build());

    assertThat(repository.findCurrent(file.getId(), SNAPSHOT)).contains(extraction);
  }

  @Test
  @DisplayName("Should read nothing when the stored extraction read another source snapshot")
  void shouldReadNothingWhenTheStoredExtractionReadAnotherSourceSnapshot() {
    var file = probedMediaFile(SNAPSHOT);
    repository.publish(SubtitleExtractionFixture.extractedBuilder(file.getId()).build());

    var current = repository.findCurrent(file.getId(), CHANGED_SNAPSHOT);

    assertThat(current).isEmpty();
  }

  @Test
  @DisplayName("Should read nothing when no extraction of the media file is stored")
  void shouldReadNothingWhenNoExtractionOfTheMediaFileIsStored() {
    var file = probedMediaFile(SNAPSHOT);

    var current = repository.findCurrent(file.getId(), SNAPSHOT);

    assertThat(current).isEmpty();
  }

  @Test
  @DisplayName(
      "Should refuse the publication when the stored probe outcome holds another source snapshot")
  void shouldRefuseThePublicationWhenTheStoredProbeOutcomeHoldsAnotherSourceSnapshot() {
    var file = probedMediaFile(CHANGED_SNAPSHOT);

    var published =
        repository.publish(SubtitleExtractionFixture.extractedBuilder(file.getId()).build());

    assertThat(published).isFalse();
    assertThat(extractionRows(file.getId())).isZero();
  }

  @Test
  @DisplayName("Should refuse the publication when no probe outcome of the media file is stored")
  void shouldRefuseThePublicationWhenNoProbeOutcomeOfTheMediaFileIsStored() {
    var file = createMediaFile();

    var published =
        repository.publish(SubtitleExtractionFixture.extractedBuilder(file.getId()).build());

    assertThat(published).isFalse();
    assertThat(extractionRows(file.getId())).isZero();
  }

  @Test
  @DisplayName("Should refuse the publication when the media file no longer exists")
  void shouldRefuseThePublicationWhenTheMediaFileNoLongerExists() {
    var removedFileId = UUID.randomUUID();

    var published =
        repository.publish(SubtitleExtractionFixture.extractedBuilder(removedFileId).build());

    assertThat(published).isFalse();
    assertThat(extractionRows(removedFileId)).isZero();
  }

  @Test
  @DisplayName(
      "Should refuse the publication when a probe request for a changed source commits while it"
          + " waits")
  void shouldRefuseThePublicationWhenAProbeRequestForAChangedSourceCommitsWhileItWaits()
      throws Exception {
    var file = probedMediaFile(SNAPSHOT);
    var extraction = SubtitleExtractionFixture.extractedBuilder(file.getId()).build();

    try (var publishers = Executors.newVirtualThreadPerTaskExecutor();
        var observer = dataSource.getConnection()) {
      var publication =
          transactionTemplate.execute(
              _ -> {
                probeRepository.trySaveProbeRequest(
                    file.getId(), new ProbeInputs(CHANGED_SNAPSHOT, ProbeVersion.CURRENT));
                var holder =
                    dsl.select(DSL.field("pg_backend_pid()", Integer.class)).fetchSingle().value1();
                var pending = publishers.submit(() -> repository.publish(extraction));
                await()
                    .atMost(Duration.ofSeconds(10))
                    .until(() -> PostgresLockTestSupport.waitersBehind(observer, holder, "%") == 1);
                return pending;
              });

      assertThat(publication.get(10, TimeUnit.SECONDS)).isFalse();
    }

    assertThat(extractionRows(file.getId())).isZero();
  }

  @Test
  @DisplayName("Should refuse an older extraction version when a newer one commits while it waits")
  void shouldRefuseAnOlderExtractionVersionWhenANewerOneCommitsWhileItWaits() throws Exception {
    var file = probedMediaFile(SNAPSHOT);
    var older = SubtitleExtractionFixture.extractedBuilder(file.getId()).build();
    var newer =
        SubtitleExtractionFixture.failedBuilder(file.getId())
            .attemptId(UUID.randomUUID())
            .extractionVersion(older.extractionVersion() + 1)
            .build();

    try (var publishers = Executors.newVirtualThreadPerTaskExecutor();
        var observer = dataSource.getConnection()) {
      var publication =
          transactionTemplate.execute(
              _ -> {
                dsl.select(MEDIA_FILE.ID)
                    .from(MEDIA_FILE)
                    .where(MEDIA_FILE.ID.eq(file.getId()))
                    .forUpdate()
                    .fetchSingle();
                var holder =
                    dsl.select(DSL.field("pg_backend_pid()", Integer.class)).fetchSingle().value1();
                var pending = publishers.submit(() -> repository.publish(older));
                await()
                    .atMost(Duration.ofSeconds(10))
                    .until(() -> PostgresLockTestSupport.waitersBehind(observer, holder, "%") == 1);
                assertThat(repository.publish(newer)).isTrue();
                return pending;
              });

      assertThat(publication.get(10, TimeUnit.SECONDS)).isFalse();
    }

    assertThat(repository.findCurrent(file.getId(), SNAPSHOT)).contains(newer);
  }

  @Test
  @DisplayName(
      "Should read one whole extraction when a replacement commits while a read in a read-committed"
          + " transaction waits")
  void
      shouldReadOneWholeExtractionWhenAReplacementCommitsWhileAReadInAReadCommittedTransactionWaits()
          throws Exception {
    var file = probedMediaFile(SNAPSHOT);
    var first = SubtitleExtractionFixture.extractedBuilder(file.getId()).build();
    var firstOutcome = (SubtitleExtractionOutcome.Extracted) first.outcome();
    repository.publish(first);
    var replacement =
        SubtitleExtractionFixture.extractedBuilder(file.getId())
            .attemptId(UUID.randomUUID())
            .outcome(
                new SubtitleExtractionOutcome.Extracted(
                    List.of(firstOutcome.tracks().getFirst()), List.of()))
            .build();
    var readCommitted = new TransactionTemplate(transactionManager);
    readCommitted.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

    try (var readers = Executors.newVirtualThreadPerTaskExecutor();
        var observer = dataSource.getConnection()) {
      var read =
          transactionTemplate.execute(
              _ -> {
                dsl.execute("LOCK TABLE subtitle_extraction_track IN ACCESS EXCLUSIVE MODE");
                var holder =
                    dsl.select(DSL.field("pg_backend_pid()", Integer.class)).fetchSingle().value1();
                var pending =
                    readers.submit(
                        () ->
                            readCommitted.execute(
                                _ -> repository.findCurrent(file.getId(), SNAPSHOT)));
                await()
                    .atMost(Duration.ofSeconds(10))
                    .until(() -> PostgresLockTestSupport.waitersBehind(observer, holder, "%") == 1);
                assertThat(repository.publish(replacement)).isTrue();
                return pending;
              });

      assertThat(read.get(10, TimeUnit.SECONDS)).contains(replacement);
    }
  }

  @Test
  @DisplayName(
      "Should make a probe publication wait for the media file until a parked extraction"
          + " publication commits")
  void shouldMakeAProbePublicationWaitForTheMediaFileUntilAParkedExtractionPublicationCommits()
      throws Exception {
    var file = probedMediaFile(SNAPSHOT);
    repository.publish(SubtitleExtractionFixture.extractedBuilder(file.getId()).build());
    var replacement = SubtitleExtractionFixture.failedBuilder(file.getId()).build();

    try (var writers = Executors.newVirtualThreadPerTaskExecutor();
        var extractionRow = PostgresLockTestSupport.lockRow(extractionRow(file.getId()))) {
      var extractionPublication = writers.submit(() -> repository.publish(replacement));
      PostgresLockTestSupport.awaitWaitersBehind(jdbc, extractionRow.backendPid(), 1);
      var probePublication =
          writers.submit(
              () ->
                  probeRepository.publish(
                      probePublication(file.getId(), CHANGED_SNAPSHOT)
                          .probeVersion(ProbeVersion.CURRENT)
                          .build()));
      PostgresLockTestSupport.awaitWaitersBehind(jdbc, extractionRow.backendPid(), 2);

      assertThat(storedProbeSnapshotSize(file.getId())).isEqualTo(SNAPSHOT.size());
      extractionRow.release();

      assertThat(extractionPublication.get(10, TimeUnit.SECONDS)).isTrue();
      assertThat(probePublication.get(10, TimeUnit.SECONDS)).isTrue();
    }

    assertThat(repository.findCurrent(file.getId(), SNAPSHOT)).contains(replacement);
    assertThat(repository.findCurrent(file.getId(), CHANGED_SNAPSHOT)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should delete the extraction with its tracks, lost lines and fonts when the media file is"
          + " deleted")
  void shouldDeleteTheExtractionWithItsTracksLostLinesAndFontsWhenTheMediaFileIsDeleted() {
    var file = probedMediaFile(SNAPSHOT);
    repository.publish(SubtitleExtractionFixture.extractedBuilder(file.getId()).build());

    mediaFileRepository.delete(file);
    createdFiles.remove(file);

    assertThat(extractionRows(file.getId())).isZero();
    assertThat(dsl.fetchCount(SUBTITLE_EXTRACTION_TRACK, trackOf(file.getId()))).isZero();
    assertThat(dsl.fetchCount(SUBTITLE_EXTRACTION_LOST_LINES, lostLinesOf(file.getId()))).isZero();
    assertThat(dsl.fetchCount(SUBTITLE_EXTRACTION_FONT, fontOf(file.getId()))).isZero();
  }

  @Test
  @DisplayName(
      "Should delete the extraction with its tracks, lost lines and fonts when its accepted attempt"
          + " is dropped")
  void shouldDeleteTheExtractionWithItsTracksLostLinesAndFontsWhenItsAcceptedAttemptIsDropped() {
    var file = probedMediaFile(SNAPSHOT);
    var extraction = SubtitleExtractionFixture.extractedBuilder(file.getId()).build();
    repository.publish(extraction);

    var dropped = repository.drop(file.getId(), extraction.attemptId());

    assertThat(dropped).isTrue();
    assertThat(extractionRows(file.getId())).isZero();
    assertThat(dsl.fetchCount(SUBTITLE_EXTRACTION_TRACK, trackOf(file.getId()))).isZero();
    assertThat(dsl.fetchCount(SUBTITLE_EXTRACTION_LOST_LINES, lostLinesOf(file.getId()))).isZero();
    assertThat(dsl.fetchCount(SUBTITLE_EXTRACTION_FONT, fontOf(file.getId()))).isZero();
  }

  @Test
  @DisplayName(
      "Should keep the stored extraction when another attempt of the media file is dropped")
  void shouldKeepTheStoredExtractionWhenAnotherAttemptOfTheMediaFileIsDropped() {
    var file = probedMediaFile(SNAPSHOT);
    var extraction = SubtitleExtractionFixture.extractedBuilder(file.getId()).build();
    repository.publish(extraction);

    var dropped = repository.drop(file.getId(), UUID.randomUUID());

    assertThat(dropped).isFalse();
    assertThat(repository.findCurrent(file.getId(), SNAPSHOT)).contains(extraction);
  }

  @Test
  @DisplayName(
      "Should read the accepted attempt of each media file when its extraction is stored, failed"
          + " ones included")
  void shouldReadTheAcceptedAttemptOfEachMediaFileWhenItsExtractionIsStored() {
    var extracted =
        SubtitleExtractionFixture.extractedBuilder(probedMediaFile(SNAPSHOT).getId()).build();
    var failed = SubtitleExtractionFixture.failedBuilder(probedMediaFile(SNAPSHOT).getId()).build();
    var unextracted = probedMediaFile(SNAPSHOT);
    assertThat(repository.publish(extracted)).isTrue();
    assertThat(repository.publish(failed)).isTrue();

    var accepted = repository.acceptedAttemptIds();

    assertThat(accepted)
        .containsEntry(extracted.mediaFileId(), extracted.attemptId())
        .containsEntry(failed.mediaFileId(), failed.attemptId())
        .doesNotContainKey(unextracted.getId());
  }

  // The drop waits for the media file, so the replacement commits before the drop reads the row.
  @Test
  @DisplayName(
      "Should keep a later attempt's extraction when it commits while a drop of the earlier attempt"
          + " waits for the media file")
  void shouldKeepALaterAttemptsExtractionWhenItCommitsWhileADropOfTheEarlierAttemptWaits()
      throws Exception {
    var file = probedMediaFile(SNAPSHOT);
    var earlier = SubtitleExtractionFixture.extractedBuilder(file.getId()).build();
    var later = SubtitleExtractionFixture.failedBuilder(file.getId()).build();
    repository.publish(earlier);

    try (var droppers = Executors.newVirtualThreadPerTaskExecutor();
        var observer = dataSource.getConnection()) {
      var drop =
          transactionTemplate.execute(
              _ -> {
                dsl.select(MEDIA_FILE.ID)
                    .from(MEDIA_FILE)
                    .where(MEDIA_FILE.ID.eq(file.getId()))
                    .forUpdate()
                    .fetchSingle();
                var holder =
                    dsl.select(DSL.field("pg_backend_pid()", Integer.class)).fetchSingle().value1();
                var pending =
                    droppers.submit(() -> repository.drop(file.getId(), earlier.attemptId()));
                await()
                    .atMost(Duration.ofSeconds(10))
                    .until(() -> PostgresLockTestSupport.waitersBehind(observer, holder, "%") == 1);
                assertThat(repository.publish(later)).isTrue();
                return pending;
              });

      assertThat(drop.get(10, TimeUnit.SECONDS)).isFalse();
    }

    assertThat(repository.findCurrent(file.getId(), SNAPSHOT)).contains(later);
  }

  @Test
  @DisplayName("Should drop nothing when the media file no longer exists")
  void shouldDropNothingWhenTheMediaFileNoLongerExists() {
    var dropped = repository.drop(UUID.randomUUID(), UUID.randomUUID());

    assertThat(dropped).isFalse();
  }

  @Test
  @DisplayName("Should store lost lines of a reason that no migration lists when a reason is new")
  void shouldStoreLostLinesOfAReasonThatNoMigrationListsWhenAReasonIsNew() {
    var file = probedMediaFile(SNAPSHOT);
    repository.publish(SubtitleExtractionFixture.extractedBuilder(file.getId()).build());

    transactionTemplate.executeWithoutResult(
        _ ->
            dsl.insertInto(SUBTITLE_EXTRACTION_LOST_LINES)
                .set(SUBTITLE_EXTRACTION_LOST_LINES.MEDIA_FILE_ID, file.getId())
                .set(
                    SUBTITLE_EXTRACTION_LOST_LINES.TRACK_NUMBER,
                    SubtitleExtractionFixture.EMPTY_WEBVTT_TRACK)
                .set(SUBTITLE_EXTRACTION_LOST_LINES.REASON, "UNBALANCED_STYLE_TAGS")
                .set(SUBTITLE_EXTRACTION_LOST_LINES.LINE_COUNT, 4L)
                .execute());

    assertThat(
            dsl.fetchCount(
                SUBTITLE_EXTRACTION_LOST_LINES,
                lostLinesOf(file.getId())
                    .and(SUBTITLE_EXTRACTION_LOST_LINES.REASON.eq("UNBALANCED_STYLE_TAGS"))))
        .isOne();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("rowsOfAFailedExtraction")
  @DisplayName("Should refuse a row when the extraction it belongs to failed as a whole")
  void shouldRefuseARowWhenTheExtractionItBelongsToFailedAsAWhole(BrokenRow broken) {
    var file = probedMediaFile(SNAPSHOT);
    repository.publish(SubtitleExtractionFixture.failedBuilder(file.getId()).build());

    assertRefused(file.getId(), broken);
  }

  @Test
  @DisplayName("Should read the stored outcome's snapshot when it locks the media file")
  void shouldReadTheStoredOutcomesSnapshotWhenItLocksTheMediaFile() {
    var file = probedMediaFile(SNAPSHOT);

    var stored = transactionTemplate.execute(_ -> repository.lockStoredSnapshot(file.getId()));

    assertThat(stored).contains(SNAPSHOT);
  }

  @Test
  @DisplayName("Should read no snapshot when the media file has no stored outcome")
  void shouldReadNoSnapshotWhenTheMediaFileHasNoStoredOutcome() {
    var file = createMediaFile();

    var stored = transactionTemplate.execute(_ -> repository.lockStoredSnapshot(file.getId()));

    assertThat(stored).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("rowsThatBreakACheck")
  @DisplayName("Should refuse a row when it breaks one of the subtitle extraction tables' checks")
  void shouldRefuseARowWhenItBreaksOneOfTheSubtitleExtractionTablesChecks(BrokenRow broken) {
    var file = probedMediaFile(SNAPSHOT);
    repository.publish(SubtitleExtractionFixture.withoutTracksBuilder(file.getId()).build());

    assertRefused(file.getId(), broken);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("lostLinesThatBreakARule")
  @DisplayName("Should refuse lost lines when they break one of the lost lines table's rules")
  void shouldRefuseLostLinesWhenTheyBreakOneOfTheLostLinesTablesRules(BrokenRow broken) {
    var file = probedMediaFile(SNAPSHOT);
    repository.publish(SubtitleExtractionFixture.extractedBuilder(file.getId()).build());

    assertRefused(file.getId(), broken);
  }

  private void assertRefused(UUID mediaFileId, BrokenRow broken) {
    assertThatThrownBy(
            () ->
                transactionTemplate.executeWithoutResult(
                    _ -> broken.write().apply(dsl, mediaFileId).execute()))
        .isInstanceOf(DataIntegrityViolationException.class)
        .extracting(ConstraintViolations::constraintName)
        .isEqualTo(broken.constraint());
  }

  private record BrokenRow(
      String description, String constraint, BiFunction<DSLContext, UUID, Query> write) {

    @Override
    public String toString() {
      return description;
    }
  }

  private static Stream<BrokenRow> rowsOfAFailedExtraction() {
    return Stream.of(
        new BrokenRow(
            "an extracted track",
            "tracks_require_extracted_extraction",
            (context, mediaFileId) ->
                extractedTrack(context, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.STREAM_INDEX, 2)),
        new BrokenRow(
            "a delivered font",
            "fonts_require_extracted_extraction",
            (context, mediaFileId) ->
                font(context, mediaFileId).set(SUBTITLE_EXTRACTION_FONT.LENGTH_BYTES, 1_024L)));
  }

  private static Stream<BrokenRow> lostLinesThatBreakARule() {
    return Stream.of(
        new BrokenRow(
            "lost lines of a track that failed",
            "lost_lines_require_extracted_track",
            (context, mediaFileId) ->
                lostLines(context, mediaFileId, SubtitleExtractionFixture.IMAGE_TRACK)
                    .set(SUBTITLE_EXTRACTION_LOST_LINES.LINE_COUNT, 4L)),
        new BrokenRow(
            "lost lines with a count of zero",
            "subtitle_extraction_lost_lines_line_count_check",
            (context, mediaFileId) ->
                lostLines(context, mediaFileId, SubtitleExtractionFixture.ASS_TRACK)
                    .set(SUBTITLE_EXTRACTION_LOST_LINES.LINE_COUNT, 0L)));
  }

  private static Stream<BrokenRow> rowsThatBreakACheck() {
    return Stream.of(
        new BrokenRow(
            "an extracted extraction that names a failure reason",
            "failed_extraction_names_its_reason",
            (context, mediaFileId) ->
                context
                    .update(SUBTITLE_EXTRACTION)
                    .set(SUBTITLE_EXTRACTION.FAILURE_REASON, "EXECUTION_FAILED")
                    .where(SUBTITLE_EXTRACTION.MEDIA_FILE_ID.eq(mediaFileId))),
        new BrokenRow(
            "a failed extraction without a failure reason",
            "failed_extraction_names_its_reason",
            (context, mediaFileId) ->
                context
                    .update(SUBTITLE_EXTRACTION)
                    .set(SUBTITLE_EXTRACTION.STATUS, "FAILED")
                    .where(SUBTITLE_EXTRACTION.MEDIA_FILE_ID.eq(mediaFileId))),
        new BrokenRow(
            "a track that names both a stream index and a subtitle file",
            "track_names_one_source",
            (context, mediaFileId) ->
                extractedTrack(context, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.STREAM_INDEX, 2)
                    .set(SUBTITLE_EXTRACTION_TRACK.SUBTITLE_FILE_URI, "file:///library/movie.srt")),
        new BrokenRow(
            "a track that names both a stream index and a video stream's captions",
            "track_names_one_source",
            (context, mediaFileId) ->
                extractedTrack(context, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.STREAM_INDEX, 2)
                    .set(SUBTITLE_EXTRACTION_TRACK.CAPTION_VIDEO_STREAM_INDEX, 0)),
        new BrokenRow(
            "a caption track of a negative video stream index",
            "subtitle_extraction_track_caption_video_stream_index_check",
            (context, mediaFileId) ->
                extractedTrack(context, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.CAPTION_VIDEO_STREAM_INDEX, -1)),
        new BrokenRow(
            "two caption tracks of one video stream",
            "subtitle_extraction_track_captions_key",
            (context, mediaFileId) ->
                extractedTrack(context, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.CAPTION_VIDEO_STREAM_INDEX, 0)
                    .newRecord()
                    .set(SUBTITLE_EXTRACTION_TRACK.MEDIA_FILE_ID, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.TRACK_NUMBER, 1)
                    .set(SUBTITLE_EXTRACTION_TRACK.RIGHT_TO_LEFT, false)
                    .set(SUBTITLE_EXTRACTION_TRACK.STATUS, "EXTRACTED")
                    .set(SUBTITLE_EXTRACTION_TRACK.CUE_COUNT, 0L)
                    .set(SUBTITLE_EXTRACTION_TRACK.CAPTION_VIDEO_STREAM_INDEX, 0)),
        new BrokenRow(
            "a track that names both a stream index and a PGS stream",
            "track_names_one_source",
            (context, mediaFileId) ->
                extractedTrack(context, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.STREAM_INDEX, 2)
                    .set(SUBTITLE_EXTRACTION_TRACK.PGS_STREAM_INDEX, 3)),
        new BrokenRow(
            "a PGS track of a negative stream index",
            "subtitle_extraction_track_pgs_stream_index_check",
            (context, mediaFileId) ->
                extractedTrack(context, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.PGS_STREAM_INDEX, -1)),
        new BrokenRow(
            "two PGS tracks of one stream",
            "subtitle_extraction_track_pgs_stream_key",
            (context, mediaFileId) ->
                extractedTrack(context, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.PGS_STREAM_INDEX, 3)
                    .newRecord()
                    .set(SUBTITLE_EXTRACTION_TRACK.MEDIA_FILE_ID, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.TRACK_NUMBER, 1)
                    .set(SUBTITLE_EXTRACTION_TRACK.RIGHT_TO_LEFT, false)
                    .set(SUBTITLE_EXTRACTION_TRACK.STATUS, "EXTRACTED")
                    .set(SUBTITLE_EXTRACTION_TRACK.CUE_COUNT, 0L)
                    .set(SUBTITLE_EXTRACTION_TRACK.PGS_STREAM_INDEX, 3)),
        new BrokenRow(
            "a SUP document of a text track",
            "original_document_matches_the_source",
            (context, mediaFileId) ->
                extractedTrack(context, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.STREAM_INDEX, 2)
                    .set(SUBTITLE_EXTRACTION_TRACK.ORIGINAL_DOCUMENT_FORMAT, "PGS")),
        new BrokenRow(
            "a SubRip document of a PGS track",
            "original_document_matches_the_source",
            (context, mediaFileId) ->
                extractedTrack(context, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.PGS_STREAM_INDEX, 3)
                    .set(SUBTITLE_EXTRACTION_TRACK.ORIGINAL_DOCUMENT_FORMAT, "SUBRIP")),
        new BrokenRow(
            "an original document of an unknown format",
            "subtitle_extraction_track_original_document_format_check",
            (context, mediaFileId) ->
                extractedTrack(context, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.STREAM_INDEX, 2)
                    .set(SUBTITLE_EXTRACTION_TRACK.ORIGINAL_DOCUMENT_FORMAT, "VOBSUB")),
        new BrokenRow(
            "a track that names no source",
            "track_names_one_source",
            SubtitleExtractionRepositoryIT::extractedTrack),
        new BrokenRow(
            "an extracted track without a cue count",
            "extracted_track_counts_its_cues",
            (context, mediaFileId) ->
                track(context, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.STREAM_INDEX, 2)
                    .set(SUBTITLE_EXTRACTION_TRACK.STATUS, "EXTRACTED")),
        new BrokenRow(
            "a failed track with a cue count",
            "extracted_track_counts_its_cues",
            (context, mediaFileId) ->
                failedTrack(context, mediaFileId).set(SUBTITLE_EXTRACTION_TRACK.CUE_COUNT, 10L)),
        new BrokenRow(
            "an extracted track that names a failure reason",
            "failed_track_names_its_reason",
            (context, mediaFileId) ->
                extractedTrack(context, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.STREAM_INDEX, 2)
                    .set(SUBTITLE_EXTRACTION_TRACK.FAILURE_REASON, "EXTRACTION_FAILED")),
        new BrokenRow(
            "a failed track without a failure reason",
            "failed_track_names_its_reason",
            (context, mediaFileId) ->
                track(context, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.STREAM_INDEX, 2)
                    .set(SUBTITLE_EXTRACTION_TRACK.STATUS, "FAILED")),
        new BrokenRow(
            "a failed track with an original document",
            "failed_track_has_no_original_document",
            (context, mediaFileId) ->
                failedTrack(context, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_TRACK.ORIGINAL_DOCUMENT_FORMAT, "ASS")),
        new BrokenRow(
            "a font with both a length and a failure",
            "font_is_delivered_or_failed",
            (context, mediaFileId) ->
                font(context, mediaFileId)
                    .set(SUBTITLE_EXTRACTION_FONT.LENGTH_BYTES, 1_024L)
                    .set(SUBTITLE_EXTRACTION_FONT.FAILURE_REASON, "UNREADABLE")),
        new BrokenRow(
            "a font with neither a length nor a failure",
            "font_is_delivered_or_failed",
            SubtitleExtractionRepositoryIT::font),
        new BrokenRow(
            "a delivered font of zero bytes",
            "subtitle_extraction_font_length_bytes_check",
            (context, mediaFileId) ->
                font(context, mediaFileId).set(SUBTITLE_EXTRACTION_FONT.LENGTH_BYTES, 0L)));
  }

  private MediaFile probedMediaFile(SourceFileSnapshot snapshot) {
    var file = createMediaFile();
    storeProbeOutcome(
        probePublication(file.getId(), snapshot).probeVersion(ProbeVersion.CURRENT).build());
    return file;
  }

  private MediaFile createMediaFile() {
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var file =
        mediaFileRepository.saveAndFlush(
            MediaFile.builder()
                .libraryId(library.getId())
                .status(MediaFileStatus.MATCHED)
                .filename("subtitles.mkv")
                .filepathUri("file:///library/" + UUID.randomUUID() + ".mkv")
                .size(SNAPSHOT.size())
                .build());
    createdFiles.add(file);
    return file;
  }

  private void storeProbeOutcome(ProbePublication publication) {
    assertThat(probeRepository.publish(publication)).isTrue();
  }

  private static ProbePublication.ProbePublicationBuilder probePublication(
      UUID mediaFileId, SourceFileSnapshot snapshot) {
    return ProbePublication.builder()
        .mediaFileId(mediaFileId)
        .snapshot(snapshot)
        .outcome(
            new ProbeOutcome.Success(
                ProbeContainer.builder().build(),
                List.of(StreamInfo.builder().index(0).codecType("video").build()),
                new KeyframeKnowledge.Unavailable(KeyframesUnavailableReason.NO_KEYFRAMES)));
  }

  private RowLockTarget extractionRow(UUID mediaFileId) {
    return RowLockTarget.builder()
        .dataSource(dataSource)
        .table("subtitle_extraction")
        .keyColumn("media_file_id")
        .rowId(mediaFileId)
        .build();
  }

  private long storedProbeSnapshotSize(UUID mediaFileId) {
    return dsl.select(MEDIA_FILE_CONTAINER_INFO.SOURCE_SIZE)
        .from(MEDIA_FILE_CONTAINER_INFO)
        .where(MEDIA_FILE_CONTAINER_INFO.MEDIA_FILE_ID.eq(mediaFileId))
        .fetchSingle()
        .value1();
  }

  private int extractionRows(UUID mediaFileId) {
    return dsl.fetchCount(SUBTITLE_EXTRACTION, SUBTITLE_EXTRACTION.MEDIA_FILE_ID.eq(mediaFileId));
  }

  private static InsertSetMoreStep<SubtitleExtractionTrackRecord> track(
      DSLContext context, UUID mediaFileId) {
    return context
        .insertInto(SUBTITLE_EXTRACTION_TRACK)
        .set(SUBTITLE_EXTRACTION_TRACK.MEDIA_FILE_ID, mediaFileId)
        .set(SUBTITLE_EXTRACTION_TRACK.TRACK_NUMBER, 0)
        .set(SUBTITLE_EXTRACTION_TRACK.RIGHT_TO_LEFT, false);
  }

  private static InsertSetMoreStep<SubtitleExtractionTrackRecord> extractedTrack(
      DSLContext context, UUID mediaFileId) {
    return track(context, mediaFileId)
        .set(SUBTITLE_EXTRACTION_TRACK.STATUS, "EXTRACTED")
        .set(SUBTITLE_EXTRACTION_TRACK.CUE_COUNT, 0L);
  }

  private static InsertSetMoreStep<SubtitleExtractionTrackRecord> failedTrack(
      DSLContext context, UUID mediaFileId) {
    return track(context, mediaFileId)
        .set(SUBTITLE_EXTRACTION_TRACK.STREAM_INDEX, 2)
        .set(SUBTITLE_EXTRACTION_TRACK.STATUS, "FAILED")
        .set(SUBTITLE_EXTRACTION_TRACK.FAILURE_REASON, "EXTRACTION_FAILED");
  }

  // OTHER is a reason that no track of the fixture lost lines to.
  private static InsertSetMoreStep<SubtitleExtractionLostLinesRecord> lostLines(
      DSLContext context, UUID mediaFileId, int trackNumber) {
    return context
        .insertInto(SUBTITLE_EXTRACTION_LOST_LINES)
        .set(SUBTITLE_EXTRACTION_LOST_LINES.MEDIA_FILE_ID, mediaFileId)
        .set(SUBTITLE_EXTRACTION_LOST_LINES.TRACK_NUMBER, trackNumber)
        .set(SUBTITLE_EXTRACTION_LOST_LINES.REASON, LostLineReason.OTHER.name());
  }

  private static InsertSetMoreStep<SubtitleExtractionFontRecord> font(
      DSLContext context, UUID mediaFileId) {
    return context
        .insertInto(SUBTITLE_EXTRACTION_FONT)
        .set(SUBTITLE_EXTRACTION_FONT.MEDIA_FILE_ID, mediaFileId)
        .set(SUBTITLE_EXTRACTION_FONT.STREAM_INDEX, 3);
  }

  private static Condition trackOf(UUID mediaFileId) {
    return SUBTITLE_EXTRACTION_TRACK.MEDIA_FILE_ID.eq(mediaFileId);
  }

  private static Condition lostLinesOf(UUID mediaFileId) {
    return SUBTITLE_EXTRACTION_LOST_LINES.MEDIA_FILE_ID.eq(mediaFileId);
  }

  private static Condition fontOf(UUID mediaFileId) {
    return SUBTITLE_EXTRACTION_FONT.MEDIA_FILE_ID.eq(mediaFileId);
  }
}
