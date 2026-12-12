package com.streamarr.server.services.streaming.subtitle;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.HlsStreamingServiceFixture.hlsStreamingServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.playbackAuthorityFor;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.EMPTY_PGS_TRACK;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.PGS_TRACK;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.TEXT_TRACK_BESIDE_PGS;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.api.Named.named;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleFont;
import com.streamarr.server.domain.subtitle.SubtitleFontFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleFontOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeSubtitleExtractionRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.SubtitleExtractionFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.properties.SubtitleExtractionProperties;
import com.streamarr.server.properties.SubtitleProperties;
import com.streamarr.server.services.streaming.HlsStreamingService;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.decision.VideoFormatConstraint;
import com.streamarr.server.services.subtitle.SubtitleAttemptFile;
import com.streamarr.server.services.subtitle.SubtitleAttemptFolder;
import com.streamarr.server.services.subtitle.SubtitleAttemptFolderSweeper;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import com.streamarr.server.services.subtitle.SubtitleExtractionReader;
import com.streamarr.server.services.subtitle.SubtitleSweepFailureMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Issue #60's original documents and fonts, from the stored subtitle extraction to the files that a
 * stream session of either delivery opens for a client's subtitle layer. Every file is synthetic.
 */
@Tag("UnitTest")
@DisplayName("Subtitle Layer Files Tests")
class SubtitleLayerFilesTest {

  private static final StreamingProperties PROPERTIES =
      StreamingProperties.builder()
          .maxConcurrentTranscodes(3)
          .targetSegmentDuration(Duration.ofSeconds(6))
          .sessionTimeout(Duration.ofSeconds(60))
          .build();
  private static final Duration MEDIA_DURATION = Duration.ofSeconds(18);
  private static final SourceFileSnapshot SNAPSHOT = SubtitleExtractionFixture.SNAPSHOT;
  private static final Duration ATTEMPT_TIMEOUT = Duration.ofHours(6);

  private static final int ASS_TRACK = 0;
  private static final int SUBRIP_TRACK = 1;
  private static final int WEBVTT_TRACK = 2;
  private static final int FAILED_TRACK = 3;
  private static final int UNKNOWN_TRACK = 9;
  private static final int NAMED_FONT_STREAM = 6;
  private static final int UNNAMED_FONT_STREAM = 7;
  private static final int FAILED_FONT_STREAM = 8;
  private static final int UNKNOWN_FONT_STREAM = 9;

  // CRLF line ends and text outside ASCII, which an original document must keep as written.
  private static final String ASS_DOCUMENT = "[Script Info]\r\nTitle: Café at Noon\r\n";
  private static final String SUBRIP_DOCUMENT =
      "1\n00:00:01,000 --> 00:00:02,000\n<i>Bonjour à tous</i>\n";
  // A SUP document's magic, then bytes that are not UTF-8, which a text read would change.
  private static final byte[] SUP_DOCUMENT = {
    0x50, 0x47, 0x00, 0x00, (byte) 0x8C, (byte) 0xA0, 0x16
  };
  // Bytes that are not UTF-8, which a text read would change.
  private static final byte[] NAMED_FONT = {0x4F, 0x54, 0x54, 0x4F, (byte) 0xFF, (byte) 0xFE, 0x00};
  private static final byte[] UNNAMED_FONT = {0x00, 0x01, 0x00, 0x00, (byte) 0x80, (byte) 0xC3};

  @TempDir private Path storagePath;

  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final FakeMediaFileContainerInfoRepository probes =
      new FakeMediaFileContainerInfoRepository();
  private final FakeSubtitleExtractionRepository extractions =
      new FakeSubtitleExtractionRepository();
  private final FakeRuntimeStreamSessionRegistry sessions = new FakeRuntimeStreamSessionRegistry();
  private final FakeServerSettingsRepository serverSettings = new FakeServerSettingsRepository();
  private final MutableClock clock = new MutableClock();
  private SubtitleDocumentStore documents;
  private HlsStreamingService streaming;
  private SubtitleLayerFiles layerFiles;

  @BeforeEach
  void setUp() {
    documents =
        new SubtitleDocumentStore(
            new SubtitleProperties(storagePath.toString(), Duration.ofHours(1)), serverSettings);
    streaming = streamingService();
    layerFiles = new SubtitleLayerFiles(streaming, documents);
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should open each text track's original document as the extraction wrote it when a stream"
          + " session started on the extraction")
  void shouldOpenEachTextTracksOriginalDocumentAsWrittenWhenASessionStartedOnTheExtraction(
      StreamDelivery delivery) {
    var file = probedFile();
    storeExtraction(file);

    var session = startSession(delivery, file);

    assertThat(readOriginalDocument(session, ASS_TRACK))
        .contains(new ReadDocument(OriginalDocumentFormat.ASS, ASS_DOCUMENT));
    assertThat(readOriginalDocument(session, SUBRIP_TRACK))
        .contains(new ReadDocument(OriginalDocumentFormat.SUBRIP, SUBRIP_DOCUMENT));
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("tracksWithoutAnOriginalDocument")
  @DisplayName("Should open no original document when the stream session serves none of the track")
  void shouldOpenNoOriginalDocumentWhenTheStreamSessionServesNoneOfTheTrack(
      StreamDelivery delivery, int trackNumber) {
    var file = probedFile();
    storeExtraction(file);

    var session = startSession(delivery, file);

    assertThat(readOriginalDocument(session, trackNumber)).isEmpty();
  }

  static Stream<Arguments> tracksWithoutAnOriginalDocument() {
    return eachDeliveryWith(
        Named.of("a WebVTT track, which has no original document", WEBVTT_TRACK),
        Named.of("a track whose extraction failed", FAILED_TRACK),
        Named.of("a track number that the extraction does not hold", UNKNOWN_TRACK));
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should open a PGS track's SUP document byte for byte when a stream session started on the"
          + " extraction")
  void shouldOpenAPgsTracksSupDocumentByteForByteWhenAStreamSessionStartedOnTheExtraction(
      StreamDelivery delivery) {
    var file = probedPgsFile();
    storePgsExtraction(file);

    var session = startSession(delivery, file);

    assertThat(readOriginalBytes(session, PGS_TRACK))
        .contains(new ReadBytes(OriginalDocumentFormat.PGS, hex(SUP_DOCUMENT)));
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should open no SUP document of a PGS track whose extraction found no image when a stream"
          + " session started on the extraction")
  void shouldOpenNoSupDocumentOfAPgsTrackWhoseExtractionFoundNoImageWhenASessionStartedOnIt(
      StreamDelivery delivery) {
    var file = probedPgsFile();
    storePgsExtraction(file);

    var session = startSession(delivery, file);

    assertThat(readOriginalBytes(session, EMPTY_PGS_TRACK)).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should open each delivered font byte for byte with the media type that the media file"
          + " states when a stream session started on the extraction")
  void shouldOpenEachDeliveredFontByteForByteWithItsStatedMediaTypeWhenASessionStartedOnIt(
      StreamDelivery delivery) {
    var file = probedFile();
    storeExtraction(file);

    var session = startSession(delivery, file);

    assertThat(readFont(session, NAMED_FONT_STREAM))
        .contains(new ReadFont(Optional.of("font/otf"), hex(NAMED_FONT)));
    assertThat(readFont(session, UNNAMED_FONT_STREAM))
        .contains(new ReadFont(Optional.empty(), hex(UNNAMED_FONT)));
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should give each delivered font's file name and media type as the media file states them"
          + " when a stream session started on the extraction")
  void shouldGiveEachDeliveredFontsFileNameAndMediaTypeWhenASessionStartedOnTheExtraction(
      StreamDelivery delivery) {
    var file = probedFile();
    storeExtraction(file);

    var session = startSession(delivery, file);

    assertThat(session.getSubtitles().fonts())
        .extracting(SubtitleFont::streamIndex, SubtitleFont::fileName, SubtitleFont::mediaType)
        .containsExactly(
            tuple(
                NAMED_FONT_STREAM, Optional.of("Example Serif Bold.otf"), Optional.of("font/otf")),
            tuple(UNNAMED_FONT_STREAM, Optional.empty(), Optional.empty()));
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should open each delivered font when the extraction's only ASS track failed as too large")
  void shouldOpenEachDeliveredFontWhenTheExtractionsOnlyAssTrackFailedAsTooLarge(
      StreamDelivery delivery) {
    var file = probedFile();
    storeExtractionOfATooLargeAssTrack(file);

    var session = startSession(delivery, file);

    assertThat(session.getSubtitles().renditions()).isEmpty();
    assertThat(readFont(session, NAMED_FONT_STREAM))
        .contains(new ReadFont(Optional.of("font/otf"), hex(NAMED_FONT)));
    assertThat(readFont(session, UNNAMED_FONT_STREAM))
        .contains(new ReadFont(Optional.empty(), hex(UNNAMED_FONT)));
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("attachmentsWithoutAFont")
  @DisplayName("Should open no font when the stream session serves none at the attachment index")
  void shouldOpenNoFontWhenTheStreamSessionServesNoneAtTheAttachmentIndex(
      StreamDelivery delivery, int attachmentIndex) {
    var file = probedFile();
    storeExtraction(file);

    var session = startSession(delivery, file);

    assertThat(readFont(session, attachmentIndex)).isEmpty();
  }

  static Stream<Arguments> attachmentsWithoutAFont() {
    return eachDeliveryWith(
        Named.of("a font that the extraction failed to deliver", FAILED_FONT_STREAM),
        Named.of("an attachment index that the extraction does not hold", UNKNOWN_FONT_STREAM));
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should open the original documents and fonts from the next playback when the extraction"
          + " finishes during a stream session")
  void shouldOpenTheDocumentsAndFontsFromTheNextPlaybackWhenTheExtractionFinishesDuringASession(
      StreamDelivery delivery) {
    var file = probedFile();
    var earlier = startSession(delivery, file);

    storeExtraction(file);
    var next = startSession(delivery, file);

    assertThat(earlier.getSubtitles()).isEqualTo(StreamSessionSubtitles.none());
    assertThat(readOriginalDocument(earlier, ASS_TRACK)).isEmpty();
    assertThat(readFont(earlier, NAMED_FONT_STREAM)).isEmpty();
    assertThat(readOriginalDocument(next, ASS_TRACK)).isPresent();
    assertThat(readFont(next, NAMED_FONT_STREAM)).isPresent();
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should keep opening the documents of the attempt that the stream session started with when"
          + " a newer extraction replaces it")
  void shouldKeepOpeningTheDocumentsOfTheStartedAttemptWhenANewerExtractionReplacesIt(
      StreamDelivery delivery) {
    var file = probedFile();
    storeExtraction(file);
    var session = startSession(delivery, file);

    storeExtraction(file, "[Script Info]\nTitle: Replaced\n");

    assertThat(readOriginalDocument(session, ASS_TRACK))
        .contains(new ReadDocument(OriginalDocumentFormat.ASS, ASS_DOCUMENT));
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should open neither an original document nor a font when the identity lacks the stream"
          + " session's playback authority")
  void shouldOpenNeitherAnOriginalDocumentNorAFontWhenTheIdentityLacksTheSessionsPlaybackAuthority(
      StreamDelivery delivery) {
    var file = probedFile();
    storeExtraction(file);
    var session = startSession(delivery, file);
    var anotherProfile = identityFor(playbackAuthorityFor(UUID.randomUUID()));

    var document =
        layerFiles.openOriginalDocument(session.getSessionId(), anotherProfile, ASS_TRACK);
    var font = layerFiles.openFont(session.getSessionId(), anotherProfile, NAMED_FONT_STREAM);

    assertThat(document).isEmpty();
    assertThat(font).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("opensMissingARequiredValue")
  @DisplayName("Should refuse to open a subtitle layer file when a required value is missing")
  void shouldRefuseToOpenASubtitleLayerFileWhenARequiredValueIsMissing(
      String missingValue, Consumer<SubtitleLayerFiles> open) {
    assertThatThrownBy(() -> open.accept(layerFiles))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining(missingValue);
  }

  private static Stream<Arguments> opensMissingARequiredValue() {
    var sessionId = UUID.randomUUID();
    var identity = identityFor(playbackAuthorityFor(UUID.randomUUID()));
    return Stream.of(
        openWithout(
            named("an original document without a stream session id", "streamSessionId"),
            files -> files.openOriginalDocument(null, identity, ASS_TRACK)),
        openWithout(
            named("an original document without an identity", "identity"),
            files -> files.openOriginalDocument(sessionId, null, ASS_TRACK)),
        openWithout(
            named("a font without a stream session id", "streamSessionId"),
            files -> files.openFont(null, identity, NAMED_FONT_STREAM)),
        openWithout(
            named("a font without an identity", "identity"),
            files -> files.openFont(sessionId, null, NAMED_FONT_STREAM)));
  }

  private static Arguments openWithout(
      Named<String> missingValue, Consumer<SubtitleLayerFiles> open) {
    return Arguments.of(missingValue, open);
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should open neither an original document nor a font when the attempt's folder no longer"
          + " holds the file")
  void shouldOpenNeitherAnOriginalDocumentNorAFontWhenTheAttemptsFolderNoLongerHoldsTheFile(
      StreamDelivery delivery) {
    var file = probedFile();
    var extraction = storeExtraction(file);
    var session = startSession(delivery, file);

    documents.deleteAttempt(folderOf(extraction));

    assertThat(readOriginalDocument(session, ASS_TRACK)).isEmpty();
    assertThat(readFont(session, NAMED_FONT_STREAM)).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should keep a live stream session's attempt folder through two sweeps and delete it at the"
          + " second sweep after the session ends when a newer extraction replaced the attempt")
  void shouldKeepALiveSessionsAttemptFolderThroughTwoSweepsWhenANewerExtractionReplacedTheAttempt(
      StreamDelivery delivery) throws IOException {
    var file = probedFile();
    var started = storeExtraction(file);
    var session = startSession(delivery, file);
    storeExtraction(file);
    var startedFolder = writtenLongAgo(folderOf(started));
    var sweeper = sweeper();

    sweeper.sweep();
    sweeper.sweep();
    var keptWhileTheSessionLives = Files.isDirectory(startedFolder);
    streaming.destroySession(session.getSessionId());
    sweeper.sweep();
    var keptAtTheFirstSweepAfterTheEnd = Files.isDirectory(startedFolder);
    sweeper.sweep();

    assertThat(keptWhileTheSessionLives).isTrue();
    assertThat(keptAtTheFirstSweepAfterTheEnd).isTrue();
    assertThat(startedFolder).doesNotExist();
  }

  @SafeVarargs
  private static Stream<Arguments> eachDeliveryWith(Named<Integer>... numbers) {
    return Stream.of(StreamDelivery.values())
        .flatMap(delivery -> Stream.of(numbers).map(number -> Arguments.of(delivery, number)));
  }

  // H.264 video at stream 0 and stereo AAC at stream 1 in Matroska, which plays directly, then an
  // ASS, a SubRip, a WebVTT and a second SubRip subtitle stream at streams 2 to 5.
  private MediaFile probedFile() {
    return probedFile(List.of("ass", "subrip", "webvtt", "subrip"));
  }

  // The streams that SubtitleExtractionFixture's PGS extraction reads: two PGS streams at streams 2
  // and 3, then a SubRip stream at stream 4.
  private MediaFile probedPgsFile() {
    return probedFile(List.of("hdmv_pgs_subtitle", "hdmv_pgs_subtitle", "subrip"));
  }

  private MediaFile probedFile(List<String> subtitleCodecs) {
    var mediaFile =
        mediaFiles.save(
            MediaFile.builder()
                .filepathUri("file:///media/movies/" + UUID.randomUUID() + ".mkv")
                .filename("subtitled.mkv")
                .status(MediaFileStatus.MATCHED)
                .size(SNAPSHOT.size())
                .build());
    var facts =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .streamIndex(0)
            .videoProperties(
                Optional.of(VideoPlaybackFactsFixture.h264HighPropertiesBuilder().build()))
            .build();
    var probe =
        defaultProbeBuilder()
            .containerFormat(Optional.of("matroska,webm"))
            .audioChannels(OptionalInt.of(2))
            .videoPlaybackFacts(Optional.of(facts))
            .duration(MEDIA_DURATION)
            .keyframes(ProbeFixture.keyframesEvery(Duration.ofSeconds(2), MEDIA_DURATION))
            .build();
    var streams = new ArrayList<StreamInfo>();
    streams.add(ProbeFixture.videoStreamBuilder(probe).build());
    streams.add(
        ProbeFixture.audioStreamBuilder("aac")
            .index(1)
            .channels(OptionalInt.of(2))
            .language(Optional.of("eng"))
            .build());
    subtitleCodecs.forEach(codec -> streams.add(subtitleStream(streams.size(), codec)));
    probes.publish(
        ProbePublication.builder()
            .mediaFileId(mediaFile.getId())
            .snapshot(SNAPSHOT)
            .probeVersion(ProbeVersion.CURRENT)
            .outcome(ProbeFixture.completeProbe(probe.toBuilder().streams(streams).build()))
            .build());
    extractions.storeProbeOutcome(mediaFile.getId(), SNAPSHOT);
    return mediaFile;
  }

  private static StreamInfo subtitleStream(int index, String codec) {
    return StreamInfo.builder()
        .index(index)
        .codecType("subtitle")
        .codec(Optional.of(codec))
        .language(Optional.of("eng"))
        .build();
  }

  // Track n reads subtitle stream n + 2. The ASS and SubRip tracks have an original document, the
  // WebVTT track has none and the last track failed. Streams 6 and 7 are fonts; font 8 failed.
  private SubtitleExtraction storeExtraction(MediaFile file) {
    return storeExtraction(file, ASS_DOCUMENT);
  }

  private SubtitleExtraction storeExtraction(MediaFile file, String assDocument) {
    var tracks =
        List.of(
            extractedTrack(ASS_TRACK, Optional.of(OriginalDocumentFormat.ASS)),
            extractedTrack(SUBRIP_TRACK, Optional.of(OriginalDocumentFormat.SUBRIP)),
            extractedTrack(WEBVTT_TRACK, Optional.empty()),
            new SubtitleTrackResult(
                inFileTrack(FAILED_TRACK),
                new SubtitleTrackOutcome.Failed(SubtitleTrackFailureReason.EXTRACTION_FAILED)));
    return storeExtraction(file, tracks, folder -> writeFiles(folder, assDocument));
  }

  // The ASS track alone, whose document was over its length limit, beside the same fonts.
  private void storeExtractionOfATooLargeAssTrack(MediaFile file) {
    var tooLarge =
        new SubtitleTrackResult(
            inFileTrack(ASS_TRACK),
            new SubtitleTrackOutcome.Failed(SubtitleTrackFailureReason.DOCUMENT_TOO_LARGE));
    storeExtraction(file, List.of(tooLarge), this::writeFonts);
  }

  private SubtitleExtraction storeExtraction(
      MediaFile file,
      List<SubtitleTrackResult> tracks,
      Consumer<SubtitleAttemptFolder> writeFiles) {
    var fonts =
        List.of(
            SubtitleFont.builder()
                .streamIndex(NAMED_FONT_STREAM)
                .fileName(Optional.of("Example Serif Bold.otf"))
                .mediaType(Optional.of("font/otf"))
                .outcome(new SubtitleFontOutcome.Delivered(NAMED_FONT.length))
                .build(),
            SubtitleFont.builder()
                .streamIndex(UNNAMED_FONT_STREAM)
                .outcome(new SubtitleFontOutcome.Delivered(UNNAMED_FONT.length))
                .build(),
            SubtitleFont.builder()
                .streamIndex(FAILED_FONT_STREAM)
                .mediaType(Optional.of("font/ttf"))
                .outcome(new SubtitleFontOutcome.Failed(SubtitleFontFailureReason.UNREADABLE))
                .build());
    var inputs =
        SubtitleExtractionInputs.builder()
            .snapshot(SNAPSHOT)
            .extractionVersion(1)
            .tracks(tracks.stream().map(SubtitleTrackResult::track).toList())
            .build();
    var extraction =
        SubtitleExtraction.builder()
            .mediaFileId(file.getId())
            .attemptId(UUID.randomUUID())
            .snapshot(SNAPSHOT)
            .extractionVersion(1)
            .inputsDigest(inputs.digest())
            .outcome(new SubtitleExtractionOutcome.Extracted(tracks, fonts))
            .build();
    writeFiles.accept(folderOf(extraction));
    assertThat(extractions.publish(extraction)).isTrue();
    return extraction;
  }

  // The PGS track's SUP document, and the SubRip track's WebVTT and original documents.
  private void storePgsExtraction(MediaFile file) {
    var extraction = SubtitleExtractionFixture.withPgsTracksBuilder(file.getId()).build();
    var folder = folderOf(extraction);
    write(
        folder,
        new SubtitleAttemptFile.OriginalDocument(PGS_TRACK, OriginalDocumentFormat.PGS),
        SUP_DOCUMENT);
    write(
        folder,
        new SubtitleAttemptFile.WebVttDocument(TEXT_TRACK_BESIDE_PGS),
        "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nA cue\n".getBytes(StandardCharsets.UTF_8));
    write(
        folder,
        new SubtitleAttemptFile.OriginalDocument(
            TEXT_TRACK_BESIDE_PGS, OriginalDocumentFormat.SUBRIP),
        SUBRIP_DOCUMENT.getBytes(StandardCharsets.UTF_8));
    assertThat(extractions.publish(extraction)).isTrue();
  }

  private static SubtitleTrackResult extractedTrack(
      int trackNumber, Optional<OriginalDocumentFormat> originalDocument) {
    return new SubtitleTrackResult(
        inFileTrack(trackNumber),
        SubtitleTrackOutcome.Extracted.builder()
            .cueCount(1)
            .originalDocument(originalDocument)
            .build());
  }

  private static SubtitleExtractionTrack inFileTrack(int trackNumber) {
    return SubtitleExtractionFixture.inFileTrack(trackNumber, trackNumber + 2).build();
  }

  private void writeFiles(SubtitleAttemptFolder folder, String assDocument) {
    var webVtt =
        "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nA cue\n".getBytes(StandardCharsets.UTF_8);
    Stream.of(ASS_TRACK, SUBRIP_TRACK, WEBVTT_TRACK)
        .forEach(track -> write(folder, new SubtitleAttemptFile.WebVttDocument(track), webVtt));
    write(
        folder,
        new SubtitleAttemptFile.OriginalDocument(ASS_TRACK, OriginalDocumentFormat.ASS),
        assDocument.getBytes(StandardCharsets.UTF_8));
    write(
        folder,
        new SubtitleAttemptFile.OriginalDocument(SUBRIP_TRACK, OriginalDocumentFormat.SUBRIP),
        SUBRIP_DOCUMENT.getBytes(StandardCharsets.UTF_8));
    writeFonts(folder);
  }

  private void writeFonts(SubtitleAttemptFolder folder) {
    write(folder, new SubtitleAttemptFile.Font(NAMED_FONT_STREAM), NAMED_FONT);
    write(folder, new SubtitleAttemptFile.Font(UNNAMED_FONT_STREAM), UNNAMED_FONT);
  }

  private void write(SubtitleAttemptFolder folder, SubtitleAttemptFile file, byte[] bytes) {
    try (var output = documents.create(folder, file)) {
      output.write(bytes);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static SubtitleAttemptFolder folderOf(SubtitleExtraction extraction) {
    return new SubtitleAttemptFolder(extraction.mediaFileId(), extraction.attemptId());
  }

  // The sweep deletes no folder whose last write is less than the attempt timeout and an hour old.
  private Path writtenLongAgo(SubtitleAttemptFolder folder) throws IOException {
    var path =
        storagePath
            .resolve(serverSettings.databaseId().toString())
            .resolve(folder.mediaFileId().toString())
            .resolve(folder.attemptId().toString());
    return Files.setLastModifiedTime(
        path, FileTime.from(clock.instant().minus(Duration.ofDays(2))));
  }

  // A client that plays H.264 and AAC in Matroska directly asks for the original quality; every
  // other session takes the default declaration and Auto quality, which HLS serves.
  private StreamSession startSession(StreamDelivery delivery, MediaFile file) {
    var command = createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID());
    if (delivery == StreamDelivery.DIRECT_PLAY) {
      var matroska = List.of(SourceContainer.MATROSKA);
      command
          .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
          .capabilityDeclaration(
              ClientCapabilityDeclaration.builder()
                  .video(List.of(h264EntryBuilder().directPlayContainers(matroska).build()))
                  .audio(List.of(aacEntryBuilder().directPlayContainers(matroska).build()))
                  .build())
          .videoFormatConstraint(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE);
    }

    var session = accepted(streaming.createSession(command.build()));
    assertThat(session.getDelivery()).isEqualTo(delivery);
    return session;
  }

  private Optional<ReadDocument> readOriginalDocument(StreamSession session, int trackNumber) {
    return layerFiles
        .openOriginalDocument(
            session.getSessionId(), identityFor(session.getAuthority()), trackNumber)
        .map(
            opened ->
                new ReadDocument(
                    opened.format(), new String(bytesOf(opened.file()), StandardCharsets.UTF_8)));
  }

  private Optional<ReadBytes> readOriginalBytes(StreamSession session, int trackNumber) {
    return layerFiles
        .openOriginalDocument(
            session.getSessionId(), identityFor(session.getAuthority()), trackNumber)
        .map(opened -> new ReadBytes(opened.format(), hex(bytesOf(opened.file()))));
  }

  private Optional<ReadFont> readFont(StreamSession session, int attachmentIndex) {
    return layerFiles
        .openFont(session.getSessionId(), identityFor(session.getAuthority()), attachmentIndex)
        .map(opened -> new ReadFont(opened.mediaType(), hex(bytesOf(opened.file()))));
  }

  private static byte[] bytesOf(SubtitleLayerFile file) {
    try (file;
        var input = file.newInputStream()) {
      return input.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

  private SubtitleAttemptFolderSweeper sweeper() {
    return SubtitleAttemptFolderSweeper.builder()
        .store(documents)
        .repository(extractions)
        .foldersInUse(new StreamSessionSubtitleAttempts(sessions))
        .extraction(SubtitleExtractionProperties.builder().timeout(ATTEMPT_TIMEOUT).build())
        .clock(clock)
        .failureMetrics(new SubtitleSweepFailureMetrics(new SimpleMeterRegistry()))
        .build();
  }

  private HlsStreamingService streamingService() {
    var workers = new FakeTranscodeExecutor();
    var segmentStore = new FakeSegmentStore();
    var meters = new SimpleMeterRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(workers)
            .segmentStore(segmentStore)
            .properties(PROPERTIES)
            .runtimeRegistry(sessions)
            .heldRequests(workers.heldSegmentRequests())
            .build();
    return hlsStreamingServiceBuilder()
        .mediaFileRepository(mediaFiles)
        .transcodeExecutor(workers)
        .segmentStore(segmentStore)
        .playbackProbeService(playbackProbeServiceBuilder(probes).build())
        .transcodeDecisionService(new TranscodeDecisionService(PROPERTIES, meters))
        .qualityLadderService(new QualityLadderService())
        .properties(PROPERTIES)
        .authorityGate(new FakePlaybackAuthorityGate())
        .runtimeRegistry(sessions)
        .producerLifecycle(rig.lifecycle())
        .deliveryCoordinator(rig.coordinator())
        .unservedSegments(rig.unservedSegments())
        .meterRegistry(meters)
        .sessionMedia(
            new SessionMediaChooser(
                noLanguagePreferences(),
                new StoredSubtitleRenditions(
                    new SubtitleExtractionReader(extractions, documents, meters))))
        .build();
  }

  /** An opened original document, read to its end. */
  private record ReadDocument(OriginalDocumentFormat format, String text) {}

  /** An opened original document, read to its end, with its bytes in hexadecimal. */
  private record ReadBytes(OriginalDocumentFormat format, String bytes) {}

  /** An opened font, read to its end, with its bytes in hexadecimal. */
  private record ReadFont(Optional<String> mediaType, String bytes) {}
}
