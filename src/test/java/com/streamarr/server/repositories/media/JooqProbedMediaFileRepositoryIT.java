package com.streamarr.server.repositories.media;

import static com.streamarr.server.fixtures.SubtitleProbeFixture.probeFailed;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.probedWith;
import static com.streamarr.server.support.PostgresUuidOrder.ORDER;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbedMediaFile;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.LibraryRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@Tag("IntegrationTest")
@DisplayName("Probed Media File Repository Integration Tests")
class JooqProbedMediaFileRepositoryIT extends AbstractIntegrationTest {

  private static final SourceFileSnapshot SNAPSHOT = new SourceFileSnapshot(3, Instant.EPOCH);
  private static final Comparator<ProbedMediaFile> ID_ORDER =
      Comparator.comparing(ProbedMediaFile::mediaFileId, ORDER);

  @Autowired private ProbedMediaFileRepository repository;
  @Autowired private MediaFileContainerInfoRepository outcomes;
  @Autowired private MediaFileRepository mediaFiles;
  @Autowired private LibraryRepository libraries;

  private final List<MediaFile> createdFiles = new ArrayList<>();
  private Library library;

  @BeforeEach
  void createLibrary() {
    library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
  }

  @AfterEach
  void removeFilesAndLibrary() {
    mediaFiles.deleteAll(createdFiles);
    libraries.deleteById(library.getId());
  }

  @Test
  @DisplayName(
      "Should list only the files with a successful probe outcome, in id order, when files with"
          + " other outcomes exist")
  void shouldListOnlyTheFilesWithASuccessfulProbeOutcomeInIdOrderWhenFilesWithOtherOutcomesExist() {
    var probed = Stream.of(probedFile(), probedFile(), probedFile()).sorted(ID_ORDER).toList();
    var failed = savedFile();
    assertThat(outcomes.publish(probeFailed(failed.getId(), SNAPSHOT))).isTrue();
    var unprobed = savedFile();
    var created =
        Set.of(
            probed.get(0).mediaFileId(),
            probed.get(1).mediaFileId(),
            probed.get(2).mediaFileId(),
            failed.getId(),
            unprobed.getId());

    var page = repository.findPageAfter(new UUID(0, 0), Integer.MAX_VALUE);

    assertThat(page).isSortedAccordingTo(ID_ORDER);
    assertThat(page)
        .filteredOn(file -> created.contains(file.mediaFileId()))
        .containsExactlyElementsOf(probed);
  }

  @Test
  @DisplayName("Should list the first file after the bound when the page holds only one file")
  void shouldListTheFirstFileAfterTheBoundWhenThePageHoldsOnlyOneFile() {
    var probed = Stream.of(probedFile(), probedFile(), probedFile()).sorted(ID_ORDER).toList();
    var bound = probed.getFirst().mediaFileId();

    var page = repository.findPageAfter(bound, 1);

    // Files of other tests may lie between the bound and the next file of this test.
    assertThat(page)
        .singleElement()
        .satisfies(
            file -> {
              assertThat(ORDER.compare(file.mediaFileId(), bound)).isPositive();
              assertThat(ID_ORDER.compare(file, probed.get(1))).isNotPositive();
            });
  }

  private ProbedMediaFile probedFile() {
    var file = savedFile();
    assertThat(outcomes.publish(probedWith(file.getId(), SNAPSHOT))).isTrue();
    return new ProbedMediaFile(file.getId(), file.getFilepathUri());
  }

  private MediaFile savedFile() {
    var file =
        mediaFiles.saveAndFlush(
            MediaFile.builder()
                .libraryId(library.getId())
                .status(MediaFileStatus.MATCHED)
                .filename(UUID.randomUUID() + ".mkv")
                .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv")
                .build());
    createdFiles.add(file);
    return file;
  }
}
