package com.streamarr.server.repositories;

import static com.streamarr.server.jooq.generated.tables.MediaFileStreamInfo.MEDIA_FILE_STREAM_INFO;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.Chapter;
import com.streamarr.server.domain.streaming.ChapterKnowledge;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.probe.PersistedProbeReader;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Probe outcome publication")
class ProbeOutcomePublicationIT extends AbstractIntegrationTest {

  private static final SourceFileSnapshot SNAPSHOT_A =
      new SourceFileSnapshot(1234, Instant.parse("2026-09-10T10:00:00.123456789Z"));
  private static final SourceFileSnapshot SNAPSHOT_B =
      new SourceFileSnapshot(5678, Instant.parse("2026-09-11T10:00:00Z"));

  @Autowired private MediaFileContainerInfoRepository repository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private PersistedProbeReader reader;
  @Autowired private DSLContext dsl;
  @Autowired private TransactionTemplate transactionTemplate;

  private final List<MediaFile> createdFiles = new ArrayList<>();

  @AfterEach
  void cleanUp() {
    mediaFileRepository.deleteAll(createdFiles);
    createdFiles.clear();
  }

  @Test
  @DisplayName("Should persist container and stream rows when publishing a successful outcome")
  void shouldPersistContainerAndStreamRowsWhenPublishingASuccessfulOutcome() {
    var file = createMediaFile();
    var outcome = success("h264", "aac");

    var published = repository.publish(publication(file.getId(), SNAPSHOT_A, 1, outcome));

    assertThat(published).isTrue();
    assertThat(reader.find(file.getId()))
        .hasValueSatisfying(stored -> {
          assertThat(stored.snapshot()).isEqualTo(SNAPSHOT_A);
          assertThat(stored.probeVersion()).isEqualTo(1);
          assertThat(stored.outcome()).isEqualTo(outcome);
        });
    assertThat(streamRowCount(file.getId())).isEqualTo(2);
  }

  @Test
  @DisplayName("Should persist no stream rows when publishing a terminal error")
  void shouldPersistNoStreamRowsWhenPublishingATerminalError() {
    var file = createMediaFile();
    var failure = new ProbeOutcome.Failure(ProbeError.INVALID_MEDIA);

    var published = repository.publish(publication(file.getId(), SNAPSHOT_A, 1, failure));

    assertThat(published).isTrue();
    assertThat(reader.find(file.getId()))
        .hasValueSatisfying(stored -> assertThat(stored.outcome()).isEqualTo(failure));
    assertThat(streamRowCount(file.getId())).isZero();
  }

  @Test
  @DisplayName("Should replace stream rows when republishing the same snapshot and version")
  void shouldReplaceStreamRowsWhenRepublishingTheSameSnapshotAndVersion() {
    var file = createMediaFile();
    repository.publish(publication(file.getId(), SNAPSHOT_A, 1, success("h264", "aac")));
    var videoOnly =
        new ProbeOutcome.Success(
            container(), List.of(video("h264")), new KeyframeKnowledge.NotReported());

    var published = repository.publish(publication(file.getId(), SNAPSHOT_A, 1, videoOnly));

    assertThat(published).isTrue();
    assertThat(streamRowCount(file.getId())).isEqualTo(1);
    assertThat(reader.find(file.getId()))
        .hasValueSatisfying(stored -> assertThat(stored.outcome()).isEqualTo(videoOnly));
  }

  @Test
  @DisplayName("Should read the stored chapters with the outcome when the reader finds the outcome")
  void shouldReadTheStoredChaptersWithTheOutcomeWhenTheReaderFindsTheOutcome() {
    var file = createMediaFile();
    var chapters =
        new ChapterKnowledge.Known(
            List.of(
                Chapter.builder()
                    .startTime(Optional.of(Duration.ofMillis(-46)))
                    .endTime(Optional.of(Duration.ofSeconds(300)))
                    .build(),
                Chapter.builder()
                    .startTime(Optional.of(Duration.ofSeconds(300)))
                    .title(Optional.of("Finale"))
                    .build()));
    var outcome =
        new ProbeOutcome.Success(
            container().toBuilder().chapters(chapters).build(),
            List.of(video("h264")),
            new KeyframeKnowledge.NotReported());

    repository.publish(publication(file.getId(), SNAPSHOT_A, ProbeVersion.CURRENT, outcome));

    assertThat(reader.find(file.getId()))
        .hasValueSatisfying(stored -> assertThat(stored.outcome()).isEqualTo(outcome));
  }

  @Test
  @DisplayName("Should read each listed file's chapters when some files have no stored outcome")
  void shouldReadEachListedFilesChaptersWhenSomeFilesHaveNoStoredOutcome() {
    var omitted = createMediaFile();
    var unprobed = createMediaFile();
    var outcome =
        new ProbeOutcome.Success(
            container().toBuilder().chapters(new ChapterKnowledge.Omitted()).build(),
            List.of(video("h264")),
            new KeyframeKnowledge.NotReported());
    repository.publish(
        publication(omitted.getId(), SNAPSHOT_A, ProbeVersion.FIRST_TO_REPORT_CHAPTERS, outcome));

    assertThat(reader.findChapters(List.of(omitted.getId(), unprobed.getId())))
        .containsOnly(
            Map.entry(omitted.getId(), new ChapterKnowledge.Omitted()),
            Map.entry(unprobed.getId(), new ChapterKnowledge.NotReported()));
  }

  @Test
  @DisplayName(
      "Should commit a replacement when its transaction first read an outcome with a contradictory"
          + " dynamic range")
  void shouldCommitReplacementWhenItsTransactionFirstReadOutcomeWithContradictoryDynamicRange() {
    var file = createMediaFile();
    repository.publish(publication(file.getId(), SNAPSHOT_A, 1, success("h264", "aac")));
    dsl.update(MEDIA_FILE_STREAM_INFO)
        .set(MEDIA_FILE_STREAM_INFO.DYNAMIC_RANGE_COMPATIBLE_BASE, CompatibleBase.NONE.name())
        .set(MEDIA_FILE_STREAM_INFO.HDR10_PLUS, Presence.ABSENT.name())
        .set(MEDIA_FILE_STREAM_INFO.DOLBY_VISION, Presence.ABSENT.name())
        .where(MEDIA_FILE_STREAM_INFO.MEDIA_FILE_ID.eq(file.getId()))
        .and(MEDIA_FILE_STREAM_INFO.CODEC_TYPE.eq("video"))
        .execute();
    var replacement = success("hevc", "aac");

    var read =
        transactionTemplate.execute(_ -> {
          var stored = reader.find(file.getId());
          repository.publish(publication(file.getId(), SNAPSHOT_A, 1, replacement));
          return stored;
        });

    assertThat(read).isEmpty();
    assertThat(reader.find(file.getId()))
        .hasValueSatisfying(stored -> assertThat(stored.outcome()).isEqualTo(replacement));
  }

  private MediaFile createMediaFile() {
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var file =
        mediaFileRepository.saveAndFlush(
            MediaFile.builder()
                .libraryId(library.getId())
                .status(MediaFileStatus.MATCHED)
                .filename("probe.mkv")
                .filepathUri("file:///library/" + UUID.randomUUID() + ".mkv")
                .size(1234)
                .build());
    createdFiles.add(file);
    return file;
  }

  private int streamRowCount(UUID mediaFileId) {
    return dsl.fetchCount(
        MEDIA_FILE_STREAM_INFO, MEDIA_FILE_STREAM_INFO.MEDIA_FILE_ID.eq(mediaFileId));
  }

  private static ProbePublication publication(
      UUID mediaFileId, SourceFileSnapshot snapshot, int probeVersion, ProbeOutcome outcome) {
    return ProbePublication.builder()
        .mediaFileId(mediaFileId)
        .snapshot(snapshot)
        .probeVersion(probeVersion)
        .outcome(outcome)
        .build();
  }

  private static ProbeOutcome.Success success(String videoCodec, String audioCodec) {
    return new ProbeOutcome.Success(
        container(),
        List.of(video(videoCodec), audio(audioCodec)),
        new KeyframeKnowledge.NotReported());
  }

  private static ProbeContainer container() {
    return ProbeContainer.builder()
        .format(Optional.of("matroska,webm"))
        .duration(Optional.of(Duration.ofSeconds(123, 456)))
        .bitrate(OptionalLong.of(5_000_000))
        .build();
  }

  private static StreamInfo video(String codec) {
    return StreamInfo.builder()
        .index(0)
        .codecType("video")
        .codec(Optional.of(codec))
        .width(OptionalInt.of(1920))
        .height(OptionalInt.of(1080))
        .build();
  }

  private static StreamInfo audio(String codec) {
    return StreamInfo.builder()
        .index(1)
        .codecType("audio")
        .codec(Optional.of(codec))
        .channels(OptionalInt.of(6))
        .language(Optional.of("eng"))
        .build();
  }
}
