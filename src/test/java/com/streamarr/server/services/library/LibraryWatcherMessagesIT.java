package com.streamarr.server.services.library;

import static com.streamarr.server.fixtures.SubtitleProbeFixture.probedWith;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.subtitleStream;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.google.protobuf.ByteString;
import com.streamarr.librarywatcher.v1.FileChange;
import com.streamarr.librarywatcher.v1.FileChangeKind;
import com.streamarr.librarywatcher.v1.LibraryFolder;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryStatus;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.task.ProbeTaskRequest;
import com.streamarr.server.domain.task.SubtitleExtractionScheduledTasks;
import com.streamarr.server.fixtures.LibraryFileSubject;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.RefusedInserts;
import com.streamarr.server.fixtures.ReportingLibraryWatcher;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.filepath.FilepathCodec;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@Tag("IntegrationTest")
@DisplayName("Library Watcher Messages Integration Tests")
// The context consumes this class's own NATS server, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class LibraryWatcherMessagesIT extends AbstractIntegrationTest {

  private static final NatsServerContainer NATS = NatsServerContainer.dedicated();
  private static final String SUBTITLE_REQUESTS = "streamarr.subtitles.extraction_requests";
  private static final Duration REFUSAL_BOUND = Duration.ofSeconds(10);
  // JetStream delivers an unacknowledged message again once its 30-second ack wait ends.
  private static final Duration REDELIVERY_BOUND = Duration.ofSeconds(60);

  @TempDir Path folder;

  @Autowired private LibraryRepository libraries;
  @Autowired private MediaFileRepository mediaFiles;
  @Autowired private MediaFileContainerInfoRepository outcomes;
  @Autowired private LibraryManagementService libraryManagementService;
  @Autowired private SchedulerClient schedulerClient;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private DSLContext dsl;
  @Autowired private JdbcTemplate jdbc;

  private Library library;
  private ReportingLibraryWatcher watcher;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    NATS.start();
    registry.add("nats.url", NATS::url);
    // A refused local port ends each metadata search at once, so matching needs no network.
    registry.add("tmdb.api.base-url", () -> "http://127.0.0.1:9");
  }

  @BeforeEach
  void setUp() {
    deleteScheduledWork();
    library = saveLibrary(folder);
    watcher = ReportingLibraryWatcher.connect(NATS);
  }

  @AfterEach
  void tearDown() throws InterruptedException {
    watcher.close();
    deleteScheduledWork();
    mediaFiles.deleteAll(
        mediaFiles.findAll().stream()
            .filter(mediaFile -> mediaFile.getLibraryId().equals(library.getId()))
            .toList());
    libraries.deleteById(library.getId());
  }

  @Test
  @DisplayName(
      "Should answer with every library's id and folder when the library watcher requests the"
          + " library list")
  void shouldAnswerWithEveryLibrarysIdAndFolderWhenTheLibraryWatcherRequestsTheLibraryList()
      throws IOException {
    var otherFolder = Files.createDirectory(folder.resolve("Caf\u00e9 Films"));
    var other = saveLibrary(otherFolder);
    try {
      var reply = watcher.requestLibraryList();

      assertThat(reply.getLibrariesList())
          .contains(
              libraryFolder(library.getId(), folder), libraryFolder(other.getId(), otherFolder))
          .extracting(LibraryFolder::getLibraryId)
          .containsExactlyInAnyOrderElementsOf(
              libraries.findAll().stream().map(saved -> saved.getId().toString()).toList());
    } finally {
      libraries.deleteById(other.getId());
    }
  }

  @Test
  @DisplayName(
      "Should create the media file and request its probe when the library watcher reports a"
          + " changed media file")
  void shouldCreateTheMediaFileAndRequestItsProbeWhenTheLibraryWatcherReportsAChangedMediaFile()
      throws IOException {
    var path = Files.writeString(folder.resolve("Movie (2024).mkv"), "media");

    watcher.reportChanged(library.getId(), path);
    watcher.awaitHandled();

    var mediaFile = mediaFiles.findFirstByFilepathUri(FilepathCodec.encode(path)).orElseThrow();
    var snapshot = snapshotOf(path);
    assertThat(mediaFile.getLibraryId()).isEqualTo(library.getId());
    assertThat(probeRequestOf(mediaFile))
        .hasValueSatisfying(request -> assertThat(request.snapshot()).isEqualTo(snapshot));
  }

  @ParameterizedTest
  @ValueSource(strings = {"readme.txt", "._Movie (2024).mkv", "Movie (2024).xyz"})
  @DisplayName(
      "Should create no media file when the library watcher reports a file that holds no media")
  void shouldCreateNoMediaFileWhenTheLibraryWatcherReportsAFileThatHoldsNoMedia(String name)
      throws IOException {
    var path = Files.writeString(folder.resolve(name), "not media");

    watcher.reportChanged(library.getId(), path);
    watcher.awaitHandled();

    assertThat(mediaFilesOfLibrary()).isEmpty();
  }

  @Test
  @DisplayName("Should create no media file when the library watcher reports a changed folder")
  void shouldCreateNoMediaFileWhenTheLibraryWatcherReportsAChangedFolder() throws IOException {
    var path = Files.createDirectory(folder.resolve("Movie (2024).mkv"));

    watcher.reportChanged(library.getId(), path);
    watcher.awaitHandled();

    assertThat(mediaFilesOfLibrary()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should request an extraction and create no media file when the library watcher reports a"
          + " changed subtitle file")
  void
      shouldRequestAnExtractionAndCreateNoMediaFileWhenTheLibraryWatcherReportsAChangedSubtitleFile()
          throws IOException {
    var probed = probedMediaFile("Movie (2024).mkv");
    var subtitleFile = Files.writeString(folder.resolve("Movie (2024).en.srt"), "1");

    watcher.reportChanged(library.getId(), subtitleFile);
    watcher.awaitHandled();

    assertThat(scheduledExtractionsOf(probed)).isEqualTo(1);
    assertThat(mediaFilesOfLibrary()).containsExactly(probed);
    assertThat(probeRequestOf(probed)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should request an extraction when the library watcher reports a deleted subtitle file")
  void shouldRequestAnExtractionWhenTheLibraryWatcherReportsADeletedSubtitleFile()
      throws IOException {
    var probed = probedMediaFile("Movie (2024).mkv");

    watcher.reportDeleted(library.getId(), folder.resolve("Movie (2024).en.srt"));
    watcher.awaitHandled();

    assertThat(scheduledExtractionsOf(probed)).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should request the extraction when JetStream delivers a subtitle change again after the"
          + " database recovers")
  void shouldRequestTheExtractionWhenJetStreamDeliversASubtitleChangeAgainAfterTheDatabaseRecovers()
      throws IOException {
    var probed = probedMediaFile("Movie (2024).mkv");
    var subtitleFile = Files.writeString(folder.resolve("Movie (2024).en.srt"), "1");
    try (var refused = RefusedInserts.into(jdbc, SubtitleExtractionScheduledTasks.TABLE_NAME)) {
      watcher.reportChanged(library.getId(), subtitleFile);
      await().atMost(REFUSAL_BOUND).until(refused::wereAttempted);
      assertThat(scheduledExtractionsOf(probed)).isZero();
      assertThat(watcher.waitingMessages()).isOne();
    }

    await().atMost(REDELIVERY_BOUND).until(() -> scheduledExtractionsOf(probed) == 1);
    watcher.awaitHandled();
  }

  @Test
  @DisplayName(
      "Should request no subtitle extraction when the library watcher reports a deleted media file")
  void shouldRequestNoSubtitleExtractionWhenTheLibraryWatcherReportsADeletedMediaFile()
      throws IOException {
    var probed = probedMediaFile("Movie (2024).mkv");
    var requestsBefore = subtitleRequestsAfterFileChanges();

    watcher.reportDeleted(library.getId(), FilepathCodec.decode(probed.getFilepathUri()));
    watcher.awaitHandled();

    assertThat(subtitleRequestsAfterFileChanges()).isEqualTo(requestsBefore);
    assertThat(scheduledExtractionsOf(probed)).isZero();
  }

  @ParameterizedTest
  @EnumSource(names = {"FILE_CHANGE_KIND_CHANGED", "FILE_CHANGE_KIND_DELETED"})
  @DisplayName(
      "Should request no extraction when the library watcher reports a subtitle file of a missing"
          + " library")
  void shouldRequestNoExtractionWhenTheLibraryWatcherReportsASubtitleFileOfAMissingLibrary(
      FileChangeKind kind) throws IOException {
    var probed = probedMediaFile("Movie (2024).mkv");
    var subtitleFile = Files.writeString(folder.resolve("Movie (2024).en.srt"), "1");

    watcher.report(UUID.randomUUID(), subtitleFile, kind);
    watcher.awaitHandled();

    assertThat(scheduledExtractionsOf(probed)).isZero();
  }

  @Test
  @DisplayName(
      "Should create no media file when the library watcher reports a file outside the named"
          + " library's folder")
  void shouldCreateNoMediaFileWhenTheLibraryWatcherReportsAFileOutsideTheNamedLibrarysFolder(
      @TempDir Path otherFolder) throws IOException {
    var other = saveLibrary(otherFolder);
    try {
      var path = Files.writeString(folder.resolve("Movie (2024).mkv"), "media");

      watcher.reportChanged(other.getId(), path);
      watcher.awaitHandled();

      assertThat(mediaFiles.findFirstByFilepathUri(FilepathCodec.encode(path))).isEmpty();
    } finally {
      libraries.deleteById(other.getId());
    }
  }

  @Test
  @DisplayName(
      "Should request no extraction when the library watcher reports the named library's own"
          + " folder")
  void shouldRequestNoExtractionWhenTheLibraryWatcherReportsTheNamedLibrarysOwnFolder()
      throws IOException {
    var probed = probedMediaFile("Movie (2024).mkv");
    var subtitleNamedFolder = folder.resolve("Movie (2024).en.srt");
    var other = saveLibrary(subtitleNamedFolder);
    try {
      watcher.reportDeleted(other.getId(), subtitleNamedFolder);
      watcher.awaitHandled();

      assertThat(scheduledExtractionsOf(probed)).isZero();
    } finally {
      libraries.deleteById(other.getId());
    }
  }

  @Test
  @DisplayName("Should apply a change once when JetStream delivers the change twice")
  void shouldApplyAChangeOnceWhenJetStreamDeliversTheChangeTwice() throws IOException {
    var path = Files.writeString(folder.resolve("Movie (2024).mkv"), "media");
    watcher.reportChanged(library.getId(), path);
    watcher.awaitHandled();
    var first = mediaFiles.findFirstByFilepathUri(FilepathCodec.encode(path)).orElseThrow();
    var firstRequest = probeRequestOf(first).orElseThrow();

    watcher.reportChanged(library.getId(), path);
    watcher.awaitHandled();

    assertThat(mediaFilesOfLibrary()).containsExactly(first);
    assertThat(probeRequestOf(first)).contains(firstRequest);
    assertThat(scheduledProbes()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should apply a change once when the server's own folder watching and the library watcher"
          + " both report it")
  void shouldApplyAChangeOnceWhenTheServersOwnFolderWatchingAndTheLibraryWatcherBothReportIt()
      throws IOException {
    var path = Files.writeString(folder.resolve("Movie (2024).mkv"), "media");
    libraryManagementService.processDiscoveredFile(library.getId(), path);
    var discovered = mediaFiles.findFirstByFilepathUri(FilepathCodec.encode(path)).orElseThrow();
    var discoveredRequest = probeRequestOf(discovered).orElseThrow();

    watcher.reportChanged(library.getId(), path);
    watcher.awaitHandled();

    assertThat(mediaFilesOfLibrary()).containsExactly(discovered);
    assertThat(probeRequestOf(discovered)).contains(discoveredRequest);
    assertThat(scheduledProbes()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should apply a later change to a path when the server rejected an earlier change to it")
  void shouldApplyALaterChangeToAPathWhenTheServerRejectedAnEarlierChangeToIt() throws IOException {
    var path = Files.writeString(folder.resolve("Movie (2024).mkv"), "media");
    watcher.report(library.getId(), path, FileChangeKind.FILE_CHANGE_KIND_UNSPECIFIED);
    watcher.awaitHandled();
    assertThat(mediaFilesOfLibrary()).isEmpty();

    watcher.reportChanged(library.getId(), path);
    watcher.awaitHandled();

    assertThat(mediaFiles.findFirstByFilepathUri(FilepathCodec.encode(path))).isPresent();
  }

  @Test
  @DisplayName(
      "Should stop delivering a change and apply the next change when the first change names a"
          + " missing library")
  void shouldStopDeliveringAChangeAndApplyTheNextChangeWhenTheFirstChangeNamesAMissingLibrary()
      throws IOException {
    var path = Files.writeString(folder.resolve("Movie (2024).mkv"), "media");
    watcher.reportChanged(UUID.randomUUID(), path);
    watcher.awaitHandled();
    assertThat(mediaFiles.findFirstByFilepathUri(FilepathCodec.encode(path))).isEmpty();

    watcher.reportChanged(library.getId(), path);
    watcher.awaitHandled();

    assertThat(mediaFiles.findFirstByFilepathUri(FilepathCodec.encode(path))).isPresent();
  }

  // Each subject formats the library id as %1$s and the path hash as %2$s.
  @ParameterizedTest
  @ValueSource(
      strings = {
        "streamarr.library.files.no-library.%2$s",
        "streamarr.library.files.%1$s",
        "streamarr.library.files.%1$s.%2$s.extra"
      })
  @DisplayName(
      "Should stop delivering a change when its subject does not end in a library id and a path"
          + " hash")
  void shouldStopDeliveringAChangeWhenItsSubjectDoesNotEndInALibraryIdAndAPathHash(String subject)
      throws IOException {
    var path = Files.writeString(folder.resolve("Movie (2024).mkv"), "media");
    var pathBytes = FilepathCodec.pathBytesOf(FilepathCodec.encode(path));
    var change =
        FileChange.newBuilder()
            .setPath(ByteString.copyFrom(pathBytes))
            .setKind(FileChangeKind.FILE_CHANGE_KIND_CHANGED)
            .build();

    watcher.publish(
        subject.formatted(library.getId(), LibraryFileSubject.pathHash(pathBytes)),
        change.toByteArray());
    watcher.awaitHandled();

    assertThat(mediaFilesOfLibrary()).isEmpty();
  }

  private Library saveLibrary(Path libraryFolder) {
    return libraries.saveAndFlush(
        LibraryFixtureCreator.unsavedLibraryBuilder()
            .name("Library watcher " + UUID.randomUUID())
            .filepathUri(FilepathCodec.encode(libraryFolder))
            .status(LibraryStatus.HEALTHY)
            .build());
  }

  private static LibraryFolder libraryFolder(UUID libraryId, Path libraryFolder) {
    return LibraryFolder.newBuilder()
        .setLibraryId(libraryId.toString())
        .setFolder(ByteString.copyFrom(libraryFolder.toString(), StandardCharsets.UTF_8))
        .build();
  }

  private MediaFile probedMediaFile(String name) throws IOException {
    var source = Files.writeString(folder.resolve(name), "media bytes");
    var mediaFile =
        mediaFiles.saveAndFlush(
            MediaFile.builder()
                .libraryId(library.getId())
                .status(MediaFileStatus.MATCHED)
                .filename(name)
                .filepathUri(FilepathCodec.encode(source))
                .size(Files.size(source))
                .build());
    assertThat(
            outcomes.publish(
                probedWith(
                    mediaFile.getId(), snapshotOf(source), subtitleStream(2, "subrip", "eng"))))
        .isTrue();
    return mediaFile;
  }

  private List<MediaFile> mediaFilesOfLibrary() {
    return mediaFiles.findAll().stream()
        .filter(mediaFile -> mediaFile.getLibraryId().equals(library.getId()))
        .toList();
  }

  private Optional<ProbeTaskRequest> probeRequestOf(MediaFile mediaFile) {
    return schedulerClient
        .getScheduledExecution(TaskInstanceId.of(MediaProbeTask.NAME, mediaFile.getId().toString()))
        .map(execution -> (ProbeTaskRequest) execution.getData());
  }

  private int scheduledProbes() {
    return dsl.fetchCount(
        DSL.table("scheduled_tasks"), DSL.field("task_name").eq(MediaProbeTask.NAME));
  }

  private int scheduledExtractionsOf(MediaFile mediaFile) {
    return dsl.fetchCount(
        DSL.table(SubtitleExtractionScheduledTasks.TABLE_NAME),
        DSL.field("task_instance").eq(mediaFile.getId().toString()));
  }

  private double subtitleRequestsAfterFileChanges() {
    return meterRegistry.find(SUBTITLE_REQUESTS).tag("trigger", "watcher").counters().stream()
        .mapToDouble(Counter::count)
        .sum();
  }

  private void deleteScheduledWork() {
    dsl.deleteFrom(DSL.table("scheduled_tasks")).execute();
    dsl.deleteFrom(DSL.table(SubtitleExtractionScheduledTasks.TABLE_NAME)).execute();
  }

  private static SourceFileSnapshot snapshotOf(Path source) throws IOException {
    return new SourceFileSnapshot(
        Files.size(source), Files.getLastModifiedTime(source).toInstant());
  }
}
