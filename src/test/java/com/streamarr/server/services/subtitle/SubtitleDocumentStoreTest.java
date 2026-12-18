package com.streamarr.server.services.subtitle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fixtures.SubtitleExtractionFixture;
import com.streamarr.server.properties.SubtitleProperties;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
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
@DisplayName("Subtitle document store")
class SubtitleDocumentStoreTest {

  private static final String WEBVTT_DOCUMENT =
      """
      WEBVTT

      00:00:01.000 --> 00:00:03.500
      AT&amp;T calls at 10 &lt; 11
      """;

  @TempDir private Path storagePath;

  private final FakeServerSettingsRepository serverSettings = new FakeServerSettingsRepository();
  private final UUID mediaFileId = UUID.randomUUID();
  private final SubtitleAttemptFolder attempt =
      new SubtitleAttemptFolder(mediaFileId, UUID.randomUUID());
  private SubtitleDocumentStore store;

  @BeforeEach
  void setUp() {
    store =
        new SubtitleDocumentStore(
            new SubtitleProperties(storagePath.toString(), Duration.ofHours(1)), serverSettings);
  }

  @ParameterizedTest
  @MethodSource("everyKindOfFile")
  @DisplayName("Should read back the written bytes when an attempt writes a file")
  void shouldReadBackTheWrittenBytesWhenAnAttemptWritesAFile(SubtitleAttemptFile file)
      throws IOException {
    write(attempt, file, WEBVTT_DOCUMENT);

    assertThat(read(attempt, file)).isEqualTo(WEBVTT_DOCUMENT);
  }

  @Test
  @DisplayName("Should read nothing when the attempt wrote no such file")
  void shouldReadNothingWhenTheAttemptWroteNoSuchFile() throws IOException {
    write(attempt, new SubtitleAttemptFile.WebVttDocument(0), WEBVTT_DOCUMENT);

    var opened = store.open(attempt, new SubtitleAttemptFile.WebVttDocument(1));

    assertThat(opened).isEmpty();
  }

  @Test
  @DisplayName("Should fail rather than read nothing when the media file's folder is a file")
  void shouldFailRatherThanReadNothingWhenTheMediaFilesFolderIsAFile() throws IOException {
    Files.writeString(
        Files.createDirectories(databaseFolder()).resolve(mediaFileId.toString()), "not a folder");
    var file = new SubtitleAttemptFile.WebVttDocument(0);

    assertThatThrownBy(() -> store.open(attempt, file)).isInstanceOf(UncheckedIOException.class);
  }

  @Test
  @DisplayName(
      "Should fail rather than open nothing for a subtitle layer when the media file's folder is a"
          + " file")
  void shouldFailRatherThanOpenNothingForASubtitleLayerWhenTheMediaFilesFolderIsAFile()
      throws IOException {
    Files.writeString(
        Files.createDirectories(databaseFolder()).resolve(mediaFileId.toString()), "not a folder");
    var file = new SubtitleAttemptFile.Font(7);

    assertThatThrownBy(() -> store.openFile(attempt, file))
        .isInstanceOf(UncheckedIOException.class);
  }

  @Test
  @DisplayName("Should keep each document and font apart when they share a number")
  void shouldKeepEachDocumentAndFontApartWhenTheyShareANumber() throws IOException {
    var webVtt = new SubtitleAttemptFile.WebVttDocument(3);
    var subRip = new SubtitleAttemptFile.OriginalDocument(3, OriginalDocumentFormat.SUBRIP);
    var ass = new SubtitleAttemptFile.OriginalDocument(3, OriginalDocumentFormat.ASS);
    var sup = new SubtitleAttemptFile.OriginalDocument(3, OriginalDocumentFormat.PGS);
    var font = new SubtitleAttemptFile.Font(3);

    write(attempt, webVtt, "webvtt");
    write(attempt, subRip, "subrip");
    write(attempt, ass, "ass");
    write(attempt, sup, "sup");
    write(attempt, font, "font");

    assertThat(
            List.of(
                read(attempt, webVtt),
                read(attempt, subRip),
                read(attempt, ass),
                read(attempt, sup)))
        .containsExactly("webvtt", "subrip", "ass", "sup");
    assertThat(read(attempt, font)).isEqualTo("font");
  }

  @Test
  @DisplayName("Should keep each attempt's file apart when two attempts write the same file")
  void shouldKeepEachAttemptsFileApartWhenTwoAttemptsWriteTheSameFile() throws IOException {
    var file = new SubtitleAttemptFile.WebVttDocument(0);
    var laterAttempt = new SubtitleAttemptFolder(mediaFileId, UUID.randomUUID());

    write(attempt, file, "earlier");
    write(laterAttempt, file, "later");

    assertThat(read(attempt, file)).isEqualTo("earlier");
    assertThat(read(laterAttempt, file)).isEqualTo("later");
  }

  @Test
  @DisplayName(
      "Should write every file in the attempt's own folder when an attempt writes its files")
  void shouldWriteEveryFileInTheAttemptsOwnFolderWhenAnAttemptWritesItsFiles() throws IOException {
    for (var file : everyKindOfFile().toList()) {
      write(attempt, file, "data");
    }

    try (var stored = Files.walk(storagePath)) {
      assertThat(stored.filter(Files::isRegularFile))
          .hasSize((int) everyKindOfFile().count())
          .allSatisfy(path -> assertThat(path).hasParentRaw(attemptFolderPath(attempt)));
    }
  }

  @Test
  @DisplayName(
      "Should keep the attempt's files in the folder that names this database when it writes them")
  void shouldKeepTheAttemptsFilesInTheFolderThatNamesThisDatabaseWhenItWritesThem()
      throws IOException {
    write(attempt, new SubtitleAttemptFile.WebVttDocument(0), WEBVTT_DOCUMENT);

    try (var entries = Files.list(storagePath)) {
      assertThat(entries).containsExactly(databaseFolder());
    }
  }

  @Test
  @DisplayName("Should refuse the file and keep the written bytes when an attempt writes it twice")
  void shouldRefuseTheFileAndKeepTheWrittenBytesWhenAnAttemptWritesItTwice() throws IOException {
    var file = new SubtitleAttemptFile.WebVttDocument(0);
    write(attempt, file, WEBVTT_DOCUMENT);

    assertThatThrownBy(() -> store.create(attempt, file)).isInstanceOf(UncheckedIOException.class);
    assertThat(read(attempt, file)).isEqualTo(WEBVTT_DOCUMENT);
  }

  @Test
  @DisplayName("Should create the storage path when it does not exist yet")
  void shouldCreateTheStoragePathWhenItDoesNotExistYet() throws IOException {
    var missingPath = storagePath.resolve("not-yet").resolve("subtitles");
    var storeInMissingPath =
        new SubtitleDocumentStore(
            new SubtitleProperties(missingPath.toString(), Duration.ofHours(1)),
            new FakeServerSettingsRepository());
    var file = new SubtitleAttemptFile.Font(9);

    try (var output = storeInMissingPath.create(attempt, file)) {
      output.write(new byte[] {0, 1, 0, 0});
    }

    try (var input = storeInMissingPath.open(attempt, file).orElseThrow()) {
      assertThat(input.readAllBytes()).containsExactly(0, 1, 0, 0);
    }
  }

  @Test
  @DisplayName("Should delete every file of the attempt when the attempt is deleted")
  void shouldDeleteEveryFileOfTheAttemptWhenTheAttemptIsDeleted() throws IOException {
    for (var file : everyKindOfFile().toList()) {
      write(attempt, file, "data");
    }

    store.deleteAttempt(attempt);

    assertThat(everyKindOfFile().map(file -> store.open(attempt, file)))
        .allMatch(Optional::isEmpty);
    assertThat(attemptFolderPath(attempt)).doesNotExist();
  }

  @Test
  @DisplayName("Should keep the media file's other attempts when one attempt is deleted")
  void shouldKeepTheMediaFilesOtherAttemptsWhenOneAttemptIsDeleted() throws IOException {
    var file = new SubtitleAttemptFile.WebVttDocument(0);
    var laterAttempt = new SubtitleAttemptFolder(mediaFileId, UUID.randomUUID());
    write(attempt, file, "earlier");
    write(laterAttempt, file, "later");

    store.deleteAttempt(attempt);

    assertThat(store.open(attempt, file)).isEmpty();
    assertThat(read(laterAttempt, file)).isEqualTo("later");
  }

  @Test
  @DisplayName("Should do nothing when the deleted attempt wrote no file")
  void shouldDoNothingWhenTheDeletedAttemptWroteNoFile() {
    store.deleteAttempt(attempt);

    assertThat(attemptFolderPath(attempt)).doesNotExist();
  }

  @Test
  @DisplayName(
      "Should do nothing when an earlier delete removed the attempt's folder and the media file"
          + " keeps another attempt")
  void shouldDoNothingWhenAnEarlierDeleteRemovedTheFolderAndTheMediaFileKeepsAnotherAttempt()
      throws IOException {
    var file = new SubtitleAttemptFile.WebVttDocument(0);
    var laterAttempt = new SubtitleAttemptFolder(mediaFileId, UUID.randomUUID());
    write(attempt, file, "earlier");
    write(laterAttempt, file, "later");
    store.deleteAttempt(attempt);

    assertThatNoException().isThrownBy(() -> store.deleteAttempt(attempt));

    assertThat(attemptFolderPath(attempt)).doesNotExist();
    assertThat(read(laterAttempt, file)).isEqualTo("later");
  }

  @Test
  @DisplayName("Should fail rather than delete nothing when the media file's folder is a file")
  void shouldFailRatherThanDeleteNothingWhenTheMediaFilesFolderIsAFile() throws IOException {
    Files.writeString(
        Files.createDirectories(databaseFolder()).resolve(mediaFileId.toString()), "not a folder");

    assertThatThrownBy(() -> store.deleteAttempt(attempt)).isInstanceOf(UncheckedIOException.class);
  }

  @Test
  @DisplayName(
      "Should keep the files that a link points to when the deleted attempt's folder holds the link")
  void shouldKeepTheFilesThatALinkPointsToWhenTheDeletedAttemptsFolderHoldsTheLink(
      @TempDir Path elsewhere) throws IOException {
    write(attempt, new SubtitleAttemptFile.WebVttDocument(0), WEBVTT_DOCUMENT);
    var outsideFile = Files.writeString(elsewhere.resolve("library-movie.mkv"), "media");
    Files.createSymbolicLink(attemptFolderPath(attempt).resolve("link"), elsewhere);

    store.deleteAttempt(attempt);

    assertThat(attemptFolderPath(attempt)).doesNotExist();
    assertThat(outsideFile).hasContent("media");
  }

  @Test
  @DisplayName(
      "Should keep a media file folder and report no failure when an attempt writes into it after"
          + " the listing")
  void shouldKeepAMediaFileFolderAndReportNoFailureWhenAnAttemptWritesIntoItAfterTheListing()
      throws IOException {
    var file = new SubtitleAttemptFile.WebVttDocument(0);
    write(attempt, file, WEBVTT_DOCUMENT);
    store.deleteAttempt(attempt);
    var failures = new ArrayList<Exception>();
    var listed = store.storedFolders(failures::add);
    var laterAttempt = new SubtitleAttemptFolder(mediaFileId, UUID.randomUUID());
    write(laterAttempt, file, WEBVTT_DOCUMENT);

    store.deleteEmptyMediaFileFolder(mediaFileId, failures::add);

    assertThat(listed.emptyMediaFileFolders())
        .extracting(StoredMediaFileFolder::mediaFileId)
        .containsExactly(mediaFileId);
    assertThat(read(laterAttempt, file)).isEqualTo(WEBVTT_DOCUMENT);
    assertThat(failures).isEmpty();
  }

  @Test
  @DisplayName("Should list no folder and report a failure when the database's folder is a link")
  void shouldListNoFolderAndReportAFailureWhenTheDatabasesFolderIsALink(@TempDir Path elsewhere)
      throws IOException {
    Files.createDirectories(
        elsewhere.resolve(mediaFileId.toString()).resolve(UUID.randomUUID().toString()));
    Files.createSymbolicLink(databaseFolder(), elsewhere);
    var failures = new ArrayList<Exception>();

    var listed = store.storedFolders(failures::add);

    assertThat(listed.attemptFolders()).isEmpty();
    assertThat(listed.emptyMediaFileFolders()).isEmpty();
    assertThat(failures).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should hold every file when the attempt wrote the document that the extraction lists")
  void shouldHoldEveryFileWhenTheAttemptWroteTheDocumentThatTheExtractionLists()
      throws IOException {
    write(attempt, new SubtitleAttemptFile.WebVttDocument(0), WEBVTT_DOCUMENT);

    assertThat(store.holdsEveryFile(extractionOfOneTrack())).isTrue();
  }

  @Test
  @DisplayName("Should count the document missing when a folder stands in its place")
  void shouldCountTheDocumentMissingWhenAFolderStandsInItsPlace() throws IOException {
    write(attempt, new SubtitleAttemptFile.WebVttDocument(0), WEBVTT_DOCUMENT);
    var written = onlyFileOf(attemptFolderPath(attempt));
    Files.delete(written);
    Files.createDirectory(written);

    assertThat(store.holdsEveryFile(extractionOfOneTrack())).isFalse();
  }

  @Test
  @DisplayName(
      "Should fail rather than count a file missing when the media file's folder is a link to"
          + " itself")
  void shouldFailRatherThanCountAFileMissingWhenTheMediaFilesFolderIsALinkToItself()
      throws IOException {
    var mediaFileFolder = Files.createDirectories(databaseFolder()).resolve(mediaFileId.toString());
    Files.createSymbolicLink(mediaFileFolder, mediaFileFolder.getFileName());
    var extraction = extractionOfOneTrack();

    assertThatThrownBy(() -> store.holdsEveryFile(extraction))
        .isInstanceOf(UncheckedIOException.class);
  }

  private static Stream<SubtitleAttemptFile> everyKindOfFile() {
    return Stream.of(
        new SubtitleAttemptFile.WebVttDocument(0),
        new SubtitleAttemptFile.OriginalDocument(0, OriginalDocumentFormat.SUBRIP),
        new SubtitleAttemptFile.OriginalDocument(1, OriginalDocumentFormat.ASS),
        new SubtitleAttemptFile.OriginalDocument(2, OriginalDocumentFormat.PGS),
        new SubtitleAttemptFile.Font(7));
  }

  // An extraction of this test's attempt whose one track extracted to a WebVTT document alone.
  private SubtitleExtraction extractionOfOneTrack() {
    var track = SubtitleExtractionFixture.inFileTrack(0, 2).build();
    var extracted = SubtitleTrackOutcome.Extracted.builder().cueCount(1).build();
    return SubtitleExtractionFixture.withoutTracksBuilder(mediaFileId)
        .attemptId(attempt.attemptId())
        .outcome(
            new SubtitleExtractionOutcome.Extracted(
                List.of(new SubtitleTrackResult(track, extracted)), List.of()))
        .build();
  }

  private static Path onlyFileOf(Path folder) throws IOException {
    try (var entries = Files.list(folder)) {
      var files = entries.toList();
      assertThat(files).hasSize(1);
      return files.getFirst();
    }
  }

  // One folder per attempt, inside one folder per media file, inside this database's folder.
  private Path attemptFolderPath(SubtitleAttemptFolder folder) {
    return databaseFolder()
        .resolve(folder.mediaFileId().toString())
        .resolve(folder.attemptId().toString());
  }

  private Path databaseFolder() {
    return storagePath.resolve(serverSettings.databaseId().toString());
  }

  private void write(SubtitleAttemptFolder folder, SubtitleAttemptFile file, String content)
      throws IOException {
    try (var output = store.create(folder, file)) {
      output.write(content.getBytes(StandardCharsets.UTF_8));
    }
  }

  private String read(SubtitleAttemptFolder folder, SubtitleAttemptFile file) throws IOException {
    try (var input = store.open(folder, file).orElseThrow()) {
      return new String(input.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
