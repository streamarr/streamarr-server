package com.streamarr.server.repositories;

import static com.streamarr.server.jooq.generated.tables.MediaFile.MEDIA_FILE;
import static com.streamarr.server.jooq.generated.tables.MediaFileContainerInfo.MEDIA_FILE_CONTAINER_INFO;
import static com.streamarr.server.jooq.generated.tables.MediaFileStreamInfo.MEDIA_FILE_STREAM_INFO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.PersistedProbeOutcome;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.jooq.generated.tables.records.MediaFileContainerInfoRecord;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.probe.PersistedProbeReader;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Transactional;

@Tag("IntegrationTest")
@DisplayName("Persisted media file probe outcomes")
class MediaFileContainerInfoRepositoryIT extends AbstractIntegrationTest {

  @Autowired private MediaFileContainerInfoRepository repository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private DSLContext dsl;
  @Autowired private PersistedProbeReader reader;

  @Test
  @DisplayName("Should return no outcome when the file has not been probed")
  void shouldReturnNoOutcomeWhenFileHasNotBeenProbed() {
    assertThat(reader.find(UUID.randomUUID())).isEmpty();
  }

  @Test
  @Transactional
  @DisplayName("Should retain the exact source snapshot and version when reading a probe outcome")
  void shouldRetainExactSourceSnapshotAndVersionWhenReadingProbeOutcome() {
    var file = createMediaFile();
    var snapshot = new SourceFileSnapshot(1234, Instant.parse("2026-09-10T10:00:00.999999999Z"));
    var row = outcomeRow(file.getId());
    row.setSourceModifiedEpochSecond(snapshot.modifiedAt().getEpochSecond());
    row.setSourceModifiedNanos(snapshot.modifiedAt().getNano());
    dsl.executeInsert(row);

    assertThat(repository.findByMediaFileId(file.getId()))
        .hasValueSatisfying(outcome -> {
          assertThat(outcome.snapshot()).isEqualTo(snapshot);
          assertThat(outcome.probeVersion()).isEqualTo(1);
        });
  }

  private MediaFile createMediaFile() {
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    return mediaFileRepository.saveAndFlush(
        MediaFile.builder()
            .libraryId(library.getId())
            .status(MediaFileStatus.MATCHED)
            .filename("probe.mkv")
            .filepathUri("file:///library/" + UUID.randomUUID() + ".mkv")
            .size(1234)
            .build());
  }

  @Test
  @Transactional
  @DisplayName("Should retain container properties when reading a successful outcome")
  void shouldRetainContainerPropertiesWhenReadingSuccessfulOutcome() {
    var file = createMediaFile();
    var container =
        ProbeContainer.builder()
            .format(Optional.of("matroska,webm"))
            .duration(Optional.of(Duration.ofSeconds(123, 999999999)))
            .bitrate(OptionalLong.of(1234567))
            .build();
    var row = outcomeRow(file.getId());
    row.setFormat("matroska,webm");
    row.setDurationSeconds(123L);
    row.setDurationNanos(999_999_999);
    row.setTotalBitrate(1_234_567L);
    dsl.executeInsert(row);

    assertThat(repository.findByMediaFileId(file.getId()))
        .hasValueSatisfying(stored ->
            assertThat(stored.outcome())
                .isInstanceOfSatisfying(
                    ProbeOutcome.Success.class,
                    success -> assertThat(success.container()).isEqualTo(container)));
  }

  @Test
  @Transactional
  @DisplayName("Should keep a media file matched when its probe ended in a terminal error")
  void shouldKeepMediaFileMatchedWhenItsProbeEndedInTerminalError() {
    var file = createMediaFile();
    dsl.executeInsert(failureRow(file.getId(), ProbeError.INVALID_MEDIA));

    assertThat(repository.findByMediaFileId(file.getId()))
        .hasValueSatisfying(stored ->
            assertThat(stored.outcome())
                .isEqualTo(new ProbeOutcome.Failure(ProbeError.INVALID_MEDIA)));
    assertThat(dsl.fetchValue(MEDIA_FILE.STATUS, MEDIA_FILE.ID.eq(file.getId())))
        .hasToString(MediaFileStatus.MATCHED.name());
  }

  @Test
  @Transactional
  @DisplayName("Should reject container properties when a terminal error is recorded")
  void shouldRejectContainerPropertiesWhenTerminalErrorIsRecorded() {
    var file = createMediaFile();
    var row = failureRow(file.getId(), ProbeError.INVALID_MEDIA);
    row.setFormat("matroska");

    assertThatThrownBy(() -> dsl.executeInsert(row))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  @Transactional
  @DisplayName("Should find a terminal failure when the probe reader reads a failed outcome")
  void shouldFindTerminalFailureWhenProbeReaderReadsFailedOutcome() {
    var file = createMediaFile();
    var snapshot = new SourceFileSnapshot(1234, Instant.EPOCH);
    dsl.executeInsert(failureRow(file.getId(), ProbeError.NO_VIDEO_STREAM));

    assertThat(reader.find(file.getId()))
        .contains(
            new PersistedProbeOutcome(
                snapshot, 1, new ProbeOutcome.Failure(ProbeError.NO_VIDEO_STREAM)));
  }

  @Test
  @Transactional
  @DisplayName("Should leave a future probe version unread when its interpretation is unknown")
  void shouldLeaveFutureProbeVersionUnreadWhenItsInterpretationIsUnknown() {
    var file = createMediaFile();
    var row = failureRow(file.getId(), ProbeError.NO_VIDEO_STREAM);
    row.setProbeVersion(ProbeVersion.CURRENT + 1);
    dsl.executeInsert(row);

    assertThat(reader.find(file.getId())).isEmpty();
    assertThat(repository.findByMediaFileId(file.getId())).isPresent();
  }

  @ParameterizedTest
  @CsvSource({"-1, 0, 1", "1234, -1, 1", "1234, 1000000000, 1", "1234, 0, 0"})
  @Transactional
  @DisplayName("Should reject an outcome when its snapshot or version is invalid")
  void shouldRejectOutcomeWhenItsSnapshotOrVersionIsInvalid(long size, int nanos, int version) {
    var file = createMediaFile();
    var row = outcomeRow(file.getId());
    row.setSourceSize(size);
    row.setSourceModifiedNanos(nanos);
    row.setProbeVersion(version);

    assertThatThrownBy(() -> dsl.executeInsert(row))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  @Transactional
  @DisplayName("Should reject an outcome when its media file does not exist")
  void shouldRejectOutcomeWhenMediaFileDoesNotExist() {
    var row = outcomeRow(UUID.randomUUID());

    assertThatThrownBy(() -> dsl.executeInsert(row))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  @Transactional
  @DisplayName(
      "Should remove streams and make playback data unavailable when a migration invalidates an outcome")
  void shouldRemoveStreamsAndMakePlaybackDataUnavailableWhenMigrationInvalidatesOutcome() {
    var file = createMediaFile();
    dsl.executeInsert(outcomeRow(file.getId()));
    var stream = dsl.newRecord(MEDIA_FILE_STREAM_INFO);
    stream.setMediaFileId(file.getId());
    stream.setStreamIndex(0);
    stream.setCodecType("video");
    stream.setCodec("h264");
    stream.setIsDefault(false);
    stream.setIsForced(false);
    dsl.executeInsert(stream);

    dsl.deleteFrom(MEDIA_FILE_CONTAINER_INFO)
        .where(MEDIA_FILE_CONTAINER_INFO.MEDIA_FILE_ID.eq(file.getId()))
        .execute();

    assertThat(reader.find(file.getId())).isEmpty();
    assertThat(
            dsl.fetchCount(
                MEDIA_FILE_STREAM_INFO, MEDIA_FILE_STREAM_INFO.MEDIA_FILE_ID.eq(file.getId())))
        .isZero();
  }

  private MediaFileContainerInfoRecord outcomeRow(UUID mediaFileId) {
    var row = dsl.newRecord(MEDIA_FILE_CONTAINER_INFO);
    row.setMediaFileId(mediaFileId);
    row.setSourceSize(1234L);
    row.setSourceModifiedEpochSecond(0L);
    row.setSourceModifiedNanos(0);
    row.setProbeVersion(1);
    return row;
  }

  private MediaFileContainerInfoRecord failureRow(UUID mediaFileId, ProbeError error) {
    var row = outcomeRow(mediaFileId);
    row.setProbeError(error.name());
    return row;
  }
}
