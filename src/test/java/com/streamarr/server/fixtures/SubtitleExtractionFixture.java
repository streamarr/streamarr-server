package com.streamarr.server.fixtures;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.subtitle.LostLineReason;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleFont;
import com.streamarr.server.domain.subtitle.SubtitleFontFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleFontOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.services.filepath.FilepathCodec;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Subtitle extractions of one media file, for tests. */
public final class SubtitleExtractionFixture {

  public static final SourceFileSnapshot SNAPSHOT =
      new SourceFileSnapshot(4_200_000_000L, Instant.parse("2026-12-01T10:00:00.123456789Z"));
  public static final int EXTRACTION_VERSION = 1;
  public static final int PGS_EXTRACTION_VERSION = 3;

  public static final int ASS_TRACK = 0;
  public static final int RIGHT_TO_LEFT_SUBRIP_TRACK = 1;
  public static final int EMPTY_WEBVTT_TRACK = 2;
  public static final int SUBTITLE_FILE_TRACK = 3;
  public static final int IMAGE_TRACK = 4;
  public static final int DELIVERED_FONT_STREAM = 7;
  public static final int UNREADABLE_FONT_STREAM = 8;

  public static final int PGS_TRACK = 0;
  public static final int EMPTY_PGS_TRACK = 1;
  public static final int TEXT_TRACK_BESIDE_PGS = 2;

  private SubtitleExtractionFixture() {}

  /**
   * An extraction that holds every kind of result: an ASS track that lost lines, a right-to-left
   * SubRip track, a WebVTT track without cues, a subtitle file beside the media file, an image
   * subtitle track that failed, a delivered font and an unreadable font.
   */
  public static SubtitleExtraction.SubtitleExtractionBuilder extractedBuilder(UUID mediaFileId) {
    var tracks =
        List.of(
            new SubtitleTrackResult(
                inFileTrack(ASS_TRACK, 2).languageTag(Optional.of("en")).build(),
                SubtitleTrackOutcome.Extracted.builder()
                    .cueCount(812)
                    .lostLines(Map.of(LostLineReason.NOT_UTF8, 3L, LostLineReason.ASS_DRAWING, 12L))
                    .originalDocument(Optional.of(OriginalDocumentFormat.ASS))
                    .build()),
            new SubtitleTrackResult(
                inFileTrack(RIGHT_TO_LEFT_SUBRIP_TRACK, 3)
                    .languageTag(Optional.of("ar"))
                    .rightToLeft(true)
                    .build(),
                SubtitleTrackOutcome.Extracted.builder()
                    .cueCount(640)
                    .originalDocument(Optional.of(OriginalDocumentFormat.SUBRIP))
                    .build()),
            new SubtitleTrackResult(
                inFileTrack(EMPTY_WEBVTT_TRACK, 4).build(),
                SubtitleTrackOutcome.Extracted.builder().cueCount(0).build()),
            new SubtitleTrackResult(
                SubtitleExtractionTrack.builder()
                    .trackNumber(SUBTITLE_FILE_TRACK)
                    .source(
                        new SubtitleTrackSource.SubtitleFile(
                            URI.create("file:///library/Movie%20(2026)/Movie%20(2026).fr.srt")))
                    .languageTag(Optional.of("fr"))
                    .build(),
                SubtitleTrackOutcome.Extracted.builder()
                    .cueCount(25)
                    .originalDocument(Optional.of(OriginalDocumentFormat.SUBRIP))
                    .build()),
            new SubtitleTrackResult(
                inFileTrack(IMAGE_TRACK, 5).languageTag(Optional.of("de")).build(),
                new SubtitleTrackOutcome.Failed(SubtitleTrackFailureReason.IMAGE_SUBTITLE_CODEC)));
    var fonts =
        List.of(
            SubtitleFont.builder()
                .streamIndex(DELIVERED_FONT_STREAM)
                .fileName(Optional.of("Gandhi Sans Bold.otf"))
                .mediaType(Optional.of("font/otf"))
                .outcome(new SubtitleFontOutcome.Delivered(81_920))
                .build(),
            SubtitleFont.builder()
                .streamIndex(UNREADABLE_FONT_STREAM)
                .mediaType(Optional.of("application/x-truetype-font"))
                .outcome(new SubtitleFontOutcome.Failed(SubtitleFontFailureReason.UNREADABLE))
                .build());
    return baseBuilder(mediaFileId, tracks.stream().map(SubtitleTrackResult::track).toList())
        .outcome(new SubtitleExtractionOutcome.Extracted(tracks, fonts));
  }

  /** An extraction whose attempts all failed, so it holds one failure for the whole extraction. */
  public static SubtitleExtraction.SubtitleExtractionBuilder failedBuilder(UUID mediaFileId) {
    return baseBuilder(mediaFileId, List.of(inFileTrack(ASS_TRACK, 2).build()))
        .outcome(
            new SubtitleExtractionOutcome.Failed(SubtitleExtractionFailureReason.EXECUTION_FAILED));
  }

  /**
   * An extraction of version 3 that holds a PGS track with its SUP document, a PGS track whose SUP
   * document was empty, and a SubRip track.
   */
  public static SubtitleExtraction.SubtitleExtractionBuilder withPgsTracksBuilder(
      UUID mediaFileId) {
    var tracks =
        List.of(
            new SubtitleTrackResult(
                pgsTrack(PGS_TRACK, 2).languageTag(Optional.of("en")).build(),
                SubtitleTrackOutcome.Extracted.builder()
                    .originalDocument(Optional.of(OriginalDocumentFormat.PGS))
                    .build()),
            new SubtitleTrackResult(
                pgsTrack(EMPTY_PGS_TRACK, 3).languageTag(Optional.of("de")).build(),
                SubtitleTrackOutcome.Extracted.builder().build()),
            new SubtitleTrackResult(
                inFileTrack(TEXT_TRACK_BESIDE_PGS, 4).languageTag(Optional.of("fr")).build(),
                SubtitleTrackOutcome.Extracted.builder()
                    .cueCount(25)
                    .originalDocument(Optional.of(OriginalDocumentFormat.SUBRIP))
                    .build()));
    return baseBuilder(mediaFileId, tracks.stream().map(SubtitleTrackResult::track).toList())
        .extractionVersion(PGS_EXTRACTION_VERSION)
        .inputsDigest(
            inputsOf(tracks.stream().map(SubtitleTrackResult::track).toList())
                .extractionVersion(PGS_EXTRACTION_VERSION)
                .build()
                .digest())
        .outcome(new SubtitleExtractionOutcome.Extracted(tracks, List.of()));
  }

  /** The extraction of a media file without a text track. */
  public static SubtitleExtraction.SubtitleExtractionBuilder withoutTracksBuilder(
      UUID mediaFileId) {
    return baseBuilder(mediaFileId, List.of())
        .outcome(new SubtitleExtractionOutcome.Extracted(List.of(), List.of()));
  }

  public static SubtitleExtractionTrack.SubtitleExtractionTrackBuilder inFileTrack(
      int trackNumber, int streamIndex) {
    return SubtitleExtractionTrack.builder()
        .trackNumber(trackNumber)
        .source(new SubtitleTrackSource.InFileStream(streamIndex));
  }

  /** A track that reads the subtitle file at this path. */
  public static SubtitleExtractionTrack.SubtitleExtractionTrackBuilder subtitleFileTrack(
      int trackNumber, Path subtitleFile) {
    return SubtitleExtractionTrack.builder()
        .trackNumber(trackNumber)
        .source(
            new SubtitleTrackSource.SubtitleFile(URI.create(FilepathCodec.encode(subtitleFile))));
  }

  public static SubtitleExtractionTrack.SubtitleExtractionTrackBuilder captionTrack(
      int trackNumber, int videoStreamIndex) {
    return SubtitleExtractionTrack.builder()
        .trackNumber(trackNumber)
        .source(new SubtitleTrackSource.VideoStreamCaptions(videoStreamIndex));
  }

  public static SubtitleExtractionTrack.SubtitleExtractionTrackBuilder pgsTrack(
      int trackNumber, int streamIndex) {
    return SubtitleExtractionTrack.builder()
        .trackNumber(trackNumber)
        .source(new SubtitleTrackSource.InFilePgsStream(streamIndex));
  }

  private static SubtitleExtraction.SubtitleExtractionBuilder baseBuilder(
      UUID mediaFileId, List<SubtitleExtractionTrack> tracks) {
    return SubtitleExtraction.builder()
        .mediaFileId(mediaFileId)
        .attemptId(UUID.randomUUID())
        .snapshot(SNAPSHOT)
        .extractionVersion(EXTRACTION_VERSION)
        .inputsDigest(inputsOf(tracks).build().digest());
  }

  private static SubtitleExtractionInputs.SubtitleExtractionInputsBuilder inputsOf(
      List<SubtitleExtractionTrack> tracks) {
    return SubtitleExtractionInputs.builder()
        .snapshot(SNAPSHOT)
        .extractionVersion(EXTRACTION_VERSION)
        .tracks(tracks);
  }
}
