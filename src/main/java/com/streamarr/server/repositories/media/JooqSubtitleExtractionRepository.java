package com.streamarr.server.repositories.media;

import static com.streamarr.server.jooq.generated.tables.MediaFile.MEDIA_FILE;
import static com.streamarr.server.jooq.generated.tables.MediaFileContainerInfo.MEDIA_FILE_CONTAINER_INFO;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtraction.SUBTITLE_EXTRACTION;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtractionFont.SUBTITLE_EXTRACTION_FONT;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtractionLostLines.SUBTITLE_EXTRACTION_LOST_LINES;
import static com.streamarr.server.jooq.generated.tables.SubtitleExtractionTaskRequest.SUBTITLE_EXTRACTION_TASK_REQUEST;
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
import com.streamarr.server.domain.task.SubtitleExtractionFailures;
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
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.Record2;
import org.jooq.Result;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class JooqSubtitleExtractionRepository implements SubtitleExtractionRepository {

  private static final String EXTRACTED = "EXTRACTED";
  private static final String FAILED = "FAILED";
  private static final Field<Map<LostLineReason, Long>> LOST_LINES =
      DSL.multiset(
              DSL.select(
                      SUBTITLE_EXTRACTION_LOST_LINES.REASON,
                      SUBTITLE_EXTRACTION_LOST_LINES.LINE_COUNT)
                  .from(SUBTITLE_EXTRACTION_LOST_LINES)
                  .where(
                      SUBTITLE_EXTRACTION_LOST_LINES.MEDIA_FILE_ID.eq(
                          SUBTITLE_EXTRACTION_TRACK.MEDIA_FILE_ID))
                  .and(
                      SUBTITLE_EXTRACTION_LOST_LINES.TRACK_NUMBER.eq(
                          SUBTITLE_EXTRACTION_TRACK.TRACK_NUMBER)))
          .as("lost_lines")
          .convertFrom(JooqSubtitleExtractionRepository::lostLines);
  private static final Field<List<SubtitleTrackResult>> TRACKS =
      DSL.multiset(
              DSL.select(
                      SUBTITLE_EXTRACTION_TRACK.TRACK_NUMBER,
                      SUBTITLE_EXTRACTION_TRACK.STREAM_INDEX,
                      SUBTITLE_EXTRACTION_TRACK.PGS_STREAM_INDEX,
                      SUBTITLE_EXTRACTION_TRACK.SUBTITLE_FILE_URI,
                      SUBTITLE_EXTRACTION_TRACK.CAPTION_VIDEO_STREAM_INDEX,
                      SUBTITLE_EXTRACTION_TRACK.LANGUAGE_TAG,
                      SUBTITLE_EXTRACTION_TRACK.RIGHT_TO_LEFT,
                      SUBTITLE_EXTRACTION_TRACK.STATUS,
                      SUBTITLE_EXTRACTION_TRACK.CUE_COUNT,
                      SUBTITLE_EXTRACTION_TRACK.ORIGINAL_DOCUMENT_FORMAT,
                      SUBTITLE_EXTRACTION_TRACK.FAILURE_REASON,
                      LOST_LINES)
                  .from(SUBTITLE_EXTRACTION_TRACK)
                  .where(
                      SUBTITLE_EXTRACTION_TRACK.MEDIA_FILE_ID.eq(
                          SUBTITLE_EXTRACTION.MEDIA_FILE_ID)))
          .as("tracks")
          .convertFrom(rows -> rows.map(JooqSubtitleExtractionRepository::trackResult));
  private static final Field<List<SubtitleFont>> FONTS =
      DSL.multiset(
              DSL.select(
                      SUBTITLE_EXTRACTION_FONT.STREAM_INDEX,
                      SUBTITLE_EXTRACTION_FONT.FILE_NAME,
                      SUBTITLE_EXTRACTION_FONT.MEDIA_TYPE,
                      SUBTITLE_EXTRACTION_FONT.LENGTH_BYTES,
                      SUBTITLE_EXTRACTION_FONT.FAILURE_REASON)
                  .from(SUBTITLE_EXTRACTION_FONT)
                  .where(
                      SUBTITLE_EXTRACTION_FONT.MEDIA_FILE_ID.eq(SUBTITLE_EXTRACTION.MEDIA_FILE_ID)))
          .as("fonts")
          .convertFrom(rows -> rows.map(JooqSubtitleExtractionRepository::font));

  private final DSLContext dsl;

  // Every writer of a file's stored probe outcome locks the media file row first, so the snapshot
  // check sees the last committed outcome and no probe replaces it before this transaction ends.
  // A media file delete takes the same row first, and the extraction's rows always come after it.
  @Override
  @Transactional
  public boolean publish(SubtitleExtraction extraction) {
    var mediaFileId = extraction.mediaFileId();
    if (!lockMediaFile(mediaFileId)
        || !storedOutcomeHolds(mediaFileId, extraction.snapshot())
        || newerVersionIsStored(extraction)) {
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

  // After the media file's lock the delete reads the last committed attempt, so it never deletes a
  // publication that replaced the dropped attempt while it waited.
  @Override
  @Transactional
  public boolean drop(UUID mediaFileId, UUID attemptId) {
    if (!lockMediaFile(mediaFileId)) {
      return false;
    }

    return dsl.deleteFrom(SUBTITLE_EXTRACTION)
            .where(SUBTITLE_EXTRACTION.MEDIA_FILE_ID.eq(mediaFileId))
            .and(SUBTITLE_EXTRACTION.ATTEMPT_ID.eq(attemptId))
            .execute()
        > 0;
  }

  @Override
  public Map<UUID, UUID> acceptedAttemptIds() {
    return dsl.select(SUBTITLE_EXTRACTION.MEDIA_FILE_ID, SUBTITLE_EXTRACTION.ATTEMPT_ID)
        .from(SUBTITLE_EXTRACTION)
        .fetchMap(SUBTITLE_EXTRACTION.MEDIA_FILE_ID, SUBTITLE_EXTRACTION.ATTEMPT_ID);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<SourceFileSnapshot> lockStoredSnapshot(UUID mediaFileId) {
    if (!lockMediaFile(mediaFileId)) {
      return Optional.empty();
    }

    return dsl.select(
            MEDIA_FILE_CONTAINER_INFO.SOURCE_SIZE,
            MEDIA_FILE_CONTAINER_INFO.SOURCE_MODIFIED_EPOCH_SECOND,
            MEDIA_FILE_CONTAINER_INFO.SOURCE_MODIFIED_NANOS)
        .from(MEDIA_FILE_CONTAINER_INFO)
        .where(MEDIA_FILE_CONTAINER_INFO.MEDIA_FILE_ID.eq(mediaFileId))
        .fetchOptional(row ->
            new SourceFileSnapshot(
                row.value1(), Instant.ofEpochSecond(row.value2(), row.value3())));
  }

  @Override
  @Transactional
  public void saveRequest(UUID mediaFileId) {
    var request = SUBTITLE_EXTRACTION_TASK_REQUEST;
    dsl.insertInto(request, request.MEDIA_FILE_ID)
        .select(dsl.select(MEDIA_FILE.ID).from(MEDIA_FILE).where(MEDIA_FILE.ID.eq(mediaFileId)))
        .onConflictDoNothing()
        .execute();
  }

  @Override
  @Transactional(readOnly = true)
  public SubtitleExtractionFailures findFailures(UUID mediaFileId) {
    var request = SUBTITLE_EXTRACTION_TASK_REQUEST;
    return dsl.select(request.FAILED_ATTEMPTS, request.FAILED_INPUTS_DIGEST)
        .from(request)
        .where(request.MEDIA_FILE_ID.eq(mediaFileId))
        .fetchOptional(
            row -> new SubtitleExtractionFailures(row.value1(), Optional.ofNullable(row.value2())))
        .orElse(SubtitleExtractionFailures.NONE);
  }

  @Override
  @Transactional
  public void saveFailures(UUID mediaFileId, SubtitleExtractionFailures failures) {
    var request = SUBTITLE_EXTRACTION_TASK_REQUEST;
    var digest = failures.failedInputsDigest().orElse(null);
    dsl.insertInto(request)
        .set(request.MEDIA_FILE_ID, mediaFileId)
        .set(request.FAILED_ATTEMPTS, failures.failedAttempts())
        .set(request.FAILED_INPUTS_DIGEST, digest)
        .onConflict(request.MEDIA_FILE_ID)
        .doUpdate()
        .set(request.FAILED_ATTEMPTS, failures.failedAttempts())
        .set(request.FAILED_INPUTS_DIGEST, digest)
        .execute();
  }

  @Override
  @Transactional
  public void deleteRequest(UUID mediaFileId) {
    var request = SUBTITLE_EXTRACTION_TASK_REQUEST;
    dsl.deleteFrom(request).where(request.MEDIA_FILE_ID.eq(mediaFileId)).execute();
  }

  // A request's row only reads the media file's key, so a request adds it while an execution holds
  // the file.
  private boolean lockMediaFile(UUID mediaFileId) {
    return dsl.select(MEDIA_FILE.ID)
        .from(MEDIA_FILE)
        .where(MEDIA_FILE.ID.eq(mediaFileId))
        .forNoKeyUpdate()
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

  private boolean newerVersionIsStored(SubtitleExtraction extraction) {
    return dsl.fetchExists(
        dsl.selectOne()
            .from(SUBTITLE_EXTRACTION)
            .where(SUBTITLE_EXTRACTION.MEDIA_FILE_ID.eq(extraction.mediaFileId()))
            .and(extractionOf(extraction.snapshot()))
            .and(SUBTITLE_EXTRACTION.EXTRACTION_VERSION.gt(extraction.extractionVersion())));
  }

  private static Condition extractionOf(SourceFileSnapshot snapshot) {
    return SUBTITLE_EXTRACTION
        .SOURCE_SIZE
        .eq(snapshot.size())
        .and(
            SUBTITLE_EXTRACTION.SOURCE_MODIFIED_EPOCH_SECOND.eq(
                snapshot.modifiedAt().getEpochSecond()))
        .and(SUBTITLE_EXTRACTION.SOURCE_MODIFIED_NANOS.eq(snapshot.modifiedAt().getNano()));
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
      case SubtitleTrackSource.InFilePgsStream(var streamIndex) ->
          row.setPgsStreamIndex(streamIndex);
      case SubtitleTrackSource.SubtitleFile(var uri) -> row.setSubtitleFileUri(uri.toString());
      case SubtitleTrackSource.VideoStreamCaptions(var videoStreamIndex) ->
          row.setCaptionVideoStreamIndex(videoStreamIndex);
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
        .map(lost -> {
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

  // One statement reads the extraction with its tracks, their lost lines and its fonts, so it sees
  // one snapshot under any isolation level of the caller's transaction.
  @Override
  public Optional<SubtitleExtraction> findCurrent(UUID mediaFileId, SourceFileSnapshot snapshot) {
    return dsl.select(SUBTITLE_EXTRACTION.fields())
        .select(TRACKS, FONTS)
        .from(SUBTITLE_EXTRACTION)
        .where(SUBTITLE_EXTRACTION.MEDIA_FILE_ID.eq(mediaFileId))
        .and(extractionOf(snapshot))
        .fetchOptional(JooqSubtitleExtractionRepository::toExtraction);
  }

  private static SubtitleExtraction toExtraction(Record row) {
    var extraction = row.into(SUBTITLE_EXTRACTION);
    return SubtitleExtraction.builder()
        .mediaFileId(extraction.getMediaFileId())
        .attemptId(extraction.getAttemptId())
        .snapshot(
            new SourceFileSnapshot(
                extraction.getSourceSize(),
                Instant.ofEpochSecond(
                    extraction.getSourceModifiedEpochSecond(),
                    extraction.getSourceModifiedNanos())))
        .extractionVersion(extraction.getExtractionVersion())
        .inputsDigest(extraction.getInputsDigest())
        .outcome(outcomeOf(extraction, row))
        .build();
  }

  private static SubtitleExtractionOutcome outcomeOf(
      SubtitleExtractionRecord extraction, Record row) {
    if (FAILED.equals(extraction.getStatus())) {
      return new SubtitleExtractionOutcome.Failed(
          SubtitleExtractionFailureReason.valueOf(extraction.getFailureReason()));
    }

    return new SubtitleExtractionOutcome.Extracted(row.get(TRACKS), row.get(FONTS));
  }

  private static Map<LostLineReason, Long> lostLines(Result<Record2<String, Long>> rows) {
    return rows.stream()
        .collect(Collectors.toMap(lost -> LostLineReason.valueOf(lost.value1()), Record2::value2));
  }

  private static SubtitleTrackResult trackResult(Record row) {
    return new SubtitleTrackResult(
        SubtitleExtractionTrack.builder()
            .trackNumber(row.get(SUBTITLE_EXTRACTION_TRACK.TRACK_NUMBER))
            .source(sourceOf(row))
            .languageTag(Optional.ofNullable(row.get(SUBTITLE_EXTRACTION_TRACK.LANGUAGE_TAG)))
            .rightToLeft(row.get(SUBTITLE_EXTRACTION_TRACK.RIGHT_TO_LEFT))
            .build(),
        trackOutcome(row));
  }

  private static SubtitleTrackSource sourceOf(Record row) {
    var streamIndex = row.get(SUBTITLE_EXTRACTION_TRACK.STREAM_INDEX);
    if (streamIndex != null) {
      return new SubtitleTrackSource.InFileStream(streamIndex);
    }

    var pgsStreamIndex = row.get(SUBTITLE_EXTRACTION_TRACK.PGS_STREAM_INDEX);
    if (pgsStreamIndex != null) {
      return new SubtitleTrackSource.InFilePgsStream(pgsStreamIndex);
    }

    var captionVideoStreamIndex = row.get(SUBTITLE_EXTRACTION_TRACK.CAPTION_VIDEO_STREAM_INDEX);
    if (captionVideoStreamIndex != null) {
      return new SubtitleTrackSource.VideoStreamCaptions(captionVideoStreamIndex);
    }

    return new SubtitleTrackSource.SubtitleFile(
        URI.create(row.get(SUBTITLE_EXTRACTION_TRACK.SUBTITLE_FILE_URI)));
  }

  private static SubtitleTrackOutcome trackOutcome(Record row) {
    if (FAILED.equals(row.get(SUBTITLE_EXTRACTION_TRACK.STATUS))) {
      return new SubtitleTrackOutcome.Failed(
          SubtitleTrackFailureReason.valueOf(row.get(SUBTITLE_EXTRACTION_TRACK.FAILURE_REASON)));
    }

    return SubtitleTrackOutcome.Extracted.builder()
        .cueCount(row.get(SUBTITLE_EXTRACTION_TRACK.CUE_COUNT))
        .lostLines(row.get(LOST_LINES))
        .originalDocument(
            Optional.ofNullable(row.get(SUBTITLE_EXTRACTION_TRACK.ORIGINAL_DOCUMENT_FORMAT))
                .map(OriginalDocumentFormat::valueOf))
        .build();
  }

  private static SubtitleFont font(Record row) {
    return SubtitleFont.builder()
        .streamIndex(row.get(SUBTITLE_EXTRACTION_FONT.STREAM_INDEX))
        .fileName(Optional.ofNullable(row.get(SUBTITLE_EXTRACTION_FONT.FILE_NAME)))
        .mediaType(Optional.ofNullable(row.get(SUBTITLE_EXTRACTION_FONT.MEDIA_TYPE)))
        .outcome(fontOutcome(row))
        .build();
  }

  private static SubtitleFontOutcome fontOutcome(Record row) {
    var lengthBytes = row.get(SUBTITLE_EXTRACTION_FONT.LENGTH_BYTES);
    return lengthBytes == null
        ? new SubtitleFontOutcome.Failed(
            SubtitleFontFailureReason.valueOf(row.get(SUBTITLE_EXTRACTION_FONT.FAILURE_REASON)))
        : new SubtitleFontOutcome.Delivered(lengthBytes);
  }
}
