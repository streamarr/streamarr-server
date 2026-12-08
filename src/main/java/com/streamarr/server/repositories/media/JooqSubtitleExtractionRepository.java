package com.streamarr.server.repositories.media;

import static com.streamarr.server.jooq.generated.tables.MediaFile.MEDIA_FILE;
import static com.streamarr.server.jooq.generated.tables.MediaFileContainerInfo.MEDIA_FILE_CONTAINER_INFO;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtraction.SUBTITLE_EXTRACTION;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtractionFont.SUBTITLE_EXTRACTION_FONT;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtractionLostLines.SUBTITLE_EXTRACTION_LOST_LINES;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtractionTrack.SUBTITLE_EXTRACTION_TRACK;
import static com.streamarr.server.repositories.media.StoredOutcomeConditions.snapshotMatches;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleFont;
import com.streamarr.server.domain.subtitle.SubtitleFontOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.jooq.generated.tables.records.SubtitleExtractionFontRecord;
import com.streamarr.server.jooq.generated.tables.records.SubtitleExtractionLostLinesRecord;
import com.streamarr.server.jooq.generated.tables.records.SubtitleExtractionTrackRecord;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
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

  // Every writer of a file's stored probe outcome takes the media file's row lock first, so the
  // snapshot check reads the outcome as the last committed writer left it, and no probe can replace
  // that outcome before this transaction ends. The extraction's rows come after the media file row
  // in every writer, and a media file delete takes the same row first.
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
    throw new UnsupportedOperationException("Not implemented yet: the read mapping");
  }
}
