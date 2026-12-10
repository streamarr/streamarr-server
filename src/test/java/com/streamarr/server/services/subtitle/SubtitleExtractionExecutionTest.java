package com.streamarr.server.services.subtitle;

import static com.streamarr.server.fixtures.SubtitleAttemptFixture.everyTrackExtracted;
import static com.streamarr.server.fixtures.SubtitleAttemptFixture.reportingEveryTrackExtracted;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.captionTrack;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.inFileTrack;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.pgsTrack;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.probeFailed;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.probedWith;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.probedWithVideo;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.subtitleStream;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeSubtitleExtractionRepository;
import com.streamarr.server.fakes.FakeSubtitleExtractor;
import com.streamarr.server.fixtures.SubtitleExtractionFixture;
import com.streamarr.server.fixtures.SubtitleProbeFixture;
import com.streamarr.server.properties.SubtitleProperties;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.probe.PersistedProbeReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Subtitle extraction execution")
class SubtitleExtractionExecutionTest {

  private static final SubtitleAttemptFile DOCUMENT = new SubtitleAttemptFile.WebVttDocument(0);
  private static final SourceFileSnapshot OTHER_SNAPSHOT =
      new SourceFileSnapshot(1, Instant.parse("2020-01-01T00:00:00Z"));

  @TempDir private Path folder;

  private final UUID mediaFileId = UUID.randomUUID();
  private final FakeMediaFileContainerInfoRepository outcomes =
      new FakeMediaFileContainerInfoRepository();
  private final FakeSubtitleExtractionRepository extractions =
      new FakeSubtitleExtractionRepository();
  private final FakeSubtitleExtractor extractor = new FakeSubtitleExtractor();
  private SubtitleDocumentStore store;
  private SubtitleExtractionExecution execution;
  private Path source;
  private SubtitleExtractionTaskRequest request;

  @BeforeEach
  void setUp() throws IOException {
    source = Files.writeString(folder.resolve("movie.mkv"), "media bytes");
    store =
        new SubtitleDocumentStore(
            new SubtitleProperties(folder.resolve("subtitles").toString(), Duration.ofHours(1)),
            new FakeServerSettingsRepository());
    execution =
        SubtitleExtractionExecution.builder()
            .inputs(
                new SubtitleExtractionInputsReader(
                    new PersistedProbeReader(outcomes), FileSystems.getDefault()))
            .extractor(extractor)
            .store(store)
            .repository(extractions)
            .fileSystem(FileSystems.getDefault())
            .build();
    request =
        SubtitleExtractionTaskRequest.builder()
            .mediaFileId(mediaFileId)
            .filepathUri(FilepathCodec.encode(source))
            .snapshot(snapshotOf(source))
            .build();
    storeProbeOutcome(mediaFileId, subtitleStream(2, "subrip", "eng"));
  }

  @Test
  @DisplayName("Should store the reported extraction when the attempt reports one")
  void shouldStoreTheReportedExtractionWhenTheAttemptReportsOne() {
    extractor.answerWith(this::reportExtracted);

    var result = execution.execute(request);

    assertThat(result).isEqualTo(new SubtitleExtractionResult.Completed());
    var attempt = extractor.attempts().getFirst();
    assertThat(attempt.filepathUri()).isEqualTo(request.filepathUri());
    assertThat(attempt.inputs())
        .isEqualTo(
            SubtitleExtractionInputs.builder()
                .snapshot(request.snapshot())
                .extractionVersion(SubtitleExtractionVersion.TEXT_SUBTITLES)
                .tracks(List.of(inFileTrack(0, 2).languageTag(Optional.of("en")).build()))
                .build());
    assertThat(extractions.findCurrent(mediaFileId, request.snapshot()))
        .contains(extractionOf(attempt).outcome(everyTrackExtracted(attempt)).build());
  }

  @Test
  @DisplayName(
      "Should extract the video stream's captions and store the extraction at version 2 when the"
          + " probe found caption data")
  void
      shouldExtractTheVideoStreamsCaptionsAndStoreTheExtractionAtVersion2WhenTheProbeFoundCaptionData() {
    var captioned = UUID.randomUUID();
    outcomes.publish(
        probedWithVideo(
                captioned,
                SubtitleProbeFixture.VIDEO.toBuilder()
                    .captionData(Presence.PRESENT)
                    .language(Optional.of("eng"))
                    .build())
            .snapshot(request.snapshot())
            .build());
    extractions.storeProbeOutcome(captioned, request.snapshot());
    extractor.answerWith(this::reportExtracted);

    var result = execution.execute(request.toBuilder().mediaFileId(captioned).build());

    assertThat(result).isEqualTo(new SubtitleExtractionResult.Completed());
    var attempt = extractor.attempts().getFirst();
    assertThat(attempt.inputs().tracks())
        .containsExactly(captionTrack(0, 0).languageTag(Optional.of("en")).build());
    assertThat(extractions.findCurrent(captioned, request.snapshot()))
        .contains(
            extractionOf(attempt)
                .extractionVersion(SubtitleExtractionVersion.CAPTIONS)
                .outcome(everyTrackExtracted(attempt))
                .build());
  }

  @Test
  @DisplayName("Should take no attempt when the stored extraction read the same inputs")
  void shouldTakeNoAttemptWhenTheStoredExtractionReadTheSameInputs() {
    extractor.answerWith(this::reportExtracted);
    execution.execute(request);

    var result = execution.execute(request);

    assertThat(result).isEqualTo(new SubtitleExtractionResult.AlreadyStored());
    assertThat(extractor.attempts()).hasSize(1);
  }

  @Test
  @DisplayName("Should take an attempt when the stored extraction read other inputs")
  void shouldTakeAnAttemptWhenTheStoredExtractionReadOtherInputs() {
    extractions.publish(
        SubtitleExtraction.builder()
            .mediaFileId(mediaFileId)
            .attemptId(UUID.randomUUID())
            .snapshot(request.snapshot())
            .extractionVersion(SubtitleExtractionVersion.TEXT_SUBTITLES)
            .inputsDigest("0".repeat(64))
            .outcome(
                new SubtitleExtractionOutcome.Failed(
                    SubtitleExtractionFailureReason.EXECUTION_FAILED))
            .build());
    extractor.answerWith(this::reportExtracted);

    execution.execute(request);

    assertThat(extractor.attempts()).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should extract the PGS stream at version 3 when the media file's only subtitle stream is a"
          + " PGS stream")
  void shouldExtractThePgsStreamAtVersion3WhenTheMediaFilesOnlySubtitleStreamIsAPgsStream() {
    var drawnOnly = UUID.randomUUID();
    storeProbeOutcome(drawnOnly, subtitleStream(2, "hdmv_pgs_subtitle", "eng"));
    extractor.answerWith(attempt -> Optional.of(reportingEveryTrackExtracted(attempt)));

    var result = execution.execute(request.toBuilder().mediaFileId(drawnOnly).build());

    assertThat(result).isEqualTo(new SubtitleExtractionResult.Completed());
    var attempt = extractor.attempts().getFirst();
    assertThat(attempt.inputs())
        .isEqualTo(
            SubtitleExtractionInputs.builder()
                .snapshot(request.snapshot())
                .extractionVersion(SubtitleExtractionVersion.PGS_TRACKS)
                .tracks(List.of(pgsTrack(0, 2).languageTag(Optional.of("en")).build()))
                .build());
    assertThat(extractions.findCurrent(drawnOnly, request.snapshot()))
        .contains(
            extractionOf(attempt)
                .extractionVersion(SubtitleExtractionVersion.PGS_TRACKS)
                .outcome(everyTrackExtracted(attempt))
                .build());
  }

  @Test
  @DisplayName(
      "Should store an extraction without tracks and take no attempt when the media file has no"
          + " subtitle stream that an extraction reads")
  void
      shouldStoreAnExtractionWithoutTracksAndTakeNoAttemptWhenTheMediaFileHasNoSubtitleStreamThatAnExtractionReads() {
    var withoutSubtitles = UUID.randomUUID();
    storeProbeOutcome(withoutSubtitles, subtitleStream(2, "dvd_subtitle", "eng"));
    extractor.freeCapacity(false);

    var result = execution.execute(request.toBuilder().mediaFileId(withoutSubtitles).build());

    assertThat(result).isEqualTo(new SubtitleExtractionResult.Completed());
    assertThat(extractor.attempts()).isEmpty();
    assertThat(extractions.findCurrent(withoutSubtitles, request.snapshot()))
        .hasValueSatisfying(
            stored -> {
              assertThat(stored.outcome())
                  .isEqualTo(new SubtitleExtractionOutcome.Extracted(List.of(), List.of()));
              assertThat(stored.extractionVersion())
                  .isEqualTo(SubtitleExtractionVersion.TEXT_SUBTITLES);
              assertThat(stored.inputsDigest())
                  .isEqualTo(
                      SubtitleExtractionInputs.builder()
                          .snapshot(request.snapshot())
                          .extractionVersion(SubtitleExtractionVersion.TEXT_SUBTITLES)
                          .tracks(List.of())
                          .build()
                          .digest());
            });
  }

  @Test
  @DisplayName("Should defer without an attempt when no worker has free capacity")
  void shouldDeferWithoutAnAttemptWhenNoWorkerHasFreeCapacity() {
    extractor.freeCapacity(false);

    var result = execution.execute(request);

    assertThat(result).isEqualTo(new SubtitleExtractionResult.Deferred());
    assertThat(extractor.attempts()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should defer without reading a file when no worker is free for a media file whose stored"
          + " extraction read other inputs")
  void
      shouldDeferWithoutReadingAFileWhenNoWorkerIsFreeForAMediaFileWhoseStoredExtractionReadOtherInputs()
          throws IOException {
    extractions.publish(
        SubtitleExtractionFixture.extractedBuilder(mediaFileId)
            .snapshot(request.snapshot())
            .build());
    extractor.freeCapacity(false);
    var unreadable = new UnreadableDocumentStore();
    var reading = execution.toBuilder().store(unreadable).build();

    var result =
        reading.execute(
            request.toBuilder()
                .filepathUri(FilepathCodec.encode(symlinkLoopAt(folder.resolve("loop"))))
                .build());

    assertThat(result).isEqualTo(new SubtitleExtractionResult.Deferred());
  }

  @Test
  @DisplayName("Should defer and delete the attempt's files when no worker takes the attempt")
  void shouldDeferAndDeleteTheAttemptsFilesWhenNoWorkerTakesTheAttempt() {
    extractor.answerWith(
        attempt -> {
          write(attempt.folder());
          return Optional.empty();
        });

    var result = execution.execute(request);

    assertThat(result).isEqualTo(new SubtitleExtractionResult.Deferred());
    assertThat(store.open(extractor.attempts().getFirst().folder(), DOCUMENT)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should report the source changed without an attempt when the source changed after the"
          + " request")
  void shouldReportTheSourceChangedWithoutAnAttemptWhenTheSourceChangedAfterTheRequest()
      throws IOException {
    Files.writeString(source, "media bytes that changed");

    var result = execution.execute(request);

    assertThat(result).isEqualTo(new SubtitleExtractionResult.SourceChanged());
    assertThat(extractor.attempts()).isEmpty();
  }

  @Test
  @DisplayName("Should report the source changed without an attempt when the source is gone")
  void shouldReportTheSourceChangedWithoutAnAttemptWhenTheSourceIsGone() throws IOException {
    Files.delete(source);

    var result = execution.execute(request);

    assertThat(result).isEqualTo(new SubtitleExtractionResult.SourceChanged());
    assertThat(extractor.attempts()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should complete without an attempt when the stored outcome is of another source snapshot")
  void shouldCompleteWithoutAnAttemptWhenTheStoredOutcomeIsOfAnotherSourceSnapshot() {
    var result = execution.execute(request.toBuilder().snapshot(OTHER_SNAPSHOT).build());

    assertThat(result).isEqualTo(new SubtitleExtractionResult.Completed());
    assertThat(extractor.attempts()).isEmpty();
  }

  @Test
  @DisplayName("Should complete without an attempt when the media file has no stored outcome")
  void shouldCompleteWithoutAnAttemptWhenTheMediaFileHasNoStoredOutcome() {
    var result = execution.execute(request.toBuilder().mediaFileId(UUID.randomUUID()).build());

    assertThat(result).isEqualTo(new SubtitleExtractionResult.Completed());
    assertThat(extractor.attempts()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failedAttemptEnds")
  @DisplayName("Should fail with the attempt's reason and delete its files when the attempt fails")
  void shouldFailWithTheAttemptsReasonAndDeleteItsFilesWhenTheAttemptFails(
      SubtitleExtractionAttemptEnd end, SubtitleExtractionFailureReason reason) {
    extractor.answerWith(
        attempt -> {
          write(attempt.folder());
          return Optional.of(end);
        });

    var result = execution.execute(request);

    var attempt = extractor.attempts().getFirst();
    assertThat(result)
        .isEqualTo(
            new SubtitleExtractionResult.Failed(
                extractionOf(attempt)
                    .outcome(new SubtitleExtractionOutcome.Failed(reason))
                    .build()));
    assertThat(store.open(attempt.folder(), DOCUMENT)).isEmpty();
    assertThat(extractions.findCurrent(mediaFileId, request.snapshot())).isEmpty();
  }

  private static Stream<Arguments> failedAttemptEnds() {
    return Stream.of(
        arguments(
            new SubtitleExtractionAttemptEnd.Reported(
                new SubtitleExtractionOutcome.Failed(
                    SubtitleExtractionFailureReason.EXECUTION_FAILED)),
            SubtitleExtractionFailureReason.EXECUTION_FAILED),
        arguments(
            new SubtitleExtractionAttemptEnd.EndedWithoutReport(),
            SubtitleExtractionFailureReason.ENDED_WITHOUT_REPORT));
  }

  @Test
  @DisplayName(
      "Should complete and delete the attempt's files when the stored outcome changes during the"
          + " attempt")
  void shouldCompleteAndDeleteTheAttemptsFilesWhenTheStoredOutcomeChangesDuringTheAttempt() {
    extractor.answerWith(
        attempt -> {
          extractions.storeProbeOutcome(mediaFileId, OTHER_SNAPSHOT);
          return reportExtracted(attempt);
        });

    var result = execution.execute(request);

    assertThat(result).isEqualTo(new SubtitleExtractionResult.Completed());
    assertThat(store.open(extractor.attempts().getFirst().folder(), DOCUMENT)).isEmpty();
    assertThat(extractions.findCurrent(mediaFileId, request.snapshot())).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("probeChangesDuringTheAttempt")
  @DisplayName(
      "Should store nothing and delete the attempt's files when the stored probe outcome changes"
          + " during the attempt")
  void shouldStoreNothingAndDeleteTheAttemptsFilesWhenTheStoredProbeOutcomeChangesDuringTheAttempt(
      ProbeChange change, SubtitleExtractionResult expected) {
    extractor.answerWith(
        attempt -> {
          change.apply(outcomes, request);
          return reportExtracted(attempt);
        });

    var result = execution.execute(request);

    assertThat(result).isEqualTo(expected);
    assertThat(store.open(extractor.attempts().getFirst().folder(), DOCUMENT)).isEmpty();
    assertThat(extractions.findCurrent(mediaFileId, request.snapshot())).isEmpty();
  }

  private static Stream<Arguments> probeChangesDuringTheAttempt() {
    return Stream.of(
        arguments(
            named(
                "the media file is deleted",
                (ProbeChange) (outcomes, file) -> outcomes.deleteMediaFile(file.mediaFileId())),
            new SubtitleExtractionResult.Completed()),
        arguments(
            named(
                "the probe fails",
                (ProbeChange)
                    (outcomes, file) ->
                        outcomes.publish(probeFailed(file.mediaFileId(), file.snapshot()))),
            new SubtitleExtractionResult.Completed()),
        arguments(
            named("the stream's language changes", (ProbeChange) relabelTheStreamFrench()),
            new SubtitleExtractionResult.InputsChanged()));
  }

  @Test
  @DisplayName(
      "Should report the inputs changed instead of a failure when the stored probe outcome changes"
          + " during a failed attempt")
  void
      shouldReportTheInputsChangedInsteadOfAFailureWhenTheStoredProbeOutcomeChangesDuringAFailedAttempt() {
    extractor.answerWith(
        attempt -> {
          relabelTheStreamFrench().apply(outcomes, request);
          return Optional.of(new SubtitleExtractionAttemptEnd.EndedWithoutReport());
        });

    var result = execution.execute(request);

    assertThat(result).isEqualTo(new SubtitleExtractionResult.InputsChanged());
  }

  private static ProbeChange relabelTheStreamFrench() {
    return (outcomes, file) ->
        outcomes.publish(
            probedWith(file.mediaFileId(), file.snapshot(), subtitleStream(2, "subrip", "fre")));
  }

  @Test
  @DisplayName(
      "Should store nothing and report the inputs changed when a subtitle file beside the media"
          + " file changes during the attempt")
  void shouldStoreNothingAndReportTheInputsChangedWhenASubtitleFileChangesDuringTheAttempt()
      throws IOException {
    var subtitleFile = folder.resolve("movie.en.srt");
    Files.writeString(subtitleFile, "1\n00:00:01,000 --> 00:00:02,000\nA line\n");
    extractor.answerWith(
        attempt -> {
          writeFile(subtitleFile, "1\n00:00:01,000 --> 00:00:02,000\nA line that changed\n");
          return reportExtracted(attempt);
        });

    var result = execution.execute(request);

    assertThat(result).isEqualTo(new SubtitleExtractionResult.InputsChanged());
    assertThat(extractor.attempts().getFirst().inputs().tracks()).hasSize(2);
    assertThat(extractions.findCurrent(mediaFileId, request.snapshot())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should report the source changed without storing and delete the attempt's files when the"
          + " source changes during the attempt")
  void
      shouldReportTheSourceChangedWithoutStoringAndDeleteTheAttemptsFilesWhenTheSourceChangesDuringTheAttempt() {
    extractor.answerWith(
        attempt -> {
          writeSource("media bytes that changed");
          return reportExtracted(attempt);
        });

    var result = execution.execute(request);

    assertThat(result).isEqualTo(new SubtitleExtractionResult.SourceChanged());
    assertThat(store.open(extractor.attempts().getFirst().folder(), DOCUMENT)).isEmpty();
    assertThat(extractions.findCurrent(mediaFileId, request.snapshot())).isEmpty();
  }

  @Test
  @DisplayName("Should fail with an I/O error when the source cannot be read")
  void shouldFailWithAnIoErrorWhenTheSourceCannotBeRead() throws IOException {
    var unreadable =
        request.toBuilder()
            .filepathUri(FilepathCodec.encode(symlinkLoopAt(folder.resolve("loop"))))
            .build();

    assertThatThrownBy(() -> execution.execute(unreadable))
        .isInstanceOf(UncheckedIOException.class);
    assertThat(extractor.attempts()).isEmpty();
  }

  @Test
  @DisplayName("Should delete the attempt's files when taking the attempt throws")
  void shouldDeleteTheAttemptsFilesWhenTakingTheAttemptThrows() {
    extractor.answerWith(
        attempt -> {
          write(attempt.folder());
          throw new IllegalStateException("The worker session ended");
        });

    assertThatThrownBy(() -> execution.execute(request)).isInstanceOf(IllegalStateException.class);
    assertThat(store.open(extractor.attempts().getFirst().folder(), DOCUMENT)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should delete the attempt's files when the source cannot be read after the attempt reports")
  void shouldDeleteTheAttemptsFilesWhenTheSourceCannotBeReadAfterTheAttemptReports() {
    extractor.answerWith(
        attempt -> {
          replaceSourceWithASymlinkLoop();
          return reportExtracted(attempt);
        });

    assertThatThrownBy(() -> execution.execute(request)).isInstanceOf(UncheckedIOException.class);
    assertThat(store.open(extractor.attempts().getFirst().folder(), DOCUMENT)).isEmpty();
  }

  @Test
  @DisplayName("Should delete the attempt's files when storing the reported extraction throws")
  void shouldDeleteTheAttemptsFilesWhenStoringTheReportedExtractionThrows() {
    extractor.answerWith(this::reportExtracted);
    var failing =
        execution.toBuilder()
            .repository(
                new FakeSubtitleExtractionRepository() {
                  @Override
                  public boolean publish(SubtitleExtraction extraction) {
                    throw new IllegalStateException("The database refused the connection");
                  }
                })
            .build();

    assertThatThrownBy(() -> failing.execute(request)).isInstanceOf(IllegalStateException.class);
    assertThat(store.open(extractor.attempts().getFirst().folder(), DOCUMENT)).isEmpty();
  }

  // Reading this path's attributes fails with an I/O error other than a missing file.
  private Path symlinkLoopAt(Path path) throws IOException {
    var other = path.resolveSibling(path.getFileName() + "-other");
    return Files.createSymbolicLink(path, Files.createSymbolicLink(other, path));
  }

  private void replaceSourceWithASymlinkLoop() {
    try {
      Files.delete(source);
      symlinkLoopAt(source);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void storeProbeOutcome(UUID id, StreamInfo... streams) {
    outcomes.publish(probedWith(id, request.snapshot(), streams));
    extractions.storeProbeOutcome(id, request.snapshot());
  }

  private SubtitleExtraction.SubtitleExtractionBuilder extractionOf(
      SubtitleExtractionAttempt attempt) {
    return SubtitleExtraction.builder()
        .mediaFileId(attempt.mediaFileId())
        .attemptId(attempt.attemptId())
        .snapshot(request.snapshot())
        .extractionVersion(SubtitleExtractionVersion.TEXT_SUBTITLES)
        .inputsDigest(attempt.inputs().digest());
  }

  // Writes the attempt's WebVTT document, as a report does, and reports every track extracted.
  private Optional<SubtitleExtractionAttemptEnd> reportExtracted(
      SubtitleExtractionAttempt attempt) {
    write(attempt.folder());
    return Optional.of(new SubtitleExtractionAttemptEnd.Reported(everyTrackExtracted(attempt)));
  }

  private void write(SubtitleAttemptFolder attemptFolder) {
    try (var document = store.create(attemptFolder, DOCUMENT)) {
      document.write("WEBVTT\n".getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void writeSource(String content) {
    writeFile(source, content);
  }

  private static void writeFile(Path file, String content) {
    try {
      Files.writeString(file, content);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static SourceFileSnapshot snapshotOf(Path path) throws IOException {
    return SourceFileSnapshot.of(Files.readAttributes(path, BasicFileAttributes.class));
  }

  /** Changes the media file's stored probe outcome while an attempt runs. */
  @FunctionalInterface
  private interface ProbeChange {

    void apply(FakeMediaFileContainerInfoRepository outcomes, SubtitleExtractionTaskRequest file);
  }

  /** Fails the test on any file access, so a test shows that a path reads no stored file. */
  private static final class UnreadableDocumentStore extends SubtitleDocumentStore {

    private UnreadableDocumentStore() {
      super(
          new SubtitleProperties("/unreadable", Duration.ofHours(1)),
          new FakeServerSettingsRepository());
    }

    @Override
    public OutputStream create(SubtitleAttemptFolder folder, SubtitleAttemptFile file) {
      throw new AssertionError("The execution created " + file);
    }

    @Override
    public Optional<InputStream> open(SubtitleAttemptFolder folder, SubtitleAttemptFile file) {
      throw new AssertionError("The execution opened " + file);
    }

    @Override
    public boolean holdsEveryFile(SubtitleExtraction extraction) {
      throw new AssertionError("The execution looked for the stored extraction's files");
    }

    @Override
    public void deleteAttempt(SubtitleAttemptFolder folder) {
      throw new AssertionError("The execution deleted " + folder);
    }
  }
}
