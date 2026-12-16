package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.inFileTrack;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.pgsTrack;
import static com.streamarr.server.fixtures.WorkerSubtitleReportCall.DATA_LENGTH_LIMIT_BYTES;
import static com.streamarr.server.fixtures.WorkerSubtitleReportCall.attemptFailure;
import static com.streamarr.server.fixtures.WorkerSubtitleReportCall.documentHeader;
import static com.streamarr.server.fixtures.WorkerSubtitleReportCall.extractedTrack;
import static com.streamarr.server.fixtures.WorkerSubtitleReportCall.failedTrack;
import static com.streamarr.server.fixtures.WorkerSubtitleReportCall.fontHeader;
import static com.streamarr.server.fixtures.WorkerSubtitleReportCall.trackResults;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_ASS;
import static com.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_PGS;
import static com.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_SUBRIP;
import static com.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_UNSPECIFIED;
import static com.streamarr.transcode.v1.SubtitleDocumentFormat.SUBTITLE_DOCUMENT_FORMAT_WEBVTT;
import static com.streamarr.transcode.v1.SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_IMAGE_SUBTITLE_CODEC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.google.protobuf.ByteString;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.subtitle.LostLineReason;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.domain.subtitle.SubtitleExtractionFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.domain.subtitle.SubtitleFont;
import com.streamarr.server.domain.subtitle.SubtitleFontFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleFontOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fixtures.LoopbackProbeWorker;
import com.streamarr.server.fixtures.SubtitleExtractionFixture;
import com.streamarr.server.fixtures.WorkerSubtitleReportCall;
import com.streamarr.server.properties.SubtitleProperties;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportLimits;
import com.streamarr.server.services.subtitle.SubtitleAttemptFile;
import com.streamarr.server.services.subtitle.SubtitleAttemptFolder;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttempt;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttemptEnd;
import com.streamarr.server.services.subtitle.SubtitleExtractionCapacity;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.ExtractedSubtitleTrack;
import com.streamarr.transcode.v1.ReportSubtitleExtractionAttemptRequest;
import com.streamarr.transcode.v1.ReportSubtitleExtractionAttemptResponse;
import com.streamarr.transcode.v1.SubtitleDocumentMetadata;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptReportMetadata;
import com.streamarr.transcode.v1.SubtitleExtractionAttemptResult;
import com.streamarr.transcode.v1.SubtitleExtractionFailure;
import com.streamarr.transcode.v1.SubtitleFontFailure;
import com.streamarr.transcode.v1.SubtitleTrackFailure;
import com.streamarr.transcode.v1.Uuid;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Remote subtitle extraction report")
class RemoteSubtitleExtractionReportTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final int DOCUMENT_LENGTH_LIMIT_BYTES = 150_000;
  private static final int ASS_DOCUMENT_LENGTH_LIMIT_BYTES = 200_000;
  private static final int FONT_LENGTH_LIMIT_BYTES = 70_000;
  private static final int PGS_DOCUMENT_LENGTH_LIMIT_BYTES = 300_000;
  // The server's limit of encoded bytes for one request of any call (ADR 0062).
  private static final int MESSAGE_LENGTH_LIMIT_BYTES = 131_072;
  // 257 characters, but 514 bytes of UTF-8: over the limit of 512 bytes.
  private static final String OVER_512_BYTES_OF_UTF8 = "é".repeat(257);
  // Tracks at positions 0, 1 and 2 of the request, whose track numbers differ from them.
  private static final List<SubtitleExtractionTrack> TRACKS =
      List.of(
          inFileTrack(3, 2).languageTag(Optional.of("en")).build(),
          inFileTrack(8, 4).build(),
          inFileTrack(11, 6).build());

  // A text track and a PGS track at positions 0 and 1 of the request.
  private static final List<SubtitleExtractionTrack> TEXT_AND_PGS_TRACKS =
      List.of(inFileTrack(3, 2).build(), pgsTrack(5, 4).build());
  // Over the document length limit and within the PGS document length limit.
  private static final ByteString SUP_DOCUMENT = content("PG ", DOCUMENT_LENGTH_LIMIT_BYTES + 1);
  // Over the document length limit and at the ASS document length limit.
  private static final ByteString LONG_ASS_DOCUMENT =
      content(
          "Dialogue: 0,0:00:01.00,0:00:02.00,Karaoke,,0,0,0,,", ASS_DOCUMENT_LENGTH_LIMIT_BYTES);

  // The files of the full report. The first WebVTT document and the font are at their limits.
  private static final ByteString ASS_TRACK_WEBVTT =
      content("WEBVTT track 3 ", DOCUMENT_LENGTH_LIMIT_BYTES);
  private static final ByteString ASS_TRACK_ORIGINAL = content("[Script Info] ", 900);
  private static final ByteString SUBRIP_TRACK_WEBVTT = content("WEBVTT track 8 ", 700);
  private static final ByteString SUBRIP_TRACK_ORIGINAL = content("1 00:00:01,000 ", 500);
  private static final ByteString FONT = content("OTTO ", FONT_LENGTH_LIMIT_BYTES);
  // A document of cues alone, which lacks the WEBVTT signature.
  private static final ByteString UNSIGNED_WEBVTT = content("00:00:01.000 --> 00:00:02.000 ", 700);

  @TempDir Path tempDir;

  @Test
  @DisplayName(
      "Should end the attempt with each track's outcome and each font when the worker reports"
          + " them")
  void shouldEndTheAttemptWithEachTracksOutcomeAndEachFontWhenTheWorkerReportsThem()
      throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      sendFullReport(running.report());

      assertThat(running.end())
          .contains(
              fullReportsEnd(
                  SubtitleTrackOutcome.Extracted.builder()
                      .cueCount(640)
                      .lostLines(Map.of(LostLineReason.OTHER, 2L))
                      .originalDocument(Optional.of(OriginalDocumentFormat.SUBRIP))
                      .build()));
    }
  }

  @Test
  @DisplayName(
      "Should store each document under its track's number and each delivered font under its"
          + " stream index when the worker reports them")
  void shouldStoreEachDocumentUnderItsTracksNumberAndEachDeliveredFontUnderItsStreamIndex()
      throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      assertThat(sendFullReport(running.report())).succeedsWithin(BOUND);

      assertThat(running.stored(new SubtitleAttemptFile.WebVttDocument(3)))
          .isEqualTo(ASS_TRACK_WEBVTT);
      assertThat(
              running.stored(
                  new SubtitleAttemptFile.OriginalDocument(3, OriginalDocumentFormat.ASS)))
          .isEqualTo(ASS_TRACK_ORIGINAL);
      assertThat(running.stored(new SubtitleAttemptFile.WebVttDocument(8)))
          .isEqualTo(SUBRIP_TRACK_WEBVTT);
      assertThat(
              running.stored(
                  new SubtitleAttemptFile.OriginalDocument(8, OriginalDocumentFormat.SUBRIP)))
          .isEqualTo(SUBRIP_TRACK_ORIGINAL);
      assertThat(running.stored(new SubtitleAttemptFile.Font(7))).isEqualTo(FONT);
    }
  }

  @Test
  @DisplayName(
      "Should answer with the attempt and the bytes of the documents and fonts that the server"
          + " accepted when the worker reports them")
  void shouldAnswerWithTheAttemptAndTheBytesOfTheDocumentsAndFontsThatTheServerAccepted()
      throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      var answer = sendFullReport(running.report());

      assertThat(answer)
          .succeedsWithin(BOUND)
          .isEqualTo(
              ReportSubtitleExtractionAttemptResponse.newBuilder()
                  .setSubtitleExtractionAttemptId(running.attemptId())
                  .setAcceptedLengthBytes(fullReportsBytes(SUBRIP_TRACK_WEBVTT))
                  .build());
    }
  }

  @Test
  @DisplayName("Should free the worker's unit when the server answers the report")
  void shouldFreeTheWorkersUnitWhenTheServerAnswersTheReport() throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      assertThat(running.extractor.hasFreeCapacity()).isFalse();

      var answer = running.report().finish(everyTrackFailed());

      assertThat(answer).succeedsWithin(BOUND);
      assertThat(running.extractor.hasFreeCapacity()).isTrue();
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("attemptFailures")
  @DisplayName(
      "Should end the attempt with the failure's reason when the worker reports a failure of the"
          + " whole attempt")
  void shouldEndTheAttemptWithTheFailuresReasonWhenTheWorkerReportsAFailureOfTheWholeAttempt(
      SubtitleExtractionFailure reported, SubtitleExtractionFailureReason reason) throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      running.report().finish(attemptFailure(reported));

      assertThat(running.end())
          .contains(
              new SubtitleExtractionAttemptEnd.Reported(
                  new SubtitleExtractionOutcome.Failed(reason)));
    }
  }

  static Stream<Arguments> attemptFailures() {
    return Stream.of(
        arguments(
            SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_UNSUPPORTED_VERSION,
            SubtitleExtractionFailureReason.UNSUPPORTED_VERSION),
        arguments(
            SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_INVALID_REQUEST,
            SubtitleExtractionFailureReason.INVALID_REQUEST),
        arguments(
            SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_EXECUTION_FAILED,
            SubtitleExtractionFailureReason.EXECUTION_FAILED),
        arguments(
            SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_UNSPECIFIED,
            SubtitleExtractionFailureReason.EXECUTION_FAILED));
  }

  @Test
  @DisplayName("Should leave the attempt untaken when the worker reports that it had no free unit")
  void shouldLeaveTheAttemptUntakenWhenTheWorkerReportsThatItHadNoFreeUnit() throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      running
          .report()
          .finish(
              attemptFailure(
                  SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_NO_FREE_CAPACITY));

      assertThat(running.end()).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should end each failed track with its failure's reason, reading an unspecified failure as"
          + " an extraction failure, when the worker reports failed tracks")
  void shouldEndEachFailedTrackWithItsFailuresReasonWhenTheWorkerReportsFailedTracks()
      throws Exception {
    var reported =
        List.of(
            SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_UNSPECIFIED,
            SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_SOURCE_UNAVAILABLE,
            SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_NOT_A_SUBTITLE_STREAM,
            SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_IMAGE_SUBTITLE_CODEC,
            SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_UNSUPPORTED_CODEC,
            SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_EXTRACTION_FAILED,
            SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_DOCUMENT_TOO_LARGE);
    var reasons =
        List.of(
            SubtitleTrackFailureReason.EXTRACTION_FAILED,
            SubtitleTrackFailureReason.SOURCE_UNAVAILABLE,
            SubtitleTrackFailureReason.NOT_A_SUBTITLE_STREAM,
            SubtitleTrackFailureReason.IMAGE_SUBTITLE_CODEC,
            SubtitleTrackFailureReason.UNSUPPORTED_CODEC,
            SubtitleTrackFailureReason.EXTRACTION_FAILED,
            SubtitleTrackFailureReason.DOCUMENT_TOO_LARGE);
    var tracks =
        IntStream.range(0, reported.size())
            .mapToObj(position -> inFileTrack(position * 2 + 1, position + 2).build())
            .toList();
    try (var running = runningAttempt(tracks)) {
      running
          .report()
          .finish(
              trackResults(reported.stream().map(WorkerSubtitleReportCall::failedTrack).toList()));

      assertThat(running.end())
          .contains(
              new SubtitleExtractionAttemptEnd.Reported(
                  new SubtitleExtractionOutcome.Extracted(
                      IntStream.range(0, tracks.size())
                          .mapToObj(
                              position ->
                                  new SubtitleTrackResult(
                                      tracks.get(position),
                                      new SubtitleTrackOutcome.Failed(reasons.get(position))))
                          .toList(),
                      List.of())));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("webVttDocumentsWithoutTheSignature")
  @DisplayName(
      "Should end the track as failed when its WebVTT document does not open with the WEBVTT"
          + " signature")
  void shouldEndTheTrackAsFailedWhenItsWebVttDocumentDoesNotOpenWithTheWebVttSignature(
      List<ByteString> chunks) throws Exception {
    var track = TRACKS.getFirst();
    try (var running = runningAttempt(List.of(track))) {
      reportOneExtractedTrack(running.report(), chunks);

      assertThat(running.end())
          .contains(
              reportedTrack(
                  track,
                  new SubtitleTrackOutcome.Failed(SubtitleTrackFailureReason.EXTRACTION_FAILED)));
    }
  }

  @Test
  @DisplayName(
      "Should keep the other tracks' outcomes and the fonts when one track's WebVTT document lacks"
          + " the signature")
  void shouldKeepTheOtherTracksOutcomesAndTheFontsWhenOneTracksWebVttDocumentLacksTheSignature()
      throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      sendFullReport(running.report(), UNSIGNED_WEBVTT);

      assertThat(running.end())
          .contains(
              fullReportsEnd(
                  new SubtitleTrackOutcome.Failed(SubtitleTrackFailureReason.EXTRACTION_FAILED)));
    }
  }

  @Test
  @DisplayName(
      "Should answer with the attempt and every accepted byte when one track's WebVTT document"
          + " lacks the signature")
  void shouldAnswerWithTheAttemptAndEveryAcceptedByteWhenOneTracksWebVttDocumentLacksTheSignature()
      throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      var answer = sendFullReport(running.report(), UNSIGNED_WEBVTT);

      assertThat(answer)
          .succeedsWithin(BOUND)
          .isEqualTo(
              ReportSubtitleExtractionAttemptResponse.newBuilder()
                  .setSubtitleExtractionAttemptId(running.attemptId())
                  .setAcceptedLengthBytes(fullReportsBytes(UNSIGNED_WEBVTT))
                  .build());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("webVttDocumentsWithTheSignature")
  @DisplayName(
      "Should end the track as extracted when its WebVTT document opens with the WEBVTT signature")
  void shouldEndTheTrackAsExtractedWhenItsWebVttDocumentOpensWithTheWebVttSignature(
      List<ByteString> chunks) throws Exception {
    var track = TRACKS.getFirst();
    try (var running = runningAttempt(List.of(track))) {
      reportOneExtractedTrack(running.report(), chunks);

      assertThat(running.end())
          .contains(
              reportedTrack(
                  track,
                  SubtitleTrackOutcome.Extracted.builder()
                      .cueCount(1)
                      .lostLines(
                          Map.of(
                              LostLineReason.NOT_UTF8, 0L,
                              LostLineReason.ASS_DRAWING, 0L,
                              LostLineReason.OTHER, 0L))
                      .originalDocument(Optional.empty())
                      .build()));
    }
  }

  @Test
  @DisplayName(
      "Should store an ASS document over the document length limit and end its track extracted"
          + " with it when the document is within the ASS document length limit")
  void shouldStoreALongAssDocumentAndEndItsTrackExtractedWhenItIsWithinTheAssDocumentLimit()
      throws Exception {
    var track = TRACKS.getFirst();
    try (var running = runningAttempt(List.of(track))) {
      var answer =
          running
              .report()
              .document(0, SUBTITLE_DOCUMENT_FORMAT_WEBVTT, content("WEBVTT ", 100))
              .document(0, SUBTITLE_DOCUMENT_FORMAT_ASS, LONG_ASS_DOCUMENT)
              .finish(trackResults(extractedTrackResult()));

      assertThat(answer).succeedsWithin(BOUND);
      assertThat(
              running.stored(
                  new SubtitleAttemptFile.OriginalDocument(
                      track.trackNumber(), OriginalDocumentFormat.ASS)))
          .isEqualTo(LONG_ASS_DOCUMENT);
      assertThat(running.end())
          .contains(
              reportedTrack(
                  track,
                  SubtitleTrackOutcome.Extracted.builder()
                      .cueCount(1)
                      .lostLines(
                          Map.of(
                              LostLineReason.NOT_UTF8, 0L,
                              LostLineReason.ASS_DRAWING, 0L,
                              LostLineReason.OTHER, 0L))
                      .originalDocument(Optional.of(OriginalDocumentFormat.ASS))
                      .build()));
    }
  }

  @Test
  @DisplayName(
      "Should store and keep each delivered font when the worker reports the only ASS track as too"
          + " large")
  void shouldStoreAndKeepEachDeliveredFontWhenTheWorkerReportsTheOnlyAssTrackAsTooLarge()
      throws Exception {
    var track = TRACKS.getFirst();
    try (var running = runningAttempt(List.of(track))) {
      var answer =
          running
              .report()
              .font(fontHeader(7).setFileName("Example Sans.otf").setMediaType("font/otf"), FONT)
              .finish(
                  trackResults(
                      failedTrack(SubtitleTrackFailure.SUBTITLE_TRACK_FAILURE_DOCUMENT_TOO_LARGE)));

      assertThat(answer).succeedsWithin(BOUND);
      assertThat(running.stored(new SubtitleAttemptFile.Font(7))).isEqualTo(FONT);
      assertThat(running.end())
          .contains(
              new SubtitleExtractionAttemptEnd.Reported(
                  new SubtitleExtractionOutcome.Extracted(
                      List.of(
                          new SubtitleTrackResult(
                              track,
                              new SubtitleTrackOutcome.Failed(
                                  SubtitleTrackFailureReason.DOCUMENT_TOO_LARGE))),
                      List.of(
                          SubtitleFont.builder()
                              .streamIndex(7)
                              .fileName(Optional.of("Example Sans.otf"))
                              .mediaType(Optional.of("font/otf"))
                              .outcome(new SubtitleFontOutcome.Delivered(FONT.size()))
                              .build()))));
    }
  }

  @Test
  @DisplayName(
      "Should end each failed font with its failure's reason, reading an unspecified failure as"
          + " unreadable, when the worker reports failed fonts")
  void shouldEndEachFailedFontWithItsFailuresReasonWhenTheWorkerReportsFailedFonts()
      throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      running
          .report()
          .header(fontHeader(5).setFailure(SubtitleFontFailure.SUBTITLE_FONT_FAILURE_TOO_LARGE))
          .header(fontHeader(6).setFailure(SubtitleFontFailure.SUBTITLE_FONT_FAILURE_UNREADABLE))
          .header(fontHeader(7).setFailure(SubtitleFontFailure.SUBTITLE_FONT_FAILURE_UNSPECIFIED))
          .finish(everyTrackFailed());

      assertThat(running.end())
          .contains(
              new SubtitleExtractionAttemptEnd.Reported(
                  new SubtitleExtractionOutcome.Extracted(
                      everyTrackFailedResults(),
                      List.of(
                          failedFont(5, SubtitleFontFailureReason.TOO_LARGE),
                          failedFont(6, SubtitleFontFailureReason.UNREADABLE),
                          failedFont(7, SubtitleFontFailureReason.UNREADABLE)))));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource({
    "emptyDocumentsAndFonts",
    "negativeCounts",
    "brokenHeaders",
    "brokenChunks",
    "brokenResults",
    "requestsOutOfOrder"
  })
  @DisplayName(
      "Should end the call with INVALID_ARGUMENT and the attempt without a report when the report"
          + " breaks a rule")
  void shouldEndTheCallWithInvalidArgumentAndTheAttemptWithoutAReportWhenTheReportBreaksARule(
      BrokenReport report) throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      var call = running.report();

      report.sendAfterTheMetadata(call);

      assertEndedWith(call.halfClose(), Status.Code.INVALID_ARGUMENT);
      assertThat(running.end()).contains(new SubtitleExtractionAttemptEnd.EndedWithoutReport());
    }
  }

  @Test
  @DisplayName(
      "Should store a PGS track's SUP document and end the track extracted with it when the worker"
          + " reports it")
  void shouldStoreAPgsTracksSupDocumentAndEndTheTrackExtractedWithItWhenTheWorkerReportsIt()
      throws Exception {
    try (var running = runningAttempt(TEXT_AND_PGS_TRACKS)) {
      var answer =
          running
              .report()
              .document(0, SUBTITLE_DOCUMENT_FORMAT_WEBVTT, content("WEBVTT ", 100))
              .document(1, SUBTITLE_DOCUMENT_FORMAT_PGS, SUP_DOCUMENT)
              .finish(trackResults(extractedTrackResult(), pgsTrackExtracted()));

      assertThat(answer).succeedsWithin(BOUND);
      assertThat(
              running.stored(
                  new SubtitleAttemptFile.OriginalDocument(5, OriginalDocumentFormat.PGS)))
          .isEqualTo(SUP_DOCUMENT);
      assertThat(running.end())
          .contains(
              textAndPgsTracksEnd(
                  SubtitleTrackOutcome.Extracted.builder()
                      .cueCount(0)
                      .originalDocument(Optional.of(OriginalDocumentFormat.PGS))
                      .build()));
    }
  }

  @Test
  @DisplayName(
      "Should end a PGS track extracted without a document when the worker reports it extracted"
          + " without a SUP document")
  void shouldEndAPgsTrackExtractedWithoutADocumentWhenTheWorkerReportsItWithoutASupDocument()
      throws Exception {
    try (var running = runningAttempt(TEXT_AND_PGS_TRACKS)) {
      var answer =
          running
              .report()
              .document(0, SUBTITLE_DOCUMENT_FORMAT_WEBVTT, content("WEBVTT ", 100))
              .finish(trackResults(extractedTrackResult(), pgsTrackExtracted()));

      assertThat(answer).succeedsWithin(BOUND);
      assertThat(running.end())
          .contains(textAndPgsTracksEnd(SubtitleTrackOutcome.Extracted.builder().build()));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("brokenPgsTrackReports")
  @DisplayName(
      "Should end the call with INVALID_ARGUMENT and the attempt without a report when the report"
          + " of a PGS track breaks a rule")
  void shouldEndTheCallWithInvalidArgumentWhenTheReportOfAPgsTrackBreaksARule(BrokenReport report)
      throws Exception {
    try (var running = runningAttempt(TEXT_AND_PGS_TRACKS)) {
      var call = running.report();

      report.sendAfterTheMetadata(call);

      assertEndedWith(call.halfClose(), Status.Code.INVALID_ARGUMENT);
      assertThat(running.end()).contains(new SubtitleExtractionAttemptEnd.EndedWithoutReport());
    }
  }

  static Stream<Arguments> brokenPgsTrackReports() {
    return Stream.of(
        broken(
            "a SUP document over the PGS document length limit",
            call ->
                extractTextAndPgsTrack(
                    call.document(
                        1,
                        SUBTITLE_DOCUMENT_FORMAT_PGS,
                        content("PG ", PGS_DOCUMENT_LENGTH_LIMIT_BYTES + 1)))),
        broken(
            "a WebVTT document of a PGS track",
            call ->
                extractTextAndPgsTrack(
                    call.document(1, SUBTITLE_DOCUMENT_FORMAT_WEBVTT, content("WEBVTT ", 100)))),
        broken(
            "a SubRip document of a PGS track",
            call ->
                extractTextAndPgsTrack(call.document(1, SUBTITLE_DOCUMENT_FORMAT_SUBRIP, cue()))),
        broken(
            "two SUP documents of one PGS track",
            call ->
                extractTextAndPgsTrack(
                    call.document(1, SUBTITLE_DOCUMENT_FORMAT_PGS, cue())
                        .document(1, SUBTITLE_DOCUMENT_FORMAT_PGS, cue()))));
  }

  static Stream<Arguments> emptyDocumentsAndFonts() {
    return Stream.of(
        broken(
            "a document of 0 bytes",
            call ->
                extractEveryTrack(
                    call.document(0, SUBTITLE_DOCUMENT_FORMAT_ASS, ByteString.EMPTY))),
        broken(
            "a delivered font of 0 bytes",
            call -> extractEveryTrack(call.font(fontHeader(7), ByteString.EMPTY))));
  }

  static Stream<Arguments> negativeCounts() {
    return Stream.of(
        firstTrackBroken(
            "a negative cue count", ExtractedSubtitleTrack.newBuilder().setCueCount(-1)),
        firstTrackBroken(
            "a negative count of lines that are not UTF-8",
            extractedTrackWithACue().setLostNotUtf8LineCount(-1)),
        firstTrackBroken(
            "a negative count of ASS drawing lines",
            extractedTrackWithACue().setLostAssDrawingLineCount(-1)),
        firstTrackBroken(
            "a negative count of lines lost for another reason",
            extractedTrackWithACue().setLostOtherLineCount(-1)));
  }

  static Stream<Arguments> brokenHeaders() {
    return Stream.of(
        broken(
            "a document of a track that the request does not hold",
            call -> extractEveryTrack(call.document(3, SUBTITLE_DOCUMENT_FORMAT_WEBVTT, cue()))),
        broken(
            "a document without a format",
            call ->
                extractEveryTrack(call.document(0, SUBTITLE_DOCUMENT_FORMAT_UNSPECIFIED, cue()))),
        broken(
            "a PGS document of a text track",
            call -> extractEveryTrack(call.document(0, SUBTITLE_DOCUMENT_FORMAT_PGS, cue()))),
        broken(
            "a SubRip document over the document length limit",
            call ->
                extractEveryTrack(
                    call.document(
                        0,
                        SUBTITLE_DOCUMENT_FORMAT_SUBRIP,
                        content("1 ", DOCUMENT_LENGTH_LIMIT_BYTES + 1)))),
        broken(
            "a WebVTT document over the document length limit and within the ASS document length"
                + " limit",
            call ->
                webVtts(
                        call.document(
                            0,
                            SUBTITLE_DOCUMENT_FORMAT_WEBVTT,
                            content("WEBVTT ", DOCUMENT_LENGTH_LIMIT_BYTES + 1)),
                        1,
                        2)
                    .result(everyTrackExtracted())),
        broken(
            "an ASS document over the ASS document length limit",
            call ->
                extractEveryTrack(
                    call.document(
                        0,
                        SUBTITLE_DOCUMENT_FORMAT_ASS,
                        content("[Script Info] ", ASS_DOCUMENT_LENGTH_LIMIT_BYTES + 1)))),
        broken(
            "a delivered font over the font length limit",
            call ->
                extractEveryTrack(
                    call.font(fontHeader(7), content("OTTO ", FONT_LENGTH_LIMIT_BYTES + 1)))),
        broken(
            "two WebVTT documents of one track",
            call -> webVtts(call, 0, 0, 1, 2).result(everyTrackExtracted())),
        broken(
            "two original documents of one track",
            call ->
                extractEveryTrack(
                    call.document(0, SUBTITLE_DOCUMENT_FORMAT_SUBRIP, cue())
                        .document(0, SUBTITLE_DOCUMENT_FORMAT_ASS, cue()))),
        broken(
            "two fonts of one attachment stream",
            call -> extractEveryTrack(call.font(fontHeader(7), cue()).font(fontHeader(7), cue()))),
        broken(
            "a font file name over 512 bytes of UTF-8",
            call ->
                extractEveryTrack(
                    call.font(fontHeader(7).setFileName(OVER_512_BYTES_OF_UTF8), cue()))),
        broken(
            "a font media type over 512 bytes of UTF-8",
            call ->
                extractEveryTrack(
                    call.font(fontHeader(7).setMediaType(OVER_512_BYTES_OF_UTF8), cue()))),
        broken("a font without an outcome", call -> extractEveryTrack(call.header(fontHeader(7)))));
  }

  static Stream<Arguments> brokenChunks() {
    var overTheDataLimit = DATA_LENGTH_LIMIT_BYTES + 1;
    return Stream.of(
        broken(
            "a chunk over the data length limit",
            call ->
                extractEveryTrack(
                    call.header(originalHeader(overTheDataLimit))
                        .data(content("x", overTheDataLimit)))),
        broken(
            "a chunk of 0 bytes",
            call ->
                extractEveryTrack(
                    call.header(originalHeader(2)).data(ByteString.EMPTY).data(content("x", 2)))),
        broken(
            "more bytes than the header states",
            call -> extractEveryTrack(call.header(originalHeader(2)).data(content("x", 3)))),
        broken(
            "fewer bytes than the header states before the next header",
            call -> extractEveryTrack(call.header(originalHeader(2)).data(content("x", 1)))),
        broken(
            "fewer bytes than the header states before a font's header",
            call ->
                extractEveryTrack(
                    call.header(originalHeader(2))
                        .data(content("x", 1))
                        .font(fontHeader(7), cue()))),
        broken(
            "fewer bytes than the header states before the result",
            call ->
                webVtts(call, 0, 1, 2)
                    .header(originalHeader(2))
                    .data(content("x", 1))
                    .result(everyTrackExtracted())),
        broken(
            "a chunk of a failed font",
            call ->
                extractEveryTrack(
                    call.header(
                            fontHeader(9)
                                .setFailure(SubtitleFontFailure.SUBTITLE_FONT_FAILURE_TOO_LARGE))
                        .data(cue()))),
        broken("a chunk without a header", call -> extractEveryTrack(call.data(cue()))));
  }

  // WebVTT's signature is an optional byte order mark, then WEBVTT, then a space, a tab, a line
  // end or the document's end.
  static Stream<Arguments> webVttDocumentsWithoutTheSignature() {
    return Stream.of(
        chunked("cues without a signature", "00:00:01.000 --> 00:00:02.000\nHello\n"),
        chunked("a lowercase signature", "webvtt\n\n00:00:01.000 --> 00:00:02.000\nHello\n"),
        chunked("a blank line before the signature", "\nWEBVTT\n"),
        chunked("a byte order mark before cues", "\uFEFF00:00:01.000 --> 00:00:02.000\nHi\n"),
        chunked("a signature that runs into a word, in two chunks", "WEBVTT", "X\n"));
  }

  static Stream<Arguments> webVttDocumentsWithTheSignature() {
    return Stream.of(
        chunked("the signature alone", "WEBVTT"),
        chunked("a byte order mark before the signature", "\uFEFFWEBVTT\n"),
        chunked("a signature ended by a carriage return", "WEBVTT\r\n"),
        chunked("a signature and a title after a tab", "WEBVTT\tTitle\n"),
        chunked("a signature split across two chunks", "WEB", "VTT\n\nNOTE\n"));
  }

  private static Arguments chunked(String name, String... chunks) {
    return arguments(named(name, Stream.of(chunks).map(ByteString::copyFromUtf8).toList()));
  }

  static Stream<Arguments> brokenResults() {
    return Stream.of(
        broken(
            "fewer track results than the request has tracks",
            call ->
                webVtts(call, 0, 1, 2)
                    .result(trackResults(extractedTrackResult(), extractedTrackResult()))),
        broken(
            "more track results than the request has tracks",
            call ->
                webVtts(call, 0, 1, 2)
                    .result(
                        trackResults(
                            extractedTrackResult(),
                            extractedTrackResult(),
                            extractedTrackResult(),
                            failedTrack(SUBTITLE_TRACK_FAILURE_IMAGE_SUBTITLE_CODEC)))),
        broken(
            "an extracted track without its WebVTT document",
            call -> webVtts(call, 0, 1).result(everyTrackExtracted())),
        broken(
            "a failed track with a document",
            call ->
                webVtts(call, 0, 1, 2)
                    .result(
                        trackResults(
                            extractedTrackResult(),
                            extractedTrackResult(),
                            failedTrack(SUBTITLE_TRACK_FAILURE_IMAGE_SUBTITLE_CODEC)))),
        broken(
            "a failed attempt with a document", call -> webVtts(call, 0).result(executionFailed())),
        broken(
            "a failed attempt with a font",
            call -> call.font(fontHeader(7), cue()).result(executionFailed())),
        broken(
            "a track result without an outcome",
            call ->
                webVtts(call, 0, 1, 2)
                    .result(
                        trackResults(
                            extractedTrackResult(),
                            extractedTrackResult(),
                            extractedTrackResult().clearOutcome()))),
        broken(
            "a result without an outcome",
            call -> webVtts(call, 0, 1, 2).result(everyTrackExtracted().clearOutcome())));
  }

  static Stream<Arguments> requestsOutOfOrder() {
    return Stream.of(
        broken(
            "a second metadata",
            call ->
                extractEveryTrack(
                    call.send(
                        ReportSubtitleExtractionAttemptRequest.newBuilder()
                            .setMetadata(
                                SubtitleExtractionAttemptReportMetadata.getDefaultInstance())
                            .build()))),
        broken(
            "a request without a frame",
            call ->
                extractEveryTrack(
                    call.send(ReportSubtitleExtractionAttemptRequest.getDefaultInstance()))),
        broken("a request after the result", call -> extractEveryTrack(call).data(cue())),
        broken("a second result", call -> extractEveryTrack(call).result(everyTrackExtracted())),
        broken("no result", call -> webVtts(call, 0, 1, 2)));
  }

  @Test
  @DisplayName(
      "Should end the call with RESOURCE_EXHAUSTED and the attempt without a report when a request"
          + " is over the message limit")
  void shouldEndTheCallWithResourceExhaustedAndTheAttemptWithoutAReportWhenARequestIsOverTheLimit()
      throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      var call =
          running
              .report()
              .header(
                  documentHeader(0, SUBTITLE_DOCUMENT_FORMAT_WEBVTT)
                      .setContentLengthBytes(MESSAGE_LENGTH_LIMIT_BYTES))
              .data(content("WEBVTT ", MESSAGE_LENGTH_LIMIT_BYTES));

      assertEndedWith(call.halfClose(), Status.Code.RESOURCE_EXHAUSTED);
      assertThat(running.end()).contains(new SubtitleExtractionAttemptEnd.EndedWithoutReport());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("callsWithoutMetadataFirst")
  @DisplayName(
      "Should refuse the call with INVALID_ARGUMENT and keep the attempt when the call does not"
          + " start with the metadata")
  void shouldRefuseTheCallWithInvalidArgumentAndKeepTheAttemptWhenItDoesNotStartWithMetadata(
      Function<WorkerSubtitleReportCall, CompletableFuture<?>> send) throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      var refused = send.apply(running.worker.openSubtitleReportCall());

      assertEndedWith(refused, Status.Code.INVALID_ARGUMENT);
      assertThat(running.report().finish(everyTrackFailed())).succeedsWithin(BOUND);
    }
  }

  static Stream<Arguments> callsWithoutMetadataFirst() {
    return Stream.of(
        withoutMetadata("a chunk first", call -> call.data(cue()).halfClose()),
        withoutMetadata("no request", WorkerSubtitleReportCall::halfClose));
  }

  // Gives each lambda its type, which named() cannot infer.
  private static Arguments withoutMetadata(
      String name, Function<WorkerSubtitleReportCall, CompletableFuture<?>> send) {
    return arguments(named(name, send));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("metadataOfAnotherAttempt")
  @DisplayName(
      "Should refuse the call with PERMISSION_DENIED when its metadata names an attempt that the"
          + " worker session does not run")
  void shouldRefuseTheCallWithPermissionDeniedWhenItsMetadataNamesAnAttemptTheSessionDoesNotRun(
      UnaryOperator<SubtitleExtractionAttemptReportMetadata.Builder> change) throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      var metadata =
          change
              .apply(running.worker.subtitleReportMetadata(running.attemptId()).toBuilder())
              .build();

      var answer = running.worker.reportSubtitleExtraction(metadata).finish(everyTrackFailed());

      assertEndedWith(answer, Status.Code.PERMISSION_DENIED);
    }
  }

  static Stream<Arguments> metadataOfAnotherAttempt() {
    return Stream.of(
        changed(
            "an attempt that the session does not run",
            metadata -> metadata.setSubtitleExtractionAttemptId(randomId())),
        changed("another worker session", metadata -> metadata.setWorkerSessionId(randomId())),
        changed(
            "another worker",
            metadata ->
                metadata.setWorker(metadata.getWorker().toBuilder().setWorkerId(randomId()))),
        changed(
            "another boot of the worker",
            metadata ->
                metadata.setWorker(metadata.getWorker().toBuilder().setBootId(randomId()))));
  }

  @Test
  @DisplayName(
      "Should refuse a second report call with ALREADY_EXISTS when a report call of the attempt is"
          + " open")
  void shouldRefuseASecondReportCallWithAlreadyExistsWhenAReportCallOfTheAttemptIsOpen()
      throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      var calls = running.twoReportCalls();

      assertEndedWith(calls.refused().answer(), Status.Code.ALREADY_EXISTS);
      calls.open().cancel();
    }
  }

  @Test
  @DisplayName(
      "Should refuse the report with PERMISSION_DENIED when the worker has ended the attempt"
          + " without a report")
  void shouldRefuseTheReportWithPermissionDeniedWhenTheWorkerHasEndedTheAttemptWithoutAReport()
      throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      running.worker.endSubtitleExtractionWithoutReport(running.attemptId());
      assertThat(running.end()).contains(new SubtitleExtractionAttemptEnd.EndedWithoutReport());

      var answer = running.report().finish(everyTrackFailed());

      assertEndedWith(answer, Status.Code.PERMISSION_DENIED);
    }
  }

  @Test
  @DisplayName(
      "Should end the open report call with PERMISSION_DENIED when the worker ends the attempt"
          + " without a report")
  void shouldEndTheOpenReportCallWithPermissionDeniedWhenTheWorkerEndsTheAttemptWithoutAReport()
      throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      var call = running.twoReportCalls().open();

      running.worker.endSubtitleExtractionWithoutReport(running.attemptId());

      assertEndedWith(call.answer(), Status.Code.PERMISSION_DENIED);
      assertThat(running.end()).contains(new SubtitleExtractionAttemptEnd.EndedWithoutReport());
    }
  }

  @Test
  @DisplayName("Should end the attempt without a report when the worker cancels its report call")
  void shouldEndTheAttemptWithoutAReportWhenTheWorkerCancelsItsReportCall() throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      var call = running.twoReportCalls().open();

      call.cancel();

      assertThat(running.end()).contains(new SubtitleExtractionAttemptEnd.EndedWithoutReport());
    }
  }

  @Test
  @DisplayName(
      "Should tell the worker to cancel and end the open report call with CANCELLED when the"
          + " server stops waiting for the attempt")
  void shouldTellTheWorkerToCancelAndEndTheOpenReportCallWithCancelledWhenTheServerStopsWaiting()
      throws Exception {
    try (var running = runningAttempt(TRACKS)) {
      var call = running.twoReportCalls().open();

      running.extraction.interrupt();

      assertThat(running.end()).isEmpty();
      assertThat(running.worker.nextResponse().hasCancelSubtitleExtraction()).isTrue();
      assertEndedWith(call.answer(), Status.Code.CANCELLED);
    }
  }

  @Test
  @DisplayName(
      "Should refuse the call with CANCELLED when the server has cancelled the attempt after its"
          + " timeout")
  void shouldRefuseTheCallWithCancelledWhenTheServerHasCancelledTheAttemptAfterItsTimeout()
      throws Exception {
    var configuration = configuration().subtitleExtractionTimeout(Duration.ofNanos(1)).build();
    try (var running = runningAttempt(configuration, TRACKS)) {
      assertThat(running.end()).contains(new SubtitleExtractionAttemptEnd.EndedWithoutReport());
      assertThat(running.worker.nextResponse().hasCancelSubtitleExtraction()).isTrue();

      var answer = running.report().finish(everyTrackFailed());

      assertEndedWith(answer, Status.Code.CANCELLED);
    }
  }

  @Test
  @DisplayName(
      "Should end the attempt only after a held write ends when the server stops waiting for the"
          + " attempt")
  void shouldEndTheAttemptOnlyAfterAHeldWriteEndsWhenTheServerStopsWaitingForTheAttempt()
      throws Exception {
    var writes = new HeldWrites(subtitleProperties());
    try (var running = runningAttempt(writes)) {
      try {
        var call = running.report().document(0, SUBTITLE_DOCUMENT_FORMAT_WEBVTT, cue());
        writes.awaitHeld();

        running.extraction.interrupt();

        assertEndedWith(call.answer(), Status.Code.CANCELLED);
        assertThat(running.capacity())
            .isEqualTo(SubtitleExtractionCapacity.builder().waitedAttempts(1).build());
      } finally {
        writes.release();
      }

      assertThat(running.end()).isEmpty();
      assertThat(running.capacity())
          .isEqualTo(SubtitleExtractionCapacity.builder().freeUnits(1).build());
      running.deleteAttemptFiles();
      assertThat(running.storedFiles()).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should end the worker session without waiting for a held write when the server has stopped"
          + " waiting for the attempt")
  void shouldEndTheWorkerSessionWithoutWaitingForAHeldWriteWhenTheServerHasStoppedWaiting()
      throws Exception {
    var writes = new HeldWrites(subtitleProperties());
    try (var running = runningAttempt(writes)) {
      try {
        var call = running.report().document(0, SUBTITLE_DOCUMENT_FORMAT_WEBVTT, cue());
        writes.awaitHeld();
        running.extraction.interrupt();
        assertEndedWith(call.answer(), Status.Code.CANCELLED);

        running.worker.endSession();

        assertThat(running.worker.terminated()).succeedsWithin(BOUND).isEqualTo(Status.OK);
      } finally {
        writes.release();
      }

      assertThat(running.end()).isEmpty();
      running.deleteAttemptFiles();
      assertThat(running.storedFiles()).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Should accept another worker's session while a report call's write is held after its"
          + " worker session ended")
  void shouldAcceptAnotherWorkersSessionWhileAReportCallsWriteIsHeldAfterItsWorkerSessionEnded()
      throws Exception {
    var writes = new HeldWrites(subtitleProperties());
    try (var running = runningAttempt(writes)) {
      try {
        var call = running.report().document(0, SUBTITLE_DOCUMENT_FORMAT_WEBVTT, cue());
        writes.awaitHeld();
        running.worker.endSession();
        assertThat(running.worker.terminated()).succeedsWithin(BOUND).isEqualTo(Status.OK);

        try (var other = BoundedTask.start(() -> anotherWorker(running.server, running.sessions))) {
          other.await(BOUND).close();
        }

        assertEndedWith(call.answer(), Status.Code.PERMISSION_DENIED);
      } finally {
        writes.release();
      }

      assertThat(running.end()).isEmpty();
      running.deleteAttemptFiles();
      assertThat(running.storedFiles()).isEmpty();
    }
  }

  private static LoopbackProbeWorker anotherWorker(
      WorkerSessionServer server, WorkerSessions sessions) throws Exception {
    return LoopbackProbeWorker.builder()
        .sessions(sessions)
        .port(server.port())
        .workerId(UUID.randomUUID())
        .probeVersion(ProbeVersion.CURRENT)
        .backgroundProbeCapacity(1)
        .build();
  }

  @Test
  @DisplayName(
      "Should end the call with INTERNAL and leave the attempt untaken when the server cannot store"
          + " a document")
  void shouldEndTheCallWithInternalAndLeaveTheAttemptUntakenWhenTheServerCannotStoreADocument()
      throws Exception {
    // A file where the store keeps its folders.
    Files.createFile(tempDir.resolve("subtitles"));
    try (var running = runningAttempt(TRACKS)) {
      var answer = webVtts(running.report(), 0).halfClose();

      assertEndedWith(answer, Status.Code.INTERNAL);
      assertThat(running.end()).isEmpty();
    }
  }

  // Both extracted tracks' documents, a WebVTT document and a font over several chunks each, a
  // font that failed, and a result whose last track failed.
  private static CompletableFuture<ReportSubtitleExtractionAttemptResponse> sendFullReport(
      WorkerSubtitleReportCall call) {
    return sendFullReport(call, SUBRIP_TRACK_WEBVTT);
  }

  // The full report, with the given WebVTT document for the request's second track.
  private static CompletableFuture<ReportSubtitleExtractionAttemptResponse> sendFullReport(
      WorkerSubtitleReportCall call, ByteString secondWebVtt) {
    return call.document(0, SUBTITLE_DOCUMENT_FORMAT_WEBVTT, ASS_TRACK_WEBVTT)
        .document(0, SUBTITLE_DOCUMENT_FORMAT_ASS, ASS_TRACK_ORIGINAL)
        .font(fontHeader(7).setFileName("Gandhi Sans Bold.otf").setMediaType("font/otf"), FONT)
        .document(1, SUBTITLE_DOCUMENT_FORMAT_WEBVTT, secondWebVtt)
        .document(1, SUBTITLE_DOCUMENT_FORMAT_SUBRIP, SUBRIP_TRACK_ORIGINAL)
        .header(
            fontHeader(9)
                .setMediaType("font/ttf")
                .setFailure(SubtitleFontFailure.SUBTITLE_FONT_FAILURE_TOO_LARGE))
        .finish(
            trackResults(
                extractedTrack(
                    ExtractedSubtitleTrack.newBuilder()
                        .setCueCount(812)
                        .setLostNotUtf8LineCount(3)
                        .setLostAssDrawingLineCount(12)),
                extractedTrack(
                    ExtractedSubtitleTrack.newBuilder().setCueCount(640).setLostOtherLineCount(2)),
                failedTrack(SUBTITLE_TRACK_FAILURE_IMAGE_SUBTITLE_CODEC)));
  }

  // What the worker sends after the metadata of a report that breaks one rule.
  @FunctionalInterface
  interface BrokenReport {

    void sendAfterTheMetadata(WorkerSubtitleReportCall call);
  }

  // Gives each lambda its type, which named() cannot infer.
  private static Arguments broken(String rule, BrokenReport report) {
    return arguments(named(rule, report));
  }

  // A report that breaks no rule but the first track's counts.
  private static Arguments firstTrackBroken(String rule, ExtractedSubtitleTrack.Builder track) {
    return broken(
        rule,
        call ->
            webVtts(call, 0, 1, 2)
                .result(
                    trackResults(
                        extractedTrack(track), extractedTrackResult(), extractedTrackResult())));
  }

  private static Arguments changed(
      String name, UnaryOperator<SubtitleExtractionAttemptReportMetadata.Builder> change) {
    return arguments(named(name, change));
  }

  private static void reportOneExtractedTrack(
      WorkerSubtitleReportCall call, List<ByteString> chunks) {
    var lengthBytes = chunks.stream().mapToLong(ByteString::size).sum();
    call.header(
        documentHeader(0, SUBTITLE_DOCUMENT_FORMAT_WEBVTT).setContentLengthBytes(lengthBytes));
    chunks.forEach(call::data);
    call.finish(trackResults(extractedTrackResult()));
  }

  private static SubtitleExtractionAttemptEnd reportedTrack(
      SubtitleExtractionTrack track, SubtitleTrackOutcome outcome) {
    return new SubtitleExtractionAttemptEnd.Reported(
        new SubtitleExtractionOutcome.Extracted(
            List.of(new SubtitleTrackResult(track, outcome)), List.of()));
  }

  // The end of the full report's attempt, with the given outcome for the request's second track.
  private static SubtitleExtractionAttemptEnd fullReportsEnd(SubtitleTrackOutcome secondTrack) {
    return new SubtitleExtractionAttemptEnd.Reported(
        new SubtitleExtractionOutcome.Extracted(
            List.of(
                new SubtitleTrackResult(
                    TRACKS.get(0),
                    SubtitleTrackOutcome.Extracted.builder()
                        .cueCount(812)
                        .lostLines(
                            Map.of(
                                LostLineReason.NOT_UTF8, 3L,
                                LostLineReason.ASS_DRAWING, 12L))
                        .originalDocument(Optional.of(OriginalDocumentFormat.ASS))
                        .build()),
                new SubtitleTrackResult(TRACKS.get(1), secondTrack),
                new SubtitleTrackResult(
                    TRACKS.get(2),
                    new SubtitleTrackOutcome.Failed(
                        SubtitleTrackFailureReason.IMAGE_SUBTITLE_CODEC))),
            List.of(
                SubtitleFont.builder()
                    .streamIndex(7)
                    .fileName(Optional.of("Gandhi Sans Bold.otf"))
                    .mediaType(Optional.of("font/otf"))
                    .outcome(new SubtitleFontOutcome.Delivered(FONT_LENGTH_LIMIT_BYTES))
                    .build(),
                SubtitleFont.builder()
                    .streamIndex(9)
                    .mediaType(Optional.of("font/ttf"))
                    .outcome(new SubtitleFontOutcome.Failed(SubtitleFontFailureReason.TOO_LARGE))
                    .build())));
  }

  // The bytes of the full report's documents and font, with the given second WebVTT document.
  private static long fullReportsBytes(ByteString secondWebVtt) {
    return (long) ASS_TRACK_WEBVTT.size()
        + ASS_TRACK_ORIGINAL.size()
        + secondWebVtt.size()
        + SUBRIP_TRACK_ORIGINAL.size()
        + FONT.size();
  }

  // Ends a report of the text and PGS tracks, so the rest of the report breaks no rule.
  private static WorkerSubtitleReportCall extractTextAndPgsTrack(WorkerSubtitleReportCall call) {
    return call.document(0, SUBTITLE_DOCUMENT_FORMAT_WEBVTT, content("WEBVTT ", 100))
        .result(trackResults(extractedTrackResult(), pgsTrackExtracted()));
  }

  // The domain and the worker contract both name a track's result SubtitleTrackResult.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.transcode.v1.SubtitleTrackResult.Builder pgsTrackExtracted() {
    return extractedTrack(ExtractedSubtitleTrack.newBuilder());
  }

  // The end of an attempt of the text and PGS tracks whose text track holds one cue.
  private static SubtitleExtractionAttemptEnd textAndPgsTracksEnd(SubtitleTrackOutcome pgsTrack) {
    return new SubtitleExtractionAttemptEnd.Reported(
        new SubtitleExtractionOutcome.Extracted(
            List.of(
                new SubtitleTrackResult(
                    TEXT_AND_PGS_TRACKS.get(0),
                    SubtitleTrackOutcome.Extracted.builder().cueCount(1).build()),
                new SubtitleTrackResult(TEXT_AND_PGS_TRACKS.get(1), pgsTrack)),
            List.of()));
  }

  // Ends a report that extracts every track, so the rest of the report breaks no rule.
  private static WorkerSubtitleReportCall extractEveryTrack(WorkerSubtitleReportCall call) {
    return webVtts(call, 0, 1, 2).result(everyTrackExtracted());
  }

  private static WorkerSubtitleReportCall webVtts(WorkerSubtitleReportCall call, int... positions) {
    for (var position : positions) {
      call.document(position, SUBTITLE_DOCUMENT_FORMAT_WEBVTT, content("WEBVTT ", 100));
    }

    return call;
  }

  private static SubtitleExtractionAttemptResult.Builder everyTrackExtracted() {
    return trackResults(extractedTrackResult(), extractedTrackResult(), extractedTrackResult());
  }

  // The domain and the worker contract both name a track's result SubtitleTrackResult.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.transcode.v1.SubtitleTrackResult.Builder extractedTrackResult() {
    return extractedTrack(extractedTrackWithACue());
  }

  private static ExtractedSubtitleTrack.Builder extractedTrackWithACue() {
    return ExtractedSubtitleTrack.newBuilder().setCueCount(1);
  }

  // Every track failed as an image subtitle track, so the report holds no document.
  private static SubtitleExtractionAttemptResult.Builder everyTrackFailed() {
    return trackResults(
        TRACKS.stream()
            .map(_ -> failedTrack(SUBTITLE_TRACK_FAILURE_IMAGE_SUBTITLE_CODEC))
            .toList());
  }

  private static List<SubtitleTrackResult> everyTrackFailedResults() {
    return TRACKS.stream()
        .map(
            track ->
                new SubtitleTrackResult(
                    track,
                    new SubtitleTrackOutcome.Failed(
                        SubtitleTrackFailureReason.IMAGE_SUBTITLE_CODEC)))
        .toList();
  }

  private static SubtitleExtractionAttemptResult.Builder executionFailed() {
    return attemptFailure(SubtitleExtractionFailure.SUBTITLE_EXTRACTION_FAILURE_EXECUTION_FAILED);
  }

  private static SubtitleFont failedFont(int streamIndex, SubtitleFontFailureReason reason) {
    return SubtitleFont.builder()
        .streamIndex(streamIndex)
        .outcome(new SubtitleFontOutcome.Failed(reason))
        .build();
  }

  private static SubtitleDocumentMetadata.Builder originalHeader(int lengthBytes) {
    return documentHeader(0, SUBTITLE_DOCUMENT_FORMAT_ASS).setContentLengthBytes(lengthBytes);
  }

  private static ByteString cue() {
    return content("cue ", 40);
  }

  private static ByteString content(String text, int lengthBytes) {
    return ByteString.copyFromUtf8(text.repeat(lengthBytes / text.length() + 1))
        .substring(0, lengthBytes);
  }

  private static Uuid randomId() {
    return toProto(UUID.randomUUID());
  }

  private static void assertEndedWith(CompletableFuture<?> answer, Status.Code code) {
    assertThat(answer)
        .failsWithin(BOUND)
        .withThrowableThat()
        .havingCause()
        .isInstanceOfSatisfying(
            StatusRuntimeException.class,
            failure -> assertThat(failure.getStatus().getCode()).isEqualTo(code));
  }

  private static WorkerSessionServerConfiguration.WorkerSessionServerConfigurationBuilder
      configuration() {
    return serverConfigurationBuilder()
        .subtitleReportLimits(
            SubtitleReportLimits.builder()
                .documentLengthLimitBytes(DOCUMENT_LENGTH_LIMIT_BYTES)
                .assDocumentLengthLimitBytes(ASS_DOCUMENT_LENGTH_LIMIT_BYTES)
                .fontLengthLimitBytes(FONT_LENGTH_LIMIT_BYTES)
                .pgsDocumentLengthLimitBytes(PGS_DOCUMENT_LENGTH_LIMIT_BYTES)
                .build());
  }

  private RunningAttempt runningAttempt(List<SubtitleExtractionTrack> tracks) throws Exception {
    return runningAttempt(configuration().build(), tracks);
  }

  private RunningAttempt runningAttempt(
      WorkerSessionServerConfiguration configuration, List<SubtitleExtractionTrack> tracks)
      throws Exception {
    return runningAttempt(
        configuration,
        tracks,
        new SubtitleDocumentStore(subtitleProperties(), new FakeServerSettingsRepository()));
  }

  private RunningAttempt runningAttempt(SubtitleDocumentStore documents) throws Exception {
    return runningAttempt(configuration().build(), TRACKS, documents);
  }

  private RunningAttempt runningAttempt(
      WorkerSessionServerConfiguration configuration,
      List<SubtitleExtractionTrack> tracks,
      SubtitleDocumentStore documents)
      throws Exception {
    return new RunningAttempt(configuration, tracks, documents);
  }

  // As the inputs reader chooses it: version 3 for a PGS track, else version 1.
  private static int versionOf(List<SubtitleExtractionTrack> tracks) {
    if (tracks.stream()
        .anyMatch(track -> track.source() instanceof SubtitleTrackSource.InFilePgsStream)) {
      return SubtitleExtractionVersion.PGS_TRACKS;
    }

    return SubtitleExtractionVersion.TEXT_SUBTITLES;
  }

  private SubtitleProperties subtitleProperties() {
    return new SubtitleProperties(tempDir.resolve("subtitles").toString(), Duration.ofHours(1));
  }

  private record ReportCalls(WorkerSubtitleReportCall open, WorkerSubtitleReportCall refused) {}

  // A worker with one unit, which runs the attempt that the extractor sent it.
  private final class RunningAttempt implements AutoCloseable {

    private final WorkerSessionServer server;
    private final WorkerSessions sessions;
    private final LoopbackProbeWorker worker;
    private final SubtitleDocumentStore documents;
    private final RemoteSubtitleExtractor extractor;
    private final SubtitleExtractionAttempt attempt;
    private final BoundedTask<Optional<SubtitleExtractionAttemptEnd>> extraction;

    private RunningAttempt(
        WorkerSessionServerConfiguration configuration,
        List<SubtitleExtractionTrack> tracks,
        SubtitleDocumentStore documents)
        throws Exception {
      server = new WorkerSessionServer(configuration);
      sessions =
          WorkerSessions.builder()
              .eventPublisher(new CapturingEventPublisher())
              .configuration(configuration)
              .listener(server)
              .segmentStore(new FakeSegmentStore())
              .meterRegistry(new SimpleMeterRegistry())
              .build();
      sessions.start();
      this.documents = documents;
      worker =
          LoopbackProbeWorker.builder()
              .sessions(sessions)
              .port(server.port())
              .probeVersion(ProbeVersion.CURRENT)
              .backgroundProbeCapacity(1)
              .subtitleExtractionVersions(
                  List.of(
                      SubtitleExtractionVersion.TEXT_SUBTITLES,
                      SubtitleExtractionVersion.CAPTIONS,
                      SubtitleExtractionVersion.PGS_TRACKS))
              .subtitleExtractionCapacity(1)
              .build();
      var sourceRoot = Files.createDirectories(tempDir.resolve("movies"));
      extractor =
          RemoteSubtitleExtractor.builder()
              .sessions(sessions)
              .sourceNamespaceId(SOURCE_NAMESPACE_ID)
              .sourceRoot(sourceRoot)
              .documentStore(documents)
              .build();
      attempt =
          SubtitleExtractionAttempt.builder()
              .attemptId(UUID.randomUUID())
              .mediaFileId(UUID.randomUUID())
              .filepathUri(FilepathCodec.encode(Files.createFile(sourceRoot.resolve("film.mkv"))))
              .inputs(
                  SubtitleExtractionInputs.builder()
                      .snapshot(SubtitleExtractionFixture.SNAPSHOT)
                      .extractionVersion(versionOf(tracks))
                      .tracks(tracks)
                      .build())
              .build();
      extraction = BoundedTask.start(() -> extractor.extract(attempt));
      assertThat(worker.nextResponse().hasStartSubtitleExtraction()).isTrue();
    }

    private Uuid attemptId() {
      return toProto(attempt.attemptId());
    }

    private WorkerSubtitleReportCall report() {
      return worker.reportSubtitleExtraction(attemptId());
    }

    // The server refuses the second call of an attempt only once it has admitted the first, so
    // the call that it refuses shows which call is open.
    private ReportCalls twoReportCalls() throws Exception {
      var first = report();
      var second = report();
      CompletableFuture.anyOf(first.answer(), second.answer())
          .exceptionally(_ -> null)
          .get(BOUND.toSeconds(), TimeUnit.SECONDS);
      return first.answer().isDone()
          ? new ReportCalls(second, first)
          : new ReportCalls(first, second);
    }

    private Optional<SubtitleExtractionAttemptEnd> end() throws Exception {
      return extraction.await(BOUND);
    }

    private SubtitleExtractionCapacity capacity() {
      return sessions.subtitleExtractionCapacity(
          SOURCE_NAMESPACE_ID, SubtitleExtractionVersion.TEXT_SUBTITLES);
    }

    // As the execution does once the attempt ends without a publish.
    private void deleteAttemptFiles() {
      documents.deleteAttempt(attempt.folder());
    }

    private List<Path> storedFiles() throws IOException {
      var root = tempDir.resolve("subtitles");
      if (Files.notExists(root)) {
        return List.of();
      }

      try (var files = Files.walk(root)) {
        return files.filter(Files::isRegularFile).toList();
      }
    }

    private ByteString stored(SubtitleAttemptFile file) throws IOException {
      try (var stream = documents.open(attempt.folder(), file).orElseThrow()) {
        return ByteString.readFrom(stream);
      }
    }

    @Override
    public void close() throws Exception {
      try (sessions;
          worker) {
        extraction.close();
      }
    }
  }

  // Holds every write of an attempt's file until the test releases the writes.
  private static final class HeldWrites extends SubtitleDocumentStore {

    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);

    private HeldWrites(SubtitleProperties properties) {
      super(properties, new FakeServerSettingsRepository());
    }

    @Override
    public OutputStream create(SubtitleAttemptFolder folder, SubtitleAttemptFile file) {
      return new FilterOutputStream(super.create(folder, file)) {
        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
          held.countDown();
          try {
            released.await();
          } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("The write was interrupted while held");
          }

          out.write(bytes, offset, length);
        }
      };
    }

    private void awaitHeld() throws InterruptedException {
      assertThat(held.await(BOUND.toNanos(), TimeUnit.NANOSECONDS)).isTrue();
    }

    private void release() {
      released.countDown();
    }
  }
}
