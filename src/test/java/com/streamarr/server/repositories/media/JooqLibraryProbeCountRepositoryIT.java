package com.streamarr.server.repositories.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.ChapterKnowledge;
import com.streamarr.server.domain.streaming.ChosenVideoStream;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.task.LibraryProbeCounts;
import com.streamarr.server.domain.task.ProbeAttemptFailure;
import com.streamarr.server.domain.task.ProbeInputs;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.repositories.LibraryRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@Tag("IntegrationTest")
@DisplayName("Library probe count repository")
class JooqLibraryProbeCountRepositoryIT extends AbstractIntegrationTest {

  private static final int EARLIER_VERSION = ProbeVersion.CURRENT - 1;
  private static final SourceFileSnapshot SNAPSHOT =
      new SourceFileSnapshot(1234, Instant.parse("2026-12-01T12:00:00Z"));
  private static final SourceFileSnapshot CHANGED_SNAPSHOT =
      new SourceFileSnapshot(5678, Instant.parse("2026-12-02T12:00:00Z"));
  private static final ProbeOutcome SUCCESS =
      ProbeOutcome.Success.builder()
          .container(
              ProbeContainer.builder().chapters(new ChapterKnowledge.Known(List.of())).build())
          .streams(
              List.of(
                  StreamInfo.builder()
                      .index(0)
                      .codecType("video")
                      .codec(Optional.of("h264"))
                      .videoProperties(
                          Optional.of(
                              VideoPlaybackFactsFixture.h264HighPropertiesBuilder().build()))
                      .build()))
          .keyframes(new KeyframeKnowledge.NotReported())
          .chosenVideoStream(
              Optional.of(
                  new ChosenVideoStream(
                      0,
                      VideoPlaybackFactsFixture.declaredRateRule(
                          VideoPlaybackFactsFixture.FILM_RATE))))
          .streamTitlesOmitted(Optional.of(false))
          .build();

  @Autowired private LibraryProbeCountRepository probeCounts;
  @Autowired private LibraryRepository libraries;
  @Autowired private MediaFileRepository mediaFiles;
  @Autowired private MediaFileContainerInfoRepository outcomes;

  private final List<MediaFile> createdFiles = new ArrayList<>();
  private final List<Library> createdLibraries = new ArrayList<>();

  @AfterEach
  void removeLibraries() {
    mediaFiles.deleteAll(createdFiles);
    libraries.deleteAll(createdLibraries);
  }

  @Test
  @DisplayName(
      "Should count each requested probe as saved, failed or pending when the library has files in"
          + " each state")
  void shouldCountEachRequestedProbeAsSavedFailedOrPendingWhenTheLibraryHasFilesInEachState() {
    var library = createLibrary();
    var probed = createMediaFile(library);
    request(probed, SNAPSHOT);
    publish(probed, ProbeVersion.CURRENT, SUCCESS);
    var invalid = createMediaFile(library);
    request(invalid, SNAPSHOT);
    publish(invalid, ProbeVersion.CURRENT);
    var failed = createMediaFile(library);
    request(failed, SNAPSHOT);
    fail(failed);
    request(createMediaFile(library), SNAPSHOT);
    request(createMediaFile(library), SNAPSHOT);
    var changed = createMediaFile(library);
    request(changed, SNAPSHOT);
    publish(changed, ProbeVersion.CURRENT);
    request(changed, CHANGED_SNAPSHOT);
    createMediaFile(library);
    request(createMediaFile(createLibrary()), SNAPSHOT);

    assertThat(probeCounts.countProbes(library.getId()))
        .isEqualTo(LibraryProbeCounts.builder().saved(2).failed(1).pending(3).build());
  }

  @Test
  @DisplayName(
      "Should count a result from a newer probe version as saved when the request names the same"
          + " source")
  void shouldCountAResultFromANewerProbeVersionAsSavedWhenTheRequestNamesTheSameSource() {
    var library = createLibrary();
    var file = createMediaFile(library);
    request(file, SNAPSHOT);
    publish(file, ProbeVersion.CURRENT);
    request(file, new ProbeInputs(SNAPSHOT, EARLIER_VERSION));

    assertThat(probeCounts.countProbes(library.getId()))
        .isEqualTo(LibraryProbeCounts.builder().saved(1).build());
  }

  @Test
  @DisplayName(
      "Should count a result from an earlier probe version as pending when the request names the"
          + " same source")
  void shouldCountAResultFromAnEarlierProbeVersionAsPendingWhenTheRequestNamesTheSameSource() {
    var library = createLibrary();
    var file = createMediaFile(library);
    request(file, new ProbeInputs(SNAPSHOT, EARLIER_VERSION));
    publish(file, EARLIER_VERSION);
    request(file, SNAPSHOT);

    assertThat(probeCounts.countProbes(library.getId()))
        .isEqualTo(LibraryProbeCounts.builder().pending(1).build());
  }

  @Test
  @DisplayName("Should count no probes when the library is unknown")
  void shouldCountNoProbesWhenTheLibraryIsUnknown() {
    assertThat(probeCounts.countProbes(UUID.randomUUID()))
        .isEqualTo(LibraryProbeCounts.builder().build());
  }

  private void request(MediaFile file, SourceFileSnapshot snapshot) {
    request(file, new ProbeInputs(snapshot, ProbeVersion.CURRENT));
  }

  private void request(MediaFile file, ProbeInputs inputs) {
    assertThat(outcomes.trySaveProbeRequest(file.getId(), inputs)).isTrue();
  }

  private void publish(MediaFile file, int probeVersion) {
    publish(file, probeVersion, new ProbeOutcome.Failure(ProbeError.INVALID_MEDIA));
  }

  private void publish(MediaFile file, int probeVersion, ProbeOutcome outcome) {
    assertThat(
            outcomes.publish(
                ProbePublication.builder()
                    .mediaFileId(file.getId())
                    .snapshot(SNAPSHOT)
                    .probeVersion(probeVersion)
                    .outcome(outcome)
                    .build()))
        .isTrue();
  }

  private void fail(MediaFile file) {
    assertThat(
            outcomes.trySaveProbeFailure(
                file.getId(),
                new ProbeInputs(SNAPSHOT, ProbeVersion.CURRENT),
                ProbeAttemptFailure.builder()
                    .reason(ItemFailureReason.SOURCE_INACCESSIBLE)
                    .detail("Worker could not read the source")
                    .failedAt(Instant.parse("2026-12-01T13:00:00Z"))
                    .build()))
        .isTrue();
  }

  private Library createLibrary() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    createdLibraries.add(library);
    return library;
  }

  private MediaFile createMediaFile(Library library) {
    var file =
        mediaFiles.saveAndFlush(
            MediaFile.builder()
                .libraryId(library.getId())
                .status(MediaFileStatus.MATCHED)
                .filename("progress.mkv")
                .filepathUri("file:///library/" + UUID.randomUUID() + ".mkv")
                .size(SNAPSHOT.size())
                .build());
    createdFiles.add(file);
    return file;
  }
}
