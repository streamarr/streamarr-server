package com.streamarr.server.services.streaming.subtitle;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferenceBuilder;
import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static com.streamarr.server.support.HlsPlaylistLines.subtitleRenditionLines;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.PgsDocument;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.subtitle.LostLineReason;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.domain.subtitle.SubtitleTrackFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeSubtitleExtractionRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.SubtitleExtractionFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.properties.SubtitleProperties;
import com.streamarr.server.services.streaming.PlaybackLanguagePreferences;
import com.streamarr.server.services.streaming.SubtitleRenditionSource;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.services.subtitle.SubtitleAttemptFile;
import com.streamarr.server.services.subtitle.SubtitleAttemptFolder;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import com.streamarr.server.services.subtitle.SubtitleExtractionReader;
import com.streamarr.server.support.HlsPlaylistLines;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Issue #60's text subtitle renditions through playback, from the stored subtitle extraction to the
 * WebVTT segments. The files are synthetic: 18 s of H.264 video with keyframes every 2 s.
 */
@Tag("UnitTest")
@DisplayName("Text Subtitle Renditions Tests")
class TextSubtitleRenditionsTest {

  private static final StreamingProperties PROPERTIES =
      StreamingProperties.builder()
          .targetSegmentDuration(Duration.ofSeconds(6))
          .sessionTimeout(Duration.ofSeconds(60))
          .build();
  private static final Duration MEDIA_DURATION = Duration.ofSeconds(18);
  private static final SourceFileSnapshot SNAPSHOT = SubtitleExtractionFixture.SNAPSHOT;
  private static final String TOKEN = "playback-token";
  private static final UUID PLAYBACK_SESSION_ID =
      UUID.fromString("5e474efa-df47-407a-9716-b97fb2f04e12");
  private static final String QUERY = "ps=" + PLAYBACK_SESSION_ID + "&t=" + TOKEN;
  private static final Pattern NAME = Pattern.compile("NAME=\"([^\"]*)\"");
  private static final Pattern URI_ATTRIBUTE = Pattern.compile("URI=\"([^\"]*)\"");
  private static final String SDH_CHARACTERISTICS =
      "\"public.accessibility.transcribes-spoken-dialog,"
          + "public.accessibility.describes-music-and-sound\"";

  @TempDir private Path storagePath;

  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final FakeTranscodeExecutor workers = new FakeTranscodeExecutor();
  private final FakeMediaFileContainerInfoRepository probes =
      new FakeMediaFileContainerInfoRepository();
  private final FakeSubtitleExtractionRepository extractions =
      new FakeSubtitleExtractionRepository();
  private final HlsPlaylistService playlists =
      new HlsPlaylistService(PROPERTIES, UploadBudgetFixture.OFF);
  private final Map<UUID, List<StreamInfo>> subtitleStreams = new HashMap<>();
  private PlaybackLanguagePreferences languagePreferences = noLanguagePreferences();
  private SubtitleDocumentStore documents;
  private StreamSessionService streaming;
  private SubtitleSegments segments;

  @BeforeEach
  void setUp() {
    documents =
        new SubtitleDocumentStore(
            new SubtitleProperties(storagePath.toString(), Duration.ofHours(1)),
            new FakeServerSettingsRepository());
    streaming =
        streaming(
            new StoredSubtitleRenditions(
                new SubtitleExtractionReader(extractions, documents, new SimpleMeterRegistry())));
    segments = new SubtitleSegments(documents, PROPERTIES);
  }

  @Test
  @DisplayName(
      "Should list two subtitle renditions in one group when the file's extraction holds two text"
          + " tracks")
  void shouldListTwoSubtitleRenditionsInOneGroupWhenTheFilesExtractionHoldsTwoTextTracks() {
    var file = probedFileWith(subtitle("eng"), subtitle("fre"));
    storeExtraction(file, extracted(0), extracted(1));

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(valuesOf(NAME, subtitleRenditionLines(multivariant)))
        .containsExactly("English · SRT", "French · SRT");
    assertThat(valuesOf(URI_ATTRIBUTE, subtitleRenditionLines(multivariant)))
        .containsExactly("subtitles/0/stream.m3u8?" + QUERY, "subtitles/1/stream.m3u8?" + QUERY);
    assertThat(streamInfLines(multivariant))
        .isNotEmpty()
        .allSatisfy(line -> assertThat(line).contains("SUBTITLES=\"subs\""));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("tracksAndTheirAttributes")
  @DisplayName(
      "Should write each attribute of a subtitle rendition from the stored extraction when a"
          + " session lists it")
  void shouldWriteEachAttributeOfASubtitleRenditionFromTheStoredExtractionWhenASessionListsIt(
      AttributeCase track) {
    var file = probedFileWith(track.stream());
    storeExtraction(file, extracted(0));

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(subtitleRenditionLines(multivariant))
        .singleElement()
        .extracting(HlsPlaylistLines::attributesOf)
        .isEqualTo(track.attributes());
  }

  static Stream<Arguments> tracksAndTheirAttributes() {
    return Stream.of(
        attributeCase(
            "a forced track",
            subtitle("eng").forcedDisposition(true),
            attributes(
                entry("NAME", "\"English Forced · SRT\""),
                entry("LANGUAGE", "\"en\""),
                entry("FORCED", "YES"),
                entry("AUTOSELECT", "YES"))),
        attributeCase(
            "a track whose title alone says forced",
            subtitle("eng").title(Optional.of("Signs Forced")),
            attributes(
                entry("NAME", "\"Signs Forced · SRT\""),
                entry("LANGUAGE", "\"en\""),
                entry("FORCED", "YES"),
                entry("AUTOSELECT", "YES"))),
        attributeCase(
            "a hearing-impaired track",
            subtitle("eng").hearingImpaired(Optional.of(true)),
            attributes(
                entry("NAME", "\"English · SRT\""),
                entry("LANGUAGE", "\"en\""),
                entry("AUTOSELECT", "NO"),
                entry("CHARACTERISTICS", SDH_CHARACTERISTICS))),
        attributeCase(
            "a track whose title alone says SDH",
            subtitle("eng").title(Optional.of("English SDH")),
            attributes(
                entry("NAME", "\"English · SRT\""),
                entry("LANGUAGE", "\"en\""),
                entry("AUTOSELECT", "NO"),
                entry("CHARACTERISTICS", SDH_CHARACTERISTICS))),
        attributeCase(
            "a track without a language",
            subtitle("eng").language(Optional.empty()).title(Optional.of("Signs and Songs")),
            attributes(entry("NAME", "\"Signs and Songs · SRT\""), entry("AUTOSELECT", "NO"))),
        attributeCase(
            "a track in a language without a two-letter code",
            subtitle("fil"),
            attributes(
                entry("NAME", "\"Filipino · SRT\""),
                entry("LANGUAGE", "\"fil\""),
                entry("AUTOSELECT", "NO"))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("streamsAndTheirNames")
  @DisplayName(
      "Should name each subtitle rendition from its track's written name, language, flags and"
          + " format when a session lists the file's text tracks")
  void
      shouldNameEachSubtitleRenditionFromItsTracksWrittenNameLanguageFlagsAndFormatWhenASessionListsTheFilesTextTracks(
          NamesCase file) {
    var probed = probedFileWith(file.streams().toArray(StreamInfo.StreamInfoBuilder[]::new));
    storeExtraction(
        probed,
        IntStream.range(0, file.streams().size())
            .mapToObj(TextSubtitleRenditionsTest::extracted)
            .toArray(ExtractedTrack.ExtractedTrackBuilder[]::new));

    var multivariant = playlists.generateMultivariantPlaylist(startSession(probed), TOKEN);

    assertThat(valuesOf(NAME, subtitleRenditionLines(multivariant)))
        .containsExactlyElementsOf(file.names());
  }

  static Stream<Arguments> streamsAndTheirNames() {
    return Stream.of(
        namesCase(
            "a unique title",
            List.of(subtitle("eng").title(Optional.of("Signs and Songs")), subtitle("eng")),
            List.of("Signs and Songs · SRT", "English · SRT")),
        namesCase(
            "a title that another track shares",
            List.of(
                subtitle("eng").title(Optional.of("Full")),
                subtitle("fre").title(Optional.of("Full"))),
            List.of("English · SRT", "French · SRT")),
        namesCase(
            "a handler name without a title",
            List.of(subtitle("eng").handlerName(Optional.of("Signs and Songs"))),
            List.of("Signs and Songs · SRT")),
        namesCase(
            "a generic handler name without a title",
            List.of(subtitle("eng").handlerName(Optional.of("SubtitleHandler"))),
            List.of("English · SRT")),
        namesCase(
            "an SDH track whose name without the token repeats a track's that is not SDH",
            List.of(subtitle("eng"), subtitle("eng").hearingImpaired(Optional.of(true))),
            List.of("English · SRT", "English SDH · SRT")),
        namesCase(
            "two tracks that share a language, flags and format",
            List.of(subtitle("eng"), subtitle("eng")),
            List.of("English · SRT", "English · SRT 2")));
  }

  @Test
  @DisplayName("Should start no job attempt when the player turns a subtitle rendition on")
  void shouldStartNoJobAttemptWhenThePlayerTurnsASubtitleRenditionOn() {
    var file = probedFileWith(subtitle("eng"), subtitle("fre"));
    storeExtraction(file, extracted(0), extracted(1));
    var session = startSession(file);
    var attemptsOfTheSession = workers.getStartedRequests().size();

    playlists.generateSubtitlePlaylist(session, TOKEN);
    segments.segment(session, 1, 0);

    assertThat(workers.getStartedRequests()).hasSize(attemptsOfTheSession);
  }

  @Test
  @DisplayName(
      "Should serve a cue in the WebVTT segment whose interval holds it when the player reads the"
          + " track")
  void shouldServeACueInTheWebVttSegmentWhoseIntervalHoldsItWhenThePlayerReadsTheTrack() {
    var file = probedFileWith(subtitle("eng"), subtitle("fre"));
    storeExtraction(file, extracted(0), extracted(1));
    var session = startSession(file);

    var firstSegment = segments.segment(session, 1, 0);
    var lastSegment = segments.segment(session, 1, 2);

    assertThat(firstSegment).hasValueSatisfying(text -> assertThat(text).contains(cueOf(1)));
    assertThat(lastSegment).hasValueSatisfying(text -> assertThat(text).doesNotContain(cueOf(1)));
  }

  @Test
  @DisplayName(
      "Should start the stream session without subtitle renditions when the extraction has not"
          + " finished")
  void shouldStartTheStreamSessionWithoutSubtitleRenditionsWhenTheExtractionHasNotFinished() {
    var file = probedFileWith(subtitle("eng"), subtitle("fre"));

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(multivariant).doesNotContain("TYPE=SUBTITLES", "SUBTITLES=");
  }

  @Test
  @DisplayName(
      "Should start the track that the file flags default when the subtitle mode is ALWAYS and no"
          + " subtitle language applies")
  void shouldStartTheTrackThatTheFileFlagsDefaultWhenTheModeIsAlwaysAndNoLanguageApplies() {
    var always = noLanguagePreferenceBuilder().subtitleMode(SubtitlePreferenceMode.ALWAYS).build();
    languagePreferences = (_, _) -> always;
    var file = probedFileWith(subtitle("eng"), subtitle("fre").isDefault(true));
    storeExtraction(file, extracted(0), extracted(1));

    var session = startSession(file);

    assertThat(session.getStartingSubtitleRendition())
        .map(rendition -> rendition.name().name())
        .contains("French · SRT");
  }

  @Test
  @DisplayName(
      "Should list the subtitle renditions from the next playback when the extraction finishes"
          + " during a session")
  void shouldListTheSubtitleRenditionsFromTheNextPlaybackWhenTheExtractionFinishesDuringASession() {
    var file = probedFileWith(subtitle("eng"), subtitle("fre"));
    var earlier = startSession(file);

    storeExtraction(file, extracted(0), extracted(1));
    var next = startSession(file);

    assertThat(valuesOf(NAME, subtitleRenditionLines(multivariantOf(next))))
        .containsExactly("English · SRT", "French · SRT");
    assertThat(multivariantOf(earlier)).doesNotContain("TYPE=SUBTITLES");
  }

  @Test
  @DisplayName("Should list a damaged track when the extraction lost some of its lines")
  void shouldListADamagedTrackWhenTheExtractionLostSomeOfItsLines() {
    var file = probedFileWith(subtitle("eng"), subtitle("fre"));
    storeExtraction(
        file,
        extracted(0).outcome(lostLines(LostLineReason.NOT_UTF8)),
        extracted(1).outcome(lostLines(LostLineReason.OTHER)));

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(valuesOf(NAME, subtitleRenditionLines(multivariant)))
        .containsExactly("English · SRT", "French · SRT");
  }

  @Test
  @DisplayName("Should list a track without cues when the extraction found none in it")
  void shouldListATrackWithoutCuesWhenTheExtractionFoundNoneInIt() {
    var file = probedFileWith(subtitle("ger"));
    storeExtraction(
        file, extracted(0).outcome(SubtitleTrackOutcome.Extracted.builder().cueCount(0).build()));

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(valuesOf(NAME, subtitleRenditionLines(multivariant)))
        .containsExactly("German · SRT");
  }

  @Test
  @DisplayName(
      "Should list a caption rendition for the deaf and hard of hearing when the probe found"
          + " caption data and the extraction found cues")
  void shouldListACaptionRenditionWhenTheProbeFoundCaptionDataAndTheExtractionFoundCues() {
    var file = captionedFileWith();
    storeExtraction(file, captions(0));

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(subtitleRenditionLines(multivariant))
        .singleElement()
        .extracting(HlsPlaylistLines::attributesOf)
        .isEqualTo(
            attributes(
                entry("NAME", "\"English · CEA-608\""),
                entry("LANGUAGE", "\"en\""),
                entry("AUTOSELECT", "NO"),
                entry("CHARACTERISTICS", SDH_CHARACTERISTICS)));
  }

  @Test
  @DisplayName(
      "Should name the captions in their language when the language table does not list the"
          + " language")
  void shouldNameTheCaptionsInTheirLanguageWhenTheLanguageTableDoesNotListTheLanguage() {
    var file = captionedFileWith();
    storeExtraction(file, captions(0).captionLanguageTag(Optional.of("fil")));

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(subtitleRenditionLines(multivariant))
        .singleElement()
        .extracting(HlsPlaylistLines::attributesOf)
        .isEqualTo(
            attributes(
                entry("NAME", "\"Filipino · CEA-608\""),
                entry("LANGUAGE", "\"fil\""),
                entry("AUTOSELECT", "NO"),
                entry("CHARACTERISTICS", SDH_CHARACTERISTICS)));
  }

  @Test
  @DisplayName(
      "Should tell the captions from a subtitle track of the same language by their format when"
          + " both are listed")
  void shouldTellTheCaptionsFromASubtitleTrackOfTheSameLanguageByTheirFormatWhenBothAreListed() {
    var file = captionedFileWith(subtitle("eng"));
    storeExtraction(file, extracted(0), captions(1));

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(valuesOf(NAME, subtitleRenditionLines(multivariant)))
        .containsExactly("English · SRT", "English · CEA-608");
  }

  @Test
  @DisplayName(
      "Should declare no closed captions on every variant when the session lists a caption"
          + " rendition")
  void shouldDeclareNoClosedCaptionsOnEveryVariantWhenTheSessionListsACaptionRendition() {
    var file = captionedFileWith(subtitle("eng"));
    storeExtraction(file, extracted(0), captions(1));

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(streamInfLines(multivariant))
        .isNotEmpty()
        .allSatisfy(line -> assertThat(line).contains(",CLOSED-CAPTIONS=NONE"));
  }

  @Test
  @DisplayName(
      "Should list no caption rendition and declare no closed captions when the extraction found"
          + " no cue in the captions")
  void shouldListNoCaptionRenditionAndDeclareNoClosedCaptionsWhenTheExtractionFoundNoCue() {
    var file = captionedFileWith(subtitle("ger"));
    storeExtraction(
        file,
        extracted(0),
        captions(1).outcome(SubtitleTrackOutcome.Extracted.builder().cueCount(0).build()));

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(valuesOf(NAME, subtitleRenditionLines(multivariant)))
        .containsExactly("German · SRT");
    assertThat(multivariant).doesNotContain("CLOSED-CAPTIONS");
  }

  @Test
  @DisplayName("Should leave out a failed track when the extraction failed only that track")
  void shouldLeaveOutAFailedTrackWhenTheExtractionFailedOnlyThatTrack() {
    var file = probedFileWith(subtitle("eng"), subtitle("ita"), subtitle("spa"));
    storeExtraction(
        file,
        extracted(0),
        extracted(1)
            .outcome(new SubtitleTrackOutcome.Failed(SubtitleTrackFailureReason.EXTRACTION_FAILED)),
        extracted(2));

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(valuesOf(NAME, subtitleRenditionLines(multivariant)))
        .containsExactly("English · SRT", "Spanish · SRT");
    assertThat(valuesOf(URI_ATTRIBUTE, subtitleRenditionLines(multivariant)))
        .containsExactly("subtitles/0/stream.m3u8?" + QUERY, "subtitles/2/stream.m3u8?" + QUERY);
  }

  // The extraction numbers the Spanish track 1, after the English one; the PGS track between them
  // holds position 1 among the file's subtitle tracks.
  @Test
  @DisplayName(
      "Should give each text track its position among the file's subtitle tracks of every format"
          + " when an image track lies between them")
  void shouldGiveEachTextTrackItsPositionAmongTheFilesSubtitleTracksWhenAnImageTrackLiesBetween() {
    var file = probedFileWith(subtitle("eng"), imageSubtitle("fre"), subtitle("spa"));
    storeExtraction(file, extracted(0), extracted(1));

    var renditions = startSession(file).getSubtitles().renditions();

    assertThat(renditions)
        .extracting(SubtitleRendition::trackNumber, SubtitleRendition::position)
        .containsExactly(tuple(0, 0), tuple(1, 2));
  }

  @Test
  @DisplayName("Should name the track by its language alone when the other track in it failed")
  void shouldNameTheTrackByItsLanguageAloneWhenTheOtherTrackInItFailed() {
    var file = probedFileWith(subtitle("eng"), subtitle("eng"));
    storeExtraction(
        file,
        extracted(0)
            .outcome(new SubtitleTrackOutcome.Failed(SubtitleTrackFailureReason.EXTRACTION_FAILED)),
        extracted(1));

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(valuesOf(NAME, subtitleRenditionLines(multivariant)))
        .containsExactly("English · SRT");
  }

  @Test
  @DisplayName("Should list no subtitle rendition when the whole extraction failed")
  void shouldListNoSubtitleRenditionWhenTheWholeExtractionFailed() {
    var file = probedFileWith(subtitle("eng"));
    extractions.publish(SubtitleExtractionFixture.failedBuilder(file.getId()).build());

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(multivariant).doesNotContain("TYPE=SUBTITLES");
  }

  @Test
  @DisplayName(
      "Should list a subtitle file's rendition after the media file's own text track when the"
          + " extraction read one")
  void shouldListASubtitleFilesRenditionAfterTheMediaFilesOwnTextTrackWhenTheExtractionReadOne() {
    var file = probedFileWith(subtitle("eng"));
    var subtitleFile = file.getFilepathUri().replaceFirst("\\.mkv$", ".srt");
    storeExtraction(
        file, extracted(0), extracted(1).subtitleFile(Optional.of(URI.create(subtitleFile))));

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(valuesOf(NAME, subtitleRenditionLines(multivariant)))
        .containsExactly("English · SRT", "Unknown · SRT");
    assertThat(valuesOf(URI_ATTRIBUTE, subtitleRenditionLines(multivariant)))
        .containsExactly("subtitles/0/stream.m3u8?" + QUERY, "subtitles/1/stream.m3u8?" + QUERY);
  }

  @ParameterizedTest
  @CsvSource({
    ".en.ass, English · ASS",
    ".en.ssa, English · SSA",
    ".en.vtt, English · WebVTT",
    ".en.SRT, English · SRT"
  })
  @DisplayName(
      "Should end a subtitle file's rendition name with a format word when its extension names the"
          + " format")
  void shouldEndASubtitleFilesRenditionNameWithAFormatWordWhenItsExtensionNamesTheFormat(
      String tokensAndExtension, String name) {
    var file = probedFileWith();
    storeExtraction(
        file, extracted(0).subtitleFile(Optional.of(subtitleFileBeside(file, tokensAndExtension))));

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(valuesOf(NAME, subtitleRenditionLines(multivariant))).containsExactly(name);
  }

  // The extraction numbers the English track 0, the failed French file 1 and the German file 2. The
  // German file follows the three tracks inside the media file and the French file, at position 4.
  @Test
  @DisplayName(
      "Should start a stream session on a subtitle file at its position when image tracks and a"
          + " failed subtitle file come before it")
  void shouldStartOnASubtitleFileAtItsPositionWhenImageTracksAndAFailedFileComeBeforeIt() {
    var file = probedFileWith(subtitle("eng"), imageSubtitle("spa"), imageSubtitle("ita"));
    storeExtraction(
        file,
        extracted(0),
        extracted(1)
            .subtitleFile(Optional.of(subtitleFileBeside(file, ".fr.srt")))
            .outcome(new SubtitleTrackOutcome.Failed(SubtitleTrackFailureReason.EXTRACTION_FAILED)),
        extracted(2).subtitleFile(Optional.of(subtitleFileBeside(file, ".de.srt"))));

    var session =
        accepted(
            streaming.createSession(
                createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
                    .subtitleTrackChoice(new SubtitleTrackChoice.AtPosition(4))
                    .build()));

    assertThat(session.getSubtitles().renditions())
        .extracting(SubtitleRendition::trackNumber, SubtitleRendition::position)
        .containsExactly(tuple(0, 0), tuple(2, 4));
    assertThat(session.getStartingSubtitleRendition())
        .map(SubtitleRendition::trackNumber)
        .contains(2);
  }

  // The captions follow the three tracks inside the media file at position 3, and the German file
  // follows the captions at position 4.
  @Test
  @DisplayName(
      "Should start a stream session on the captions at their position when they follow the"
          + " subtitle tracks inside the media file and come before a subtitle file")
  void shouldStartOnTheCaptionsAtTheirPositionAfterTheTracksInsideTheMediaFile() {
    var file = captionedFileWith(subtitle("eng"), imageSubtitle("spa"), imageSubtitle("ita"));
    storeExtraction(
        file,
        extracted(0),
        captions(1),
        extracted(2).subtitleFile(Optional.of(subtitleFileBeside(file, ".de.srt"))));

    var session =
        accepted(
            streaming.createSession(
                createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
                    .subtitleTrackChoice(new SubtitleTrackChoice.AtPosition(3))
                    .build()));

    assertThat(session.getSubtitles().renditions())
        .extracting(SubtitleRendition::trackNumber, SubtitleRendition::position)
        .containsExactly(tuple(0, 0), tuple(1, 3), tuple(2, 4));
    assertThat(session.getStartingSubtitleRendition())
        .map(SubtitleRendition::trackNumber)
        .contains(1);
  }

  // The extraction reads both PGS tracks, as tracks 1 and 2. The captions still follow the three
  // tracks inside the media file at position 3, and the German file follows them at position 4.
  @Test
  @DisplayName(
      "Should keep the captions and a subtitle file at their positions when the extraction read the"
          + " media file's PGS tracks")
  void shouldKeepTheCaptionsAndASubtitleFileAtTheirPositionsWhenTheExtractionReadPgsTracks() {
    var file = captionedFileWith(subtitle("eng"), imageSubtitle("spa"), imageSubtitle("ita"));
    storeExtraction(
        file,
        extracted(0),
        pgsExtracted(1),
        pgsExtracted(2),
        captions(3),
        extracted(4).subtitleFile(Optional.of(subtitleFileBeside(file, ".de.srt"))));

    var session =
        accepted(
            streaming.createSession(
                createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID()).build()));

    assertThat(session.getSubtitles().renditions())
        .extracting(SubtitleRendition::trackNumber, SubtitleRendition::position)
        .containsExactly(tuple(0, 0), tuple(3, 3), tuple(4, 4));
  }

  @Test
  @DisplayName(
      "Should list no subtitle rendition of a PGS track when the extraction kept the track's SUP"
          + " document")
  void shouldListNoSubtitleRenditionOfAPgsTrackWhenTheExtractionKeptTheTracksSupDocument() {
    var file = probedFileWith(subtitle("eng"), imageSubtitle("deu"));
    storeExtraction(file, extracted(0), pgsExtracted(1));

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(valuesOf(URI_ATTRIBUTE, subtitleRenditionLines(multivariant)))
        .containsExactly("subtitles/0/stream.m3u8?" + QUERY);
  }

  // The extraction numbers the PGS track 1, after the SubRip track. The VobSub track that no
  // extraction reads holds position 0 among the file's subtitle tracks, so the PGS track holds 2.
  @Test
  @DisplayName(
      "Should give a PGS track's SUP document the track's position among the file's subtitle tracks"
          + " of every format when a VobSub track comes first")
  void shouldGiveAPgsTracksSupDocumentItsPositionAmongEveryFormatWhenAVobSubTrackComesFirst() {
    var file = probedFileWith(vobSubSubtitle("eng"), subtitle("eng"), imageSubtitle("deu"));
    storeExtraction(file, extracted(0), pgsExtracted(1));

    var session = startSession(file);

    assertThat(session.getSubtitles().pgsDocuments()).containsExactly(new PgsDocument(1, 2));
  }

  @Test
  @DisplayName("Should keep no SUP document of a PGS track when the extraction failed that track")
  void shouldKeepNoSupDocumentOfAPgsTrackWhenTheExtractionFailedThatTrack() {
    var file = probedFileWith(imageSubtitle("eng"), imageSubtitle("deu"));
    storeExtraction(
        file,
        pgsExtracted(0),
        pgsExtracted(1)
            .outcome(
                new SubtitleTrackOutcome.Failed(SubtitleTrackFailureReason.EXTRACTION_FAILED)));

    var session = startSession(file);

    assertThat(session.getSubtitles().pgsDocuments()).containsExactly(new PgsDocument(0, 0));
  }

  @Test
  @DisplayName("Should list no subtitle rendition when the probe has no source snapshot")
  void shouldListNoSubtitleRenditionWhenTheProbeHasNoSourceSnapshot() {
    var file = probedFileWith(subtitle("eng"));
    storeExtraction(file, extracted(0));
    var source =
        new StoredSubtitleRenditions(
            new SubtitleExtractionReader(extractions, documents, new SimpleMeterRegistry()));

    var subtitles = source.subtitlesOf(file, defaultProbeBuilder().build());

    assertThat(subtitles).isEqualTo(StreamSessionSubtitles.none());
  }

  @Test
  @DisplayName("Should fail when the probe lacks a stream that the stored extraction read")
  void shouldFailWhenTheProbeLacksAStreamThatTheStoredExtractionRead() {
    var file = probedFileWith(subtitle("eng"));
    storeExtraction(file, extracted(0));
    var source =
        new StoredSubtitleRenditions(
            new SubtitleExtractionReader(extractions, documents, new SimpleMeterRegistry()));
    var probeWithoutTheStream = defaultProbeBuilder().sourceSnapshot(Optional.of(SNAPSHOT)).build();

    assertThatThrownBy(() -> source.subtitlesOf(file, probeWithoutTheStream))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("stream 2");
  }

  @Test
  @DisplayName(
      "Should list no subtitle rendition when a WebVTT document of the stored extraction is"
          + " missing")
  void shouldListNoSubtitleRenditionWhenAWebVttDocumentOfTheStoredExtractionIsMissing() {
    var file = probedFileWith(subtitle("eng"), subtitle("fre"));
    var extraction = storeExtraction(file, extracted(0), extracted(1));
    documents.deleteAttempt(folderOf(extraction));
    writeDocument(extraction, 0);

    var multivariant = playlists.generateMultivariantPlaylist(startSession(file), TOKEN);

    assertThat(multivariant).doesNotContain("TYPE=SUBTITLES");
  }

  @Test
  @DisplayName(
      "Should keep the stored extraction when a session starts without one of its WebVTT"
          + " documents")
  void shouldKeepTheStoredExtractionWhenASessionStartsWithoutOneOfItsWebVttDocuments() {
    var file = probedFileWith(subtitle("eng"), subtitle("fre"));
    var extraction = storeExtraction(file, extracted(0), extracted(1));
    documents.deleteAttempt(folderOf(extraction));
    writeDocument(extraction, 0);

    startSession(file);

    assertThat(extractions.findCurrent(file.getId(), SNAPSHOT)).contains(extraction);
  }

  private static Arguments attributeCase(
      String name, StreamInfo.StreamInfoBuilder stream, Map<String, String> attributes) {
    return Arguments.of(
        Named.of(name, AttributeCase.builder().stream(stream).attributes(attributes).build()));
  }

  private static Arguments namesCase(
      String file, List<StreamInfo.StreamInfoBuilder> streams, List<String> names) {
    return Arguments.of(Named.of(file, NamesCase.builder().streams(streams).names(names).build()));
  }

  // The attributes that the rendition of track 0 always carries, then these.
  @SafeVarargs
  private static Map<String, String> attributes(Map.Entry<String, String>... these) {
    var attributes = new LinkedHashMap<String, String>();
    attributes.put("TYPE", "SUBTITLES");
    attributes.put("GROUP-ID", "\"subs\"");
    attributes.put("URI", "\"subtitles/0/stream.m3u8?" + QUERY + "\"");
    Stream.of(these).forEach(attribute -> attributes.put(attribute.getKey(), attribute.getValue()));
    return attributes;
  }

  private static StreamInfo.StreamInfoBuilder subtitle(String language) {
    return StreamInfo.builder()
        .codecType("subtitle")
        .codec(Optional.of("subrip"))
        .language(Optional.of(language));
  }

  private static StreamInfo.StreamInfoBuilder imageSubtitle(String language) {
    return subtitle(language).codec(Optional.of("hdmv_pgs_subtitle"));
  }

  private static StreamInfo.StreamInfoBuilder vobSubSubtitle(String language) {
    return subtitle(language).codec(Optional.of("dvd_subtitle"));
  }

  private static URI subtitleFileBeside(MediaFile file, String tokensAndExtension) {
    return URI.create(file.getFilepathUri().replaceFirst("\\.mkv$", tokensAndExtension));
  }

  private static ExtractedTrack.ExtractedTrackBuilder extracted(int trackNumber) {
    return ExtractedTrack.builder()
        .trackNumber(trackNumber)
        .outcome(SubtitleTrackOutcome.Extracted.builder().cueCount(1).build())
        .subtitleFile(Optional.empty())
        .captionLanguageTag(Optional.empty());
  }

  private static ExtractedTrack.ExtractedTrackBuilder pgsExtracted(int trackNumber) {
    return extracted(trackNumber)
        .pgsStream(true)
        .outcome(
            SubtitleTrackOutcome.Extracted.builder()
                .originalDocument(Optional.of(OriginalDocumentFormat.PGS))
                .build());
  }

  private static ExtractedTrack.ExtractedTrackBuilder captions(int trackNumber) {
    return extracted(trackNumber).videoStreamCaptions(true).captionLanguageTag(Optional.of("en"));
  }

  private static SubtitleTrackOutcome lostLines(LostLineReason reason) {
    return SubtitleTrackOutcome.Extracted.builder()
        .cueCount(40)
        .lostLines(Map.of(reason, 3L))
        .build();
  }

  private MediaFile captionedFileWith(StreamInfo.StreamInfoBuilder... subtitleStreams) {
    return probedFile(Presence.PRESENT, subtitleStreams);
  }

  private MediaFile probedFileWith(StreamInfo.StreamInfoBuilder... subtitleStreams) {
    return probedFile(Presence.ABSENT, subtitleStreams);
  }

  // The video at stream 0, English AAC audio at stream 1, then the subtitle streams in this order.
  private MediaFile probedFile(
      Presence captionData, StreamInfo.StreamInfoBuilder... subtitleStreams) {
    var mediaFile =
        mediaFiles.save(
            MediaFile.builder()
                .filepathUri("file:///media/movies/" + UUID.randomUUID() + ".mkv")
                .filename("subtitled.mkv")
                .status(MediaFileStatus.MATCHED)
                .size(SNAPSHOT.size())
                .build());
    var probe =
        defaultProbeBuilder()
            .duration(MEDIA_DURATION)
            .keyframes(ProbeFixture.keyframesEvery(Duration.ofSeconds(2), MEDIA_DURATION))
            .build();
    var streams = new ArrayList<StreamInfo>();
    streams.add(ProbeFixture.videoStreamBuilder(probe).captionData(captionData).build());
    streams.add(
        ProbeFixture.audioStreamBuilder("aac")
            .index(1)
            .channels(OptionalInt.of(2))
            .language(Optional.of("eng"))
            .build());
    for (var subtitleStream : subtitleStreams) {
      streams.add(subtitleStream.index(streams.size()).build());
    }

    this.subtitleStreams.put(mediaFile.getId(), streams.subList(2, streams.size()));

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

  // Each extracted track's WebVTT document holds one cue from 1 s to 2 s that names the track.
  private SubtitleExtraction storeExtraction(
      MediaFile file, ExtractedTrack.ExtractedTrackBuilder... tracks) {
    var builtTracks = Stream.of(tracks).map(ExtractedTrack.ExtractedTrackBuilder::build).toList();
    var readStreams = streamsReadBy(file, builtTracks);
    var results =
        builtTracks.stream()
            .map(track ->
                new SubtitleTrackResult(extractionTrackOf(readStreams, track), track.outcome()))
            .toList();
    var version = versionOf(results);
    var inputs =
        SubtitleExtractionInputs.builder()
            .snapshot(SNAPSHOT)
            .extractionVersion(version)
            .tracks(results.stream().map(SubtitleTrackResult::track).toList())
            .build();
    var extraction =
        SubtitleExtraction.builder()
            .mediaFileId(file.getId())
            .attemptId(UUID.randomUUID())
            .snapshot(SNAPSHOT)
            .extractionVersion(version)
            .inputsDigest(inputs.digest())
            .outcome(new SubtitleExtractionOutcome.Extracted(results, List.of()))
            .build();
    assertThat(extractions.publish(extraction)).isTrue();
    results.stream()
        .filter(result -> result.outcome() instanceof SubtitleTrackOutcome.Extracted)
        .forEach(result -> writeDocumentOf(extraction, result.track()));
    return extraction;
  }

  // Track n reads stream n of these: the file's text subtitle streams, with its PGS streams among
  // them when the extraction reads a PGS track. No extraction reads a VobSub stream.
  private List<StreamInfo> streamsReadBy(MediaFile file, List<ExtractedTrack> tracks) {
    var readsPgs = tracks.stream().anyMatch(ExtractedTrack::pgsStream);
    return subtitleStreams.get(file.getId()).stream()
        .filter(stream -> !stream.codec().equals(Optional.of("dvd_subtitle")))
        .filter(stream -> readsPgs || !stream.codec().equals(Optional.of("hdmv_pgs_subtitle")))
        .toList();
  }

  // The language tag is the one that the extraction's inputs give the stream, or the captions'.
  private static SubtitleExtractionTrack extractionTrackOf(
      List<StreamInfo> readStreams, ExtractedTrack track) {
    if (track.videoStreamCaptions()) {
      return SubtitleExtractionTrack.builder()
          .trackNumber(track.trackNumber())
          .source(new SubtitleTrackSource.VideoStreamCaptions(0))
          .languageTag(track.captionLanguageTag())
          .build();
    }

    if (track.subtitleFile().isPresent()) {
      return SubtitleExtractionTrack.builder()
          .trackNumber(track.trackNumber())
          .source(new SubtitleTrackSource.SubtitleFile(track.subtitleFile().get()))
          .build();
    }

    var stream = readStreams.get(track.trackNumber());
    SubtitleTrackSource source = new SubtitleTrackSource.InFileStream(stream.index());
    if (track.pgsStream()) {
      source = new SubtitleTrackSource.InFilePgsStream(stream.index());
    }

    return SubtitleExtractionTrack.builder()
        .trackNumber(track.trackNumber())
        .source(source)
        .languageTag(stream.language().flatMap(Language::ofFileCode).map(Language::tag))
        .build();
  }

  private static int versionOf(List<SubtitleTrackResult> results) {
    if (results.stream()
        .anyMatch(
            result -> result.track().source() instanceof SubtitleTrackSource.InFilePgsStream)) {
      return SubtitleExtractionVersion.PGS_TRACKS;
    }

    return SubtitleExtractionVersion.TEXT_SUBTITLES;
  }

  // A PGS track's only document is its SUP document.
  private void writeDocumentOf(SubtitleExtraction extraction, SubtitleExtractionTrack track) {
    if (!(track.source() instanceof SubtitleTrackSource.InFilePgsStream)) {
      writeDocument(extraction, track.trackNumber());
      return;
    }

    try (var output =
        documents.create(
            folderOf(extraction),
            new SubtitleAttemptFile.OriginalDocument(
                track.trackNumber(), OriginalDocumentFormat.PGS))) {
      output.write(new byte[] {0x50, 0x47});
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void writeDocument(SubtitleExtraction extraction, int trackNumber) {
    var document = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n" + cueOf(trackNumber) + "\n";
    try (var output =
        documents.create(
            folderOf(extraction), new SubtitleAttemptFile.WebVttDocument(trackNumber))) {
      output.write(document.getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String cueOf(int trackNumber) {
    return "The cue of track " + trackNumber;
  }

  private static SubtitleAttemptFolder folderOf(SubtitleExtraction extraction) {
    return new SubtitleAttemptFolder(extraction.mediaFileId(), extraction.attemptId());
  }

  private StreamSession startSession(MediaFile file) {
    return accepted(
        streaming.createSession(
            createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
                .playbackSessionId(PLAYBACK_SESSION_ID)
                .build()));
  }

  private String multivariantOf(StreamSession session) {
    return playlists.generateMultivariantPlaylist(session, TOKEN);
  }

  private static List<String> streamInfLines(String multivariant) {
    return multivariant.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:")).toList();
  }

  private static List<String> valuesOf(Pattern attribute, List<String> lines) {
    return lines.stream()
        .map(attribute::matcher)
        .filter(Matcher::find)
        .map(matcher -> matcher.group(1))
        .toList();
  }

  private StreamSessionService streaming(SubtitleRenditionSource subtitleRenditions) {
    var segmentStore = new FakeSegmentStore();
    var registry = new FakeRuntimeStreamSessionRegistry();
    var meters = new SimpleMeterRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(workers)
            .segmentStore(segmentStore)
            .properties(PROPERTIES)
            .runtimeRegistry(registry)
            .heldRequests(workers.heldSegmentRequests())
            .build();
    return streamSessionServiceBuilder()
        .mediaFileRepository(mediaFiles)
        .connectedWorkers(workers)
        .segmentStore(segmentStore)
        .playbackProbeService(playbackProbeServiceBuilder(probes).build())
        .transcodeDecisionService(new TranscodeDecisionService(PROPERTIES, meters))
        .qualityLadderService(new QualityLadderService())
        .properties(PROPERTIES)
        .authorityGate(new FakePlaybackAuthorityGate())
        .runtimeRegistry(registry)
        .producerLifecycle(rig.lifecycle())
        .deliveryCoordinator(rig.coordinator())
        .unservedSegments(rig.unservedSegments())
        .meterRegistry(meters)
        .sessionMedia(
            new SessionMediaChooser(
                (profileId, file) -> languagePreferences.languagePreferenceFor(profileId, file),
                subtitleRenditions))
        .build();
  }

  /** One subtitle stream of a file, and the attributes of its rendition's EXT-X-MEDIA line. */
  @Builder
  private record AttributeCase(
      StreamInfo.StreamInfoBuilder stream, Map<String, String> attributes) {}

  /** The text subtitle streams of a file, each extracted, and their renditions' names in order. */
  @Builder
  private record NamesCase(List<StreamInfo.StreamInfoBuilder> streams, List<String> names) {}

  /**
   * Track {@code trackNumber} of an extraction, which read a subtitle stream as text or PGS, the
   * subtitle file beside the media file, or the captions of the video at stream 0.
   */
  @Builder
  private record ExtractedTrack(
      int trackNumber,
      SubtitleTrackOutcome outcome,
      Optional<URI> subtitleFile,
      boolean videoStreamCaptions,
      boolean pgsStream,
      Optional<String> captionLanguageTag) {}
}
