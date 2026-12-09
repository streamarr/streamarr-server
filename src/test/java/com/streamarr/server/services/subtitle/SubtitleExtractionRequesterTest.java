package com.streamarr.server.services.subtitle;

import static com.streamarr.server.fixtures.SubtitleExtractionFixture.SNAPSHOT;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.probeFailed;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.probedWith;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.probedWithVideo;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.subtitleStream;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeSubtitleExtractionRepository;
import com.streamarr.server.fakes.FakeSubtitleExtractionScheduler;
import com.streamarr.server.fakes.FakeSubtitleExtractionScheduler.Scheduled;
import com.streamarr.server.fixtures.SubtitleExtractionFixture;
import com.streamarr.server.fixtures.SubtitleProbeFixture;
import com.streamarr.server.properties.SubtitleProperties;
import com.streamarr.server.services.probe.PersistedProbeReader;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("UnitTest")
@DisplayName("Subtitle extraction requester")
class SubtitleExtractionRequesterTest {

  private static final String FILEPATH_URI = "file:///library/Movie%20(2026)/Movie%20(2026).mkv";

  private final UUID mediaFileId = UUID.randomUUID();
  private final FakeMediaFileContainerInfoRepository outcomes =
      new FakeMediaFileContainerInfoRepository();
  private final FakeSubtitleExtractionRepository extractions =
      new FakeSubtitleExtractionRepository();
  private final FakeSubtitleExtractionScheduler scheduler = new FakeSubtitleExtractionScheduler();
  private final SubtitleExtractionInputsReader inputs =
      new SubtitleExtractionInputsReader(
          new PersistedProbeReader(outcomes), FileSystems.getDefault());
  private final FakeServerSettingsRepository serverSettings = new FakeServerSettingsRepository();
  @TempDir private Path storagePath;
  private SubtitleDocumentStore store;
  private SubtitleExtractionRequester requester;

  @BeforeEach
  void setUp() {
    store =
        new SubtitleDocumentStore(
            new SubtitleProperties(storagePath.toString(), Duration.ofHours(1)), serverSettings);
    requester =
        SubtitleExtractionRequester.builder()
            .inputs(inputs)
            .extractions(
                new SubtitleExtractionReader(extractions, store, new SimpleMeterRegistry()))
            .requests(scheduler)
            .build();
  }

  @Test
  @DisplayName(
      "Should schedule the extraction at the requested priority when a stored outcome has no"
          + " stored extraction")
  void shouldScheduleTheExtractionAtTheRequestedPriorityWhenAStoredOutcomeHasNoStoredExtraction() {
    storeOutcomeWithASubRipStream();

    var needed =
        requester.requestIfNeeded(mediaFileId, FILEPATH_URI, SubtitleExtractionPriority.PROBED);

    assertThat(needed).isTrue();
    assertThat(scheduler.scheduledFor(mediaFileId))
        .contains(new Scheduled(requestOfTheStoredSnapshot(), SubtitleExtractionPriority.PROBED));
  }

  @Test
  @DisplayName(
      "Should schedule the extraction when the stored extraction of the snapshot read other"
          + " inputs")
  void shouldScheduleTheExtractionWhenTheStoredExtractionOfTheSnapshotReadOtherInputs() {
    storeOutcomeWithASubRipStream();
    storeExtractionWithDigest("the digest of the inputs before a same-snapshot probe");

    requester.requestIfNeeded(mediaFileId, FILEPATH_URI, SubtitleExtractionPriority.PROBED);

    assertThat(scheduler.scheduledFor(mediaFileId))
        .contains(new Scheduled(requestOfTheStoredSnapshot(), SubtitleExtractionPriority.PROBED));
  }

  @Test
  @DisplayName(
      "Should schedule the extraction once more when a new probe of the snapshot finds caption"
          + " data that the stored extraction did not read")
  void
      shouldScheduleTheExtractionOnceMoreWhenANewProbeFindsCaptionDataThatTheStoredOneDidNotRead() {
    storeOutcomeWithASubRipStream();
    storeExtractionWithDigest(inputs.inputsOf(mediaFileId, FILEPATH_URI).orElseThrow().digest());
    outcomes.publish(
        probedWithVideo(
                mediaFileId,
                SubtitleProbeFixture.VIDEO.toBuilder().captionData(Presence.PRESENT).build(),
                subtitleStream(2, "subrip", "eng"))
            .build());

    var neededForTheCaptions =
        requester.requestIfNeeded(mediaFileId, FILEPATH_URI, SubtitleExtractionPriority.PROBED);
    storeExtractionWithDigest(inputs.inputsOf(mediaFileId, FILEPATH_URI).orElseThrow().digest());
    var neededOnceTheyAreExtracted =
        requester.requestIfNeeded(mediaFileId, FILEPATH_URI, SubtitleExtractionPriority.PROBED);

    assertThat(neededForTheCaptions).isTrue();
    assertThat(neededOnceTheyAreExtracted).isFalse();
    assertThat(scheduler.scheduledFor(mediaFileId))
        .contains(new Scheduled(requestOfTheStoredSnapshot(), SubtitleExtractionPriority.PROBED));
  }

  @Test
  @DisplayName("Should schedule nothing when the stored extraction read the current inputs")
  void shouldScheduleNothingWhenTheStoredExtractionReadTheCurrentInputs() {
    storeOutcomeWithASubRipStream();
    storeExtractionWithDigest(inputs.inputsOf(mediaFileId, FILEPATH_URI).orElseThrow().digest());

    var needed =
        requester.requestIfNeeded(
            mediaFileId, FILEPATH_URI, SubtitleExtractionPriority.STREAM_SESSION);

    assertThat(needed).isFalse();
    assertThat(scheduler.scheduledFor(mediaFileId)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should schedule the extraction and drop the stored one when a file of the stored extraction"
          + " of the current inputs is missing")
  void shouldScheduleTheExtractionWhenAFileOfTheStoredExtractionOfTheCurrentInputsIsMissing() {
    storeOutcomeWithASubRipStream();
    assertThat(extractions.publish(extractionOfTheCurrentInputs())).isTrue();

    var needed =
        requester.requestIfNeeded(
            mediaFileId, FILEPATH_URI, SubtitleExtractionPriority.STREAM_SESSION);

    assertThat(needed).isTrue();
    assertThat(scheduler.scheduledFor(mediaFileId))
        .contains(
            new Scheduled(requestOfTheStoredSnapshot(), SubtitleExtractionPriority.STREAM_SESSION));
    assertThat(extractions.findCurrent(mediaFileId, SNAPSHOT)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should schedule nothing when every file of the stored extraction of the current inputs is on"
          + " disk")
  void shouldScheduleNothingWhenEveryFileOfTheStoredExtractionOfTheCurrentInputsIsOnDisk()
      throws IOException {
    storeOutcomeWithASubRipStream();
    var extraction = extractionOfTheCurrentInputs();
    assertThat(extractions.publish(extraction)).isTrue();
    var folder = new SubtitleAttemptFolder(mediaFileId, extraction.attemptId());
    try (var document = store.create(folder, new SubtitleAttemptFile.WebVttDocument(0))) {
      document.write("WEBVTT\n".getBytes(StandardCharsets.UTF_8));
    }

    var needed =
        requester.requestIfNeeded(
            mediaFileId, FILEPATH_URI, SubtitleExtractionPriority.STREAM_SESSION);

    assertThat(needed).isFalse();
    assertThat(scheduler.scheduledFor(mediaFileId)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should schedule nothing and keep the stored extraction when the store cannot check its"
          + " files")
  void shouldScheduleNothingAndKeepTheStoredExtractionWhenTheStoreCannotCheckItsFiles()
      throws IOException {
    storeOutcomeWithASubRipStream();
    var extraction = extractionOfTheCurrentInputs();
    assertThat(extractions.publish(extraction)).isTrue();
    var mediaFileFolder =
        Files.createDirectories(storagePath.resolve(serverSettings.databaseId().toString()))
            .resolve(mediaFileId.toString());
    Files.createSymbolicLink(mediaFileFolder, mediaFileFolder.getFileName());

    var needed =
        requester.requestIfNeeded(
            mediaFileId, FILEPATH_URI, SubtitleExtractionPriority.STREAM_SESSION);

    assertThat(needed).isFalse();
    assertThat(scheduler.scheduledFor(mediaFileId)).isEmpty();
    assertThat(extractions.findCurrent(mediaFileId, SNAPSHOT)).contains(extraction);
  }

  @Test
  @DisplayName("Should schedule nothing when the stored outcome is a failed probe")
  void shouldScheduleNothingWhenTheStoredOutcomeIsAFailedProbe() {
    outcomes.publish(probeFailed(mediaFileId, SNAPSHOT));

    var needed =
        requester.requestIfNeeded(mediaFileId, FILEPATH_URI, SubtitleExtractionPriority.BACKFILL);

    assertThat(needed).isFalse();
    assertThat(scheduler.scheduledFor(mediaFileId)).isEmpty();
  }

  private void storeOutcomeWithASubRipStream() {
    outcomes.publish(probedWith(mediaFileId, SNAPSHOT, subtitleStream(2, "subrip", "eng")));
    extractions.storeProbeOutcome(mediaFileId, SNAPSHOT);
  }

  private void storeExtractionWithDigest(String inputsDigest) {
    assertThat(
            extractions.publish(
                SubtitleExtractionFixture.withoutTracksBuilder(mediaFileId)
                    .inputsDigest(inputsDigest)
                    .build()))
        .isTrue();
  }

  // The stored outcome's one SubRip stream, extracted to a WebVTT document of one cue.
  private SubtitleExtraction extractionOfTheCurrentInputs() {
    var current = inputs.inputsOf(mediaFileId, FILEPATH_URI).orElseThrow();
    var results =
        current.tracks().stream()
            .map(
                track ->
                    new SubtitleTrackResult(
                        track, SubtitleTrackOutcome.Extracted.builder().cueCount(1).build()))
            .toList();
    return SubtitleExtraction.builder()
        .mediaFileId(mediaFileId)
        .attemptId(UUID.randomUUID())
        .snapshot(SNAPSHOT)
        .extractionVersion(current.extractionVersion())
        .inputsDigest(current.digest())
        .outcome(new SubtitleExtractionOutcome.Extracted(results, List.of()))
        .build();
  }

  private SubtitleExtractionTaskRequest requestOfTheStoredSnapshot() {
    return SubtitleExtractionTaskRequest.builder()
        .mediaFileId(mediaFileId)
        .filepathUri(FILEPATH_URI)
        .snapshot(SNAPSHOT)
        .build();
  }
}
