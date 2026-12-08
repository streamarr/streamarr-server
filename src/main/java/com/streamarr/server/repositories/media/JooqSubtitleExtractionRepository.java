package com.streamarr.server.repositories.media;

import static com.streamarr.server.jooq.generated.tables.MediaFile.MEDIA_FILE;
import static com.streamarr.server.jooq.generated.tables.MediaFileContainerInfo.MEDIA_FILE_CONTAINER_INFO;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtraction.SUBTITLE_EXTRACTION;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtractionFont.SUBTITLE_EXTRACTION_FONT;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtractionLostLines.SUBTITLE_EXTRACTION_LOST_LINES;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtractionTrack.SUBTITLE_EXTRACTION_TRACK;
import static com.streamarr.server.repositories.media.StoredOutcomeConditions.snapshotMatches;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.subtitle.LostLineReason;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleFont;
import com.streamarr.server.domain.subtitle.SubtitleFontFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleFontOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.jooq.generated.tables.records.SubtitleExtractionFontRecord;
import com.streamarr.server.jooq.generated.tables.records.SubtitleExtractionLostLinesRecord;
import com.streamarr.server.jooq.generated.tables.records.SubtitleExtractionRecord;
import com.streamarr.server.jooq.generated.tables.records.SubtitleExtractionTrackRecord;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class JooqSubtitleExtractionRepository implements SubtitleExtractionRepository {

  private static final String EXTRACTED = "EXTRACTED";
  private static final String FAILED = "FAILED";

  private final DSLContext dsl;

  // Every writer of a file's stored probe outcome locks the media file row first, so the snapshot
  // check sees the last committed outcome and no probe replaces it before this transaction ends.
  // A media file delete takes the same row first, and the extraction's rows always come after it.
  @Override
  @Transactional
  public boolean publish(SubtitleExtraction extraction) {
    var mediaFileId = extraction.mediaFileId();
    if (!lockMediaFile(mediaFileId) || !storedOutcomeHolds(mediaFileId, extraction.snapshot())) {
      return false;
    }

    dsl.deleteFrom(SUBTITLE_EXTRACTION)
        .where(SUBTITLE_EXTRACTION.MEDIA_FILE_ID.eq(mediaFileId))
        .execute();
    insertExtraction(extraction);
    if (extraction.outcome()
        instanceof SubtitleExtractionOutcome.Extracted(var tracks, var fonts)) {
      insertTracks(mediaFileId, tracks);
      insertFonts(mediaFileId, fonts);
    }

    return true;
  }

  private boolean lockMediaFile(UUID mediaFileId) {
    return dsl.select(MEDIA_FILE.ID)
        .from(MEDIA_FILE)
        .where(MEDIA_FILE.ID.eq(mediaFileId))
        .forUpdate()
        .fetchOptional()
        .isPresent();
  }

  private boolean storedOutcomeHolds(UUID mediaFileId, SourceFileSnapshot snapshot) {
    return dsl.fetchExists(
        dsl.selectOne()
            .from(MEDIA_FILE_CONTAINER_INFO)
            .where(MEDIA_FILE_CONTAINER_INFO.MEDIA_FILE_ID.eq(mediaFileId))
            .and(snapshotMatches(snapshot)));
  }

  private void insertExtraction(SubtitleExtraction extraction) {
    var row = dsl.newRecord(SUBTITLE_EXTRACTION);
    row.setMediaFileId(extraction.mediaFileId());
    row.setAttemptId(extraction.attemptId());
    row.setSourceSize(extraction.snapshot().size());
    row.setSourceModifiedEpochSecond(extraction.snapshot().modifiedAt().getEpochSecond());
    row.setSourceModifiedNanos(extraction.snapshot().modifiedAt().getNano());
    row.setExtractionVersion(extraction.extractionVersion());
    row.setInputsDigest(extraction.inputsDigest());
    switch (extraction.outcome()) {
      case SubtitleExtractionOutcome.Extracted _ -> row.setStatus(EXTRACTED);
      case SubtitleExtractionOutcome.Failed(var reason) -> {
        row.setStatus(FAILED);
        row.setFailureReason(reason.name());
      }
    }

    row.insert();
  }

  private void insertTracks(UUID mediaFileId, List<SubtitleTrackResult> tracks) {
    dsl.batchInsert(tracks.stream().map(result -> trackRow(mediaFileId, result)).toList())
        .execute();
    dsl.batchInsert(tracks.stream().flatMap(result -> lostLinesRows(mediaFileId, result)).toList())
        .execute();
  }

  private SubtitleExtractionTrackRecord trackRow(UUID mediaFileId, SubtitleTrackResult result) {
    var track = result.track();
    var row = dsl.newRecord(SUBTITLE_EXTRACTION_TRACK);
    row.setMediaFileId(mediaFileId);
    row.setTrackNumber(track.trackNumber());
    switch (track.source()) {
      case SubtitleTrackSource.InFileStream(var streamIndex) -> row.setStreamIndex(streamIndex);
      case SubtitleTrackSource.SubtitleFile(var uri) -> row.setSubtitleFileUri(uri.toString());
    }

    row.setLanguageTag(track.languageTag().orElse(null));
    row.setRightToLeft(track.rightToLeft());
    switch (result.outcome()) {
      case SubtitleTrackOutcome.Extracted extracted -> {
        row.setStatus(EXTRACTED);
        row.setCueCount(extracted.cueCount());
        row.setOriginalDocumentFormat(extracted.originalDocument().map(Enum::name).orElse(null));
      }
      case SubtitleTrackOutcome.Failed(var reason) -> {
        row.setStatus(FAILED);
        row.setFailureReason(reason.name());
      }
    }

    return row;
  }

  private Stream<SubtitleExtractionLostLinesRecord> lostLinesRows(
      UUID mediaFileId, SubtitleTrackResult result) {
    if (!(result.outcome() instanceof SubtitleTrackOutcome.Extracted extracted)) {
      return Stream.empty();
    }

    return extracted.lostLines().entrySet().stream()
        .map(
            lost -> {
              var row = dsl.newRecord(SUBTITLE_EXTRACTION_LOST_LINES);
              row.setMediaFileId(mediaFileId);
              row.setTrackNumber(result.track().trackNumber());
              row.setReason(lost.getKey().name());
              row.setLineCount(lost.getValue());
              return row;
            });
  }

  private void insertFonts(UUID mediaFileId, List<SubtitleFont> fonts) {
    dsl.batchInsert(fonts.stream().map(font -> fontRow(mediaFileId, font)).toList()).execute();
  }

  private SubtitleExtractionFontRecord fontRow(UUID mediaFileId, SubtitleFont font) {
    var row = dsl.newRecord(SUBTITLE_EXTRACTION_FONT);
    row.setMediaFileId(mediaFileId);
    row.setStreamIndex(font.streamIndex());
    row.setFileName(font.fileName().orElse(null));
    row.setMediaType(font.mediaType().orElse(null));
    switch (font.outcome()) {
      case SubtitleFontOutcome.Delivered(var lengthBytes) -> row.setLengthBytes(lengthBytes);
      case SubtitleFontOutcome.Failed(var reason) -> row.setFailureReason(reason.name());
    }

    return row;
  }

  // Repeatable read gives the extraction row, its tracks, their lost lines and its fonts one
  // snapshot, so a publication between the reads cannot pair one extraction with another's tracks.
  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<SubtitleExtraction> findCurrent(UUID mediaFileId, SourceFileSnapshot snapshot) {
    return dsl.selectFrom(SUBTITLE_EXTRACTION)
        .where(SUBTITLE_EXTRACTION.MEDIA_FILE_ID.eq(mediaFileId))
        .and(SUBTITLE_EXTRACTION.SOURCE_SIZE.eq(snapshot.size()))
        .and(
            SUBTITLE_EXTRACTION.SOURCE_MODIFIED_EPOCH_SECOND.eq(
                snapshot.modifiedAt().getEpochSecond()))
        .and(SUBTITLE_EXTRACTION.SOURCE_MODIFIED_NANOS.eq(snapshot.modifiedAt().getNano()))
        .fetchOptional()
        .map(this::toExtraction);
  }

  private SubtitleExtraction toExtraction(SubtitleExtractionRecord row) {
    return SubtitleExtraction.builder()
        .mediaFileId(row.getMediaFileId())
        .attemptId(row.getAttemptId())
        .snapshot(
            new SourceFileSnapshot(
                row.getSourceSize(),
                Instant.ofEpochSecond(
                    row.getSourceModifiedEpochSecond(), row.getSourceModifiedNanos())))
        .extractionVersion(row.getExtractionVersion())
        .inputsDigest(row.getInputsDigest())
        .outcome(outcomeOf(row))
        .build();
  }

  private SubtitleExtractionOutcome outcomeOf(SubtitleExtractionRecord row) {
    if (FAILED.equals(row.getStatus())) {
      return new SubtitleExtractionOutcome.Failed(
          SubtitleExtractionFailureReason.valueOf(row.getFailureReason()));
    }

    return new SubtitleExtractionOutcome.Extracted(
        tracksOf(row.getMediaFileId()), fontsOf(row.getMediaFileId()));
  }

  private List<SubtitleTrackResult> tracksOf(UUID mediaFileId) {
    var lostLinesByTrack = lostLinesByTrack(mediaFileId);
    return dsl
        .selectFrom(SUBTITLE_EXTRACTION_TRACK)
        .where(SUBTITLE_EXTRACTION_TRACK.MEDIA_FILE_ID.eq(mediaFileId))
        .orderBy(SUBTITLE_EXTRACTION_TRACK.TRACK_NUMBER)
        .fetch()
        .stream()
        .map(track -> trackResult(track, lostLinesByTrack))
        .toList();
  }

  private SubtitleTrackResult trackResult(
      SubtitleExtractionTrackRecord row, Map<Integer, Map<LostLineReason, Long>> lostLinesByTrack) {
    return new SubtitleTrackResult(
        SubtitleExtractionTrack.builder()
            .trackNumber(row.getTrackNumber())
            .source(sourceOf(row))
            .languageTag(Optional.ofNullable(row.getLanguageTag()))
            .rightToLeft(row.getRightToLeft())
            .build(),
        trackOutcome(row, lostLinesByTrack));
  }

  private SubtitleTrackSource sourceOf(SubtitleExtractionTrackRecord row) {
    return row.getStreamIndex() == null
        ? new SubtitleTrackSource.SubtitleFile(URI.create(row.getSubtitleFileUri()))
        : new SubtitleTrackSource.InFileStream(row.getStreamIndex());
  }

  private SubtitleTrackOutcome trackOutcome(
      SubtitleExtractionTrackRecord row, Map<Integer, Map<LostLineReason, Long>> lostLinesByTrack) {
    if (FAILED.equals(row.getStatus())) {
      return new SubtitleTrackOutcome.Failed(
          SubtitleTrackFailureReason.valueOf(row.getFailureReason()));
    }

    return SubtitleTrackOutcome.Extracted.builder()
        .cueCount(row.getCueCount())
        .lostLines(lostLinesByTrack.getOrDefault(row.getTrackNumber(), Map.of()))
        .originalDocument(
            Optional.ofNullable(row.getOriginalDocumentFormat())
                .map(OriginalDocumentFormat::valueOf))
        .build();
  }

  // One query reads every lost line of the media file, so a track never queries on its own.
  private Map<Integer, Map<LostLineReason, Long>> lostLinesByTrack(UUID mediaFileId) {
    return dsl
        .selectFrom(SUBTITLE_EXTRACTION_LOST_LINES)
        .where(SUBTITLE_EXTRACTION_LOST_LINES.MEDIA_FILE_ID.eq(mediaFileId))
        .fetch()
        .stream()
        .collect(
            Collectors.groupingBy(
                SubtitleExtractionLostLinesRecord::getTrackNumber,
                Collectors.toMap(
                    row -> LostLineReason.valueOf(row.getReason()),
                    SubtitleExtractionLostLinesRecord::getLineCount)));
  }

  private List<SubtitleFont> fontsOf(UUID mediaFileId) {
    return dsl
        .selectFrom(SUBTITLE_EXTRACTION_FONT)
        .where(SUBTITLE_EXTRACTION_FONT.MEDIA_FILE_ID.eq(mediaFileId))
        .orderBy(SUBTITLE_EXTRACTION_FONT.STREAM_INDEX)
        .fetch()
        .stream()
        .map(this::font)
        .toList();
  }

  private SubtitleFont font(SubtitleExtractionFontRecord row) {
    return SubtitleFont.builder()
        .streamIndex(row.getStreamIndex())
        .fileName(Optional.ofNullable(row.getFileName()))
        .mediaType(Optional.ofNullable(row.getMediaType()))
        .outcome(fontOutcome(row))
        .build();
  }

  private SubtitleFontOutcome fontOutcome(SubtitleExtractionFontRecord row) {
    return row.getLengthBytes() == null
        ? new SubtitleFontOutcome.Failed(SubtitleFontFailureReason.valueOf(row.getFailureReason()))
        : new SubtitleFontOutcome.Delivered(row.getLengthBytes());
  }
}
