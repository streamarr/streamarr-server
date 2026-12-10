package com.streamarr.server.services.subtitle;

import static com.streamarr.server.fixtures.SubtitleExtractionFixture.ASS_TRACK;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.DELIVERED_FONT_STREAM;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.EMPTY_WEBVTT_TRACK;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.PGS_TRACK;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.RIGHT_TO_LEFT_SUBRIP_TRACK;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.SUBTITLE_FILE_TRACK;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.TEXT_TRACK_BESIDE_PGS;
import static com.streamarr.server.services.subtitle.SubtitleExtractionReader.FILE_CHECKS_METRIC;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeSubtitleExtractionRepository;
import com.streamarr.server.fixtures.SubtitleExtractionFixture;
import com.streamarr.server.properties.SubtitleProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Subtitle extraction reader")
class SubtitleExtractionReaderTest {

  private static final SourceFileSnapshot SNAPSHOT = SubtitleExtractionFixture.SNAPSHOT;

  // Every file that the fixture's extraction lists. Its failed track and its unreadable font have
  // none.
  private static final List<SubtitleAttemptFile> FILES_OF_THE_EXTRACTION =
      List.of(
          new SubtitleAttemptFile.WebVttDocument(ASS_TRACK),
          new SubtitleAttemptFile.OriginalDocument(ASS_TRACK, OriginalDocumentFormat.ASS),
          new SubtitleAttemptFile.WebVttDocument(RIGHT_TO_LEFT_SUBRIP_TRACK),
          new SubtitleAttemptFile.OriginalDocument(
              RIGHT_TO_LEFT_SUBRIP_TRACK, OriginalDocumentFormat.SUBRIP),
          new SubtitleAttemptFile.WebVttDocument(EMPTY_WEBVTT_TRACK),
          new SubtitleAttemptFile.WebVttDocument(SUBTITLE_FILE_TRACK),
          new SubtitleAttemptFile.OriginalDocument(
              SUBTITLE_FILE_TRACK, OriginalDocumentFormat.SUBRIP),
          new SubtitleAttemptFile.Font(DELIVERED_FONT_STREAM));

  // A PGS track has only its SUP document, and the PGS track whose document was empty has none.
  private static final List<SubtitleAttemptFile> FILES_OF_THE_PGS_EXTRACTION =
      List.of(
          new SubtitleAttemptFile.OriginalDocument(PGS_TRACK, OriginalDocumentFormat.PGS),
          new SubtitleAttemptFile.WebVttDocument(TEXT_TRACK_BESIDE_PGS),
          new SubtitleAttemptFile.OriginalDocument(
              TEXT_TRACK_BESIDE_PGS, OriginalDocumentFormat.SUBRIP));

  @TempDir private Path storagePath;

  private final UUID mediaFileId = UUID.randomUUID();
  private final FakeSubtitleExtractionRepository repository =
      new FakeSubtitleExtractionRepository();
  private final FakeServerSettingsRepository serverSettings = new FakeServerSettingsRepository();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private SubtitleDocumentStore store;
  private SubtitleExtractionReader reader;

  @BeforeEach
  void setUp() {
    store =
        new SubtitleDocumentStore(
            new SubtitleProperties(storagePath.toString(), Duration.ofHours(1)), serverSettings);
    reader = new SubtitleExtractionReader(repository, store, meters);
    repository.storeProbeOutcome(mediaFileId, SNAPSHOT);
  }

  @Test
  @DisplayName("Should read the stored extraction when every file it lists is on disk")
  void shouldReadTheStoredExtractionWhenEveryFileItListsIsOnDisk() throws IOException {
    var extraction = SubtitleExtractionFixture.extractedBuilder(mediaFileId).build();
    repository.publish(extraction);
    writeFiles(folderOf(extraction), FILES_OF_THE_EXTRACTION);

    var current = reader.findCurrent(mediaFileId, SNAPSHOT);

    assertThat(current).contains(extraction);
  }

  @Test
  @DisplayName(
      "Should read the stored extraction when every PGS track's SUP document is on disk without a"
          + " WebVTT document")
  void shouldReadTheStoredExtractionWhenEveryPgsTracksSupDocumentIsOnDiskWithoutAWebVttDocument()
      throws IOException {
    var extraction = SubtitleExtractionFixture.withPgsTracksBuilder(mediaFileId).build();
    repository.publish(extraction);
    writeFiles(folderOf(extraction), FILES_OF_THE_PGS_EXTRACTION);

    var current = reader.findCurrent(mediaFileId, SNAPSHOT);

    assertThat(current).contains(extraction);
  }

  @ParameterizedTest
  @MethodSource("filesOfThePgsExtraction")
  @DisplayName("Should read nothing when a file that the stored PGS extraction lists is missing")
  void shouldReadNothingWhenAFileThatTheStoredPgsExtractionListsIsMissing(
      SubtitleAttemptFile missing) throws IOException {
    var extraction = SubtitleExtractionFixture.withPgsTracksBuilder(mediaFileId).build();
    repository.publish(extraction);
    writeFiles(
        folderOf(extraction),
        FILES_OF_THE_PGS_EXTRACTION.stream().filter(file -> !file.equals(missing)).toList());

    var current = reader.findCurrent(mediaFileId, SNAPSHOT);

    assertThat(current).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("filesOfTheExtraction")
  @DisplayName("Should read nothing when a file that the stored extraction lists is missing")
  void shouldReadNothingWhenAFileThatTheStoredExtractionListsIsMissing(SubtitleAttemptFile missing)
      throws IOException {
    var extraction = SubtitleExtractionFixture.extractedBuilder(mediaFileId).build();
    repository.publish(extraction);
    writeFiles(
        folderOf(extraction),
        FILES_OF_THE_EXTRACTION.stream().filter(file -> !file.equals(missing)).toList());

    var current = reader.findCurrent(mediaFileId, SNAPSHOT);

    assertThat(current).isEmpty();
  }

  @Test
  @DisplayName("Should read nothing when the files belong to another attempt of the media file")
  void shouldReadNothingWhenTheFilesBelongToAnotherAttemptOfTheMediaFile() throws IOException {
    var extraction = SubtitleExtractionFixture.extractedBuilder(mediaFileId).build();
    repository.publish(extraction);
    writeFiles(new SubtitleAttemptFolder(mediaFileId, UUID.randomUUID()), FILES_OF_THE_EXTRACTION);

    var current = reader.findCurrent(mediaFileId, SNAPSHOT);

    assertThat(current).isEmpty();
  }

  @Test
  @DisplayName("Should keep the stored extraction when it reads one whose file is missing")
  void shouldKeepTheStoredExtractionWhenItReadsOneWhoseFileIsMissing() throws IOException {
    var extraction = SubtitleExtractionFixture.extractedBuilder(mediaFileId).build();
    repository.publish(extraction);
    writeFilesExcept(extraction, new SubtitleAttemptFile.WebVttDocument(EMPTY_WEBVTT_TRACK));

    reader.findCurrent(mediaFileId, SNAPSHOT);

    assertThat(repository.findCurrent(mediaFileId, SNAPSHOT)).contains(extraction);
  }

  @Test
  @DisplayName(
      "Should drop the stored extraction when the extraction queue finds a file of it missing")
  void shouldDropTheStoredExtractionWhenTheExtractionQueueFindsAFileOfItMissing()
      throws IOException {
    var extraction = SubtitleExtractionFixture.extractedBuilder(mediaFileId).build();
    repository.publish(extraction);
    writeFilesExcept(extraction, new SubtitleAttemptFile.WebVttDocument(EMPTY_WEBVTT_TRACK));

    reader.holdsExtractionOf(mediaFileId, inputsOfTheSnapshot());

    assertThat(repository.findCurrent(mediaFileId, SNAPSHOT)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep the stored extraction when the extraction queue finds every file it lists")
  void shouldKeepTheStoredExtractionWhenTheExtractionQueueFindsEveryFileItLists()
      throws IOException {
    var extraction = SubtitleExtractionFixture.extractedBuilder(mediaFileId).build();
    repository.publish(extraction);
    writeFiles(folderOf(extraction), FILES_OF_THE_EXTRACTION);

    reader.holdsExtractionOf(mediaFileId, inputsOfTheSnapshot());

    assertThat(repository.findCurrent(mediaFileId, SNAPSHOT)).contains(extraction);
  }

  @Test
  @DisplayName("Should read the stored extraction when the store cannot check a file")
  void shouldReadTheStoredExtractionWhenTheStoreCannotCheckAFile() throws IOException {
    var extraction = SubtitleExtractionFixture.extractedBuilder(mediaFileId).build();
    repository.publish(extraction);
    makeTheMediaFilesFolderALinkToItself();

    var current = reader.findCurrent(mediaFileId, SNAPSHOT);

    assertThat(current).contains(extraction);
  }

  @Test
  @DisplayName("Should count a failed file check when the store cannot check a file")
  void shouldCountAFailedFileCheckWhenTheStoreCannotCheckAFile() throws IOException {
    repository.publish(SubtitleExtractionFixture.extractedBuilder(mediaFileId).build());
    makeTheMediaFilesFolderALinkToItself();

    reader.findCurrent(mediaFileId, SNAPSHOT);

    assertThat(fileChecks("failed")).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should keep the stored extraction when the extraction queue cannot check a file of it")
  void shouldKeepTheStoredExtractionWhenTheExtractionQueueCannotCheckAFileOfIt()
      throws IOException {
    var extraction = SubtitleExtractionFixture.extractedBuilder(mediaFileId).build();
    repository.publish(extraction);
    makeTheMediaFilesFolderALinkToItself();

    reader.holdsExtractionOf(mediaFileId, inputsOfTheSnapshot());

    assertThat(repository.findCurrent(mediaFileId, SNAPSHOT)).contains(extraction);
  }

  @Test
  @DisplayName("Should count a missing file when the extraction queue finds a file of it missing")
  void shouldCountAMissingFileWhenTheExtractionQueueFindsAFileOfItMissing() throws IOException {
    var extraction = SubtitleExtractionFixture.extractedBuilder(mediaFileId).build();
    repository.publish(extraction);
    writeFilesExcept(extraction, new SubtitleAttemptFile.WebVttDocument(EMPTY_WEBVTT_TRACK));

    reader.holdsExtractionOf(mediaFileId, inputsOfTheSnapshot());

    assertThat(fileChecks("missing")).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should count no file check outcome when the extraction queue finds every file it lists")
  void shouldCountNoFileCheckOutcomeWhenTheExtractionQueueFindsEveryFileItLists()
      throws IOException {
    var extraction = SubtitleExtractionFixture.extractedBuilder(mediaFileId).build();
    repository.publish(extraction);
    writeFiles(folderOf(extraction), FILES_OF_THE_EXTRACTION);

    reader.holdsExtractionOf(mediaFileId, inputsOfTheSnapshot());

    assertThat(meters.find(FILE_CHECKS_METRIC).counters()).isEmpty();
  }

  @Test
  @DisplayName("Should keep the stored failure when the extraction queue reads it")
  void shouldKeepTheStoredFailureWhenTheExtractionQueueReadsIt() {
    var extraction = SubtitleExtractionFixture.failedBuilder(mediaFileId).build();
    repository.publish(extraction);

    reader.holdsExtractionOf(mediaFileId, inputsOfTheSnapshot());

    assertThat(repository.findCurrent(mediaFileId, SNAPSHOT)).contains(extraction);
  }

  @Test
  @DisplayName("Should read the failure when the whole extraction failed")
  void shouldReadTheFailureWhenTheWholeExtractionFailed() {
    var extraction = SubtitleExtractionFixture.failedBuilder(mediaFileId).build();
    repository.publish(extraction);

    var current = reader.findCurrent(mediaFileId, SNAPSHOT);

    assertThat(current).contains(extraction);
  }

  @Test
  @DisplayName("Should read the extraction without tracks when the media file has no text track")
  void shouldReadTheExtractionWithoutTracksWhenTheMediaFileHasNoTextTrack() {
    var extraction = SubtitleExtractionFixture.withoutTracksBuilder(mediaFileId).build();
    repository.publish(extraction);

    var current = reader.findCurrent(mediaFileId, SNAPSHOT);

    assertThat(current).contains(extraction);
  }

  @Test
  @DisplayName("Should read nothing when the stored extraction read another source snapshot")
  void shouldReadNothingWhenTheStoredExtractionReadAnotherSourceSnapshot() throws IOException {
    var extraction = SubtitleExtractionFixture.extractedBuilder(mediaFileId).build();
    repository.publish(extraction);
    writeFiles(folderOf(extraction), FILES_OF_THE_EXTRACTION);
    var changed = new SourceFileSnapshot(SNAPSHOT.size(), Instant.parse("2026-12-03T00:00:00Z"));

    var current = reader.findCurrent(mediaFileId, changed);

    assertThat(current).isEmpty();
  }

  private double fileChecks(String outcome) {
    return meters.counter(FILE_CHECKS_METRIC, "outcome", outcome).count();
  }

  // A path through the folder then fails with an I/O error that is not a missing file.
  private void makeTheMediaFilesFolderALinkToItself() throws IOException {
    var databaseFolder = storagePath.resolve(serverSettings.databaseId().toString());
    var folder = Files.createDirectories(databaseFolder).resolve(mediaFileId.toString());
    Files.createSymbolicLink(folder, folder.getFileName());
  }

  private static Stream<SubtitleAttemptFile> filesOfTheExtraction() {
    return FILES_OF_THE_EXTRACTION.stream();
  }

  private static Stream<SubtitleAttemptFile> filesOfThePgsExtraction() {
    return FILES_OF_THE_PGS_EXTRACTION.stream();
  }

  private static SubtitleAttemptFolder folderOf(SubtitleExtraction extraction) {
    return new SubtitleAttemptFolder(extraction.mediaFileId(), extraction.attemptId());
  }

  // Inputs of the stored snapshot whose digest no stored extraction matches.
  private static SubtitleExtractionInputs inputsOfTheSnapshot() {
    return SubtitleExtractionInputs.builder()
        .snapshot(SNAPSHOT)
        .extractionVersion(SubtitleExtractionFixture.EXTRACTION_VERSION)
        .tracks(List.of())
        .build();
  }

  private void writeFilesExcept(SubtitleExtraction extraction, SubtitleAttemptFile missing)
      throws IOException {
    writeFiles(
        folderOf(extraction),
        FILES_OF_THE_EXTRACTION.stream().filter(file -> !file.equals(missing)).toList());
  }

  private void writeFiles(SubtitleAttemptFolder folder, List<SubtitleAttemptFile> files)
      throws IOException {
    for (var file : files) {
      try (var output = store.create(folder, file)) {
        output.write(file.toString().getBytes(StandardCharsets.UTF_8));
      }
    }
  }
}
