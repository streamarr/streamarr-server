package com.streamarr.server.domain.streaming;

import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.streamarr.server.domain.media.LearnedStreamEnd;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Media Probe Tests")
class MediaProbeTest {

  private static final String MATROSKA_DEMUXER = "matroska,webm";
  private static final String MOV_DEMUXER = "mov,mp4,m4a,3gp,3g2,mj2";
  private static final Duration ONE_SEGMENT = Duration.ofSeconds(6);

  @ParameterizedTest
  @ValueSource(strings = {"hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle"})
  @DisplayName(
      "Should find a forced image subtitle when its language matches the first audio track")
  void shouldFindAForcedImageSubtitleWhenItsLanguageMatchesTheFirstAudioTrack(String codec) {
    var probe =
        probe(audio("eng"), audio("fra"), subtitle(codec, "eng").forcedDisposition(true).build());

    assertThat(probe.forcedImageSubtitlesInAnAudioLanguage()).isNotEmpty();
  }

  @Test
  @DisplayName("Should find a forced image subtitle when its language matches a later audio track")
  void shouldFindAForcedImageSubtitleWhenItsLanguageMatchesALaterAudioTrack() {
    var probe =
        probe(
            audio("eng"),
            audio("fra"),
            subtitle("hdmv_pgs_subtitle", "fra").forcedDisposition(true).build());

    assertThat(probe.forcedImageSubtitlesInAnAudioLanguage()).isNotEmpty();
  }

  @Test
  @DisplayName("Should match the languages without regard to case")
  void shouldMatchTheLanguagesWithoutRegardToCase() {
    var probe =
        probe(audio("eng"), subtitle("hdmv_pgs_subtitle", "ENG").forcedDisposition(true).build());

    assertThat(probe.forcedImageSubtitlesInAnAudioLanguage()).isNotEmpty();
  }

  // ISO 639-2 gives 20 languages a bibliographic and a terminological code, and files carry either,
  // or the ISO 639-1 code.
  @ParameterizedTest(name = "audio {0}, subtitle {1}")
  @CsvSource({
    "fra, fre",
    "fre, fra",
    "deu, ger",
    "zho, chi",
    "en, eng",
    "eng, en",
    "fr, fre",
    "pt-BR, pt_br",
    "pt-PT, por"
  })
  @DisplayName(
      "Should find a forced image subtitle when its language code is an alias of the audio's")
  void shouldFindAForcedImageSubtitleWhenItsLanguageCodeIsAnAliasOfTheAudios(
      String audioLanguage, String subtitleLanguage) {
    var probe =
        probe(
            audio("eng"),
            audio(audioLanguage),
            subtitle("hdmv_pgs_subtitle", subtitleLanguage).forcedDisposition(true).build());

    assertThat(probe.forcedImageSubtitlesInAnAudioLanguage()).isNotEmpty();
  }

  // A tag that names no known language, such as und, says nothing about the track's language.
  @ParameterizedTest(name = "\"{0}\"")
  @ValueSource(strings = {"und", "", "qqq"})
  @DisplayName(
      "Should find no forced subtitle when the audio and the forced track share a tag that names"
          + " no language")
  void shouldFindNoForcedSubtitleWhenTheAudioAndTheForcedTrackShareATagThatNamesNoLanguage(
      String tag) {
    var probe =
        probe(audio(tag), subtitle("hdmv_pgs_subtitle", tag).forcedDisposition(true).build());

    assertThat(probe.forcedImageSubtitlesInAnAudioLanguage()).isEmpty();
    assertThat(probe.forcedImageSubtitleInTheSessionAudioLanguage()).isEmpty();
  }

  @Test
  @DisplayName("Should find no forced subtitle when two unknown two-letter codes differ")
  void shouldFindNoForcedSubtitleWhenTwoUnknownTwoLetterCodesDiffer() {
    var probe =
        probe(audio("qq"), subtitle("hdmv_pgs_subtitle", "qz").forcedDisposition(true).build());

    assertThat(probe.forcedImageSubtitlesInAnAudioLanguage()).isEmpty();
  }

  @Test
  @DisplayName("Should find no forced subtitle when the forced image track matches no audio track")
  void shouldFindNoForcedSubtitleWhenTheForcedImageTrackMatchesNoAudioTrack() {
    var probe =
        probe(
            audio("eng"),
            audio("fra"),
            subtitle("hdmv_pgs_subtitle", "deu").forcedDisposition(true).build());

    assertThat(probe.forcedImageSubtitlesInAnAudioLanguage()).isEmpty();
  }

  @Test
  @DisplayName("Should find no forced subtitle when the image track in the language is not forced")
  void shouldFindNoForcedSubtitleWhenTheImageTrackInTheLanguageIsNotForced() {
    var probe = probe(audio("eng"), subtitle("hdmv_pgs_subtitle", "eng").build());

    assertThat(probe.forcedImageSubtitlesInAnAudioLanguage()).isEmpty();
  }

  @Test
  @DisplayName("Should find no forced subtitle when the forced track in the language is text")
  void shouldFindNoForcedSubtitleWhenTheForcedTrackInTheLanguageIsText() {
    var probe = probe(audio("eng"), subtitle("subrip", "eng").forcedDisposition(true).build());

    assertThat(probe.forcedImageSubtitlesInAnAudioLanguage()).isEmpty();
  }

  @Test
  @DisplayName("Should find no forced subtitle when no audio track names a language")
  void shouldFindNoForcedSubtitleWhenNoAudioTrackNamesALanguage() {
    var probe =
        probe(
            audioStreamBuilder("aac").build(),
            subtitle("hdmv_pgs_subtitle", "eng").forcedDisposition(true).build());

    assertThat(probe.forcedImageSubtitlesInAnAudioLanguage()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should find the forced image track in the session audio's language when the session plays"
          + " a later audio track")
  void shouldFindTheForcedImageTrackInTheSessionAudiosLanguageWhenTheSessionPlaysALaterTrack() {
    var english = subtitle("hdmv_pgs_subtitle", "eng").index(3).forcedDisposition(true).build();
    var french = subtitle("hdmv_pgs_subtitle", "fra").index(4).forcedDisposition(true).build();
    var probe =
        probe(audioIn("eng").index(1).build(), audioIn("fra").index(2).build(), english, french);

    assertThat(probe.forcedImageSubtitleInTheSessionAudioLanguage()).contains(english);
    assertThat(probe.withSessionAudioTrackAt(1).forcedImageSubtitleInTheSessionAudioLanguage())
        .contains(french);
  }

  @Test
  @DisplayName(
      "Should find the first forced image track in stream order when two are in the session"
          + " audio's language")
  void shouldFindTheFirstForcedImageTrackInStreamOrderWhenTwoAreInTheSessionAudiosLanguage() {
    var vobSub = subtitle("dvd_subtitle", "fre").index(4).forcedDisposition(true).build();
    var pgs = subtitle("hdmv_pgs_subtitle", "fr").index(2).forcedDisposition(true).build();
    var probe = probe(audioIn("fra").index(1).build(), vobSub, pgs);

    assertThat(probe.forcedImageSubtitleInTheSessionAudioLanguage()).contains(pgs);
  }

  @Test
  @DisplayName(
      "Should find no forced image track when the session audio's language has only a forced text"
          + " track and an image track that is not forced")
  void shouldFindNoForcedImageTrackWhenTheLanguageHasOnlyAForcedTextTrackAndAnUnforcedImageTrack() {
    var probe =
        probe(
            audioIn("eng").index(1).build(),
            subtitle("subrip", "eng").index(2).forcedDisposition(true).build(),
            subtitle("hdmv_pgs_subtitle", "eng").index(3).build(),
            subtitle("hdmv_pgs_subtitle", "fra").index(4).forcedDisposition(true).build());

    assertThat(probe.forcedImageSubtitleInTheSessionAudioLanguage()).isEmpty();
  }

  @Test
  @DisplayName("Should find no forced image track when the session's audio track names no language")
  void shouldFindNoForcedImageTrackWhenTheSessionsAudioTrackNamesNoLanguage() {
    var probe =
        probe(
            audioStreamBuilder("aac").index(1).build(),
            subtitle("hdmv_pgs_subtitle", "eng").index(2).forcedDisposition(true).build());

    assertThat(probe.forcedImageSubtitleInTheSessionAudioLanguage()).isEmpty();
  }

  @ParameterizedTest(name = "forced text track in {0}")
  @CsvSource({"eng, true", "en, true", "fra, false"})
  @DisplayName(
      "Should find a forced text track in the session audio's language only when the track's tag"
          + " names that language")
  void shouldFindAForcedTextTrackInTheSessionAudiosLanguageOnlyWhenTheTracksTagNamesIt(
      String language, boolean found) {
    var probe =
        probe(
            audioIn("eng").index(1).build(),
            subtitle("subrip", language).index(2).forcedDisposition(true).build(),
            subtitle("subrip", "eng").index(3).build(),
            subtitle("hdmv_pgs_subtitle", "eng").index(4).forcedDisposition(true).build());

    assertThat(probe.hasForcedTextSubtitleInTheSessionAudioLanguage()).isEqualTo(found);
  }

  // A position names one track for good, whatever order or flags the probe stores.
  @Test
  @DisplayName(
      "Should name the subtitle track at each position in stream order when the probe lists a"
          + " default forced track first")
  void shouldNameTheSubtitleTrackAtEachPositionInStreamOrderWhenADefaultForcedTrackIsFirst() {
    var text = subtitle("subrip", "eng").index(2).build();
    var pgs = subtitle("hdmv_pgs_subtitle", "eng").index(4).build();
    var vobSub =
        subtitle("dvd_subtitle", "fra").index(5).isDefault(true).forcedDisposition(true).build();
    var probe = probe(vobSub, audioStreamBuilder("aac").index(3).build(), pgs, text);

    assertThat(Stream.of(0, 1, 2).map(probe::subtitleTrackAt).flatMap(Optional::stream).toList())
        .containsExactly(text, pgs, vobSub);
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 3})
  @DisplayName("Should name no subtitle track when the position is outside the file's tracks")
  void shouldNameNoSubtitleTrackWhenThePositionIsOutsideTheFilesTracks(int position) {
    var probe =
        probe(
            subtitle("subrip", "eng").index(2).build(),
            subtitle("hdmv_pgs_subtitle", "eng").index(4).build(),
            subtitle("dvd_subtitle", "fra").index(5).build());

    assertThat(probe.subtitleTrackAt(position)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should name the burned-in subtitle of an image track and none of a text track when a"
          + " position names either")
  void shouldNameTheBurnedInSubtitleOfAnImageTrackAndNoneOfATextTrackWhenAPositionNamesEither() {
    var probe =
        probe(
            subtitle("subrip", "eng").index(2).build(),
            subtitle("hdmv_pgs_subtitle", "eng").index(4).build());

    assertThat(probe.burnedInSubtitleAt(1))
        .contains(new BurnedInSubtitle(4, ImageSubtitleFormat.PGS));
    assertThat(probe.burnedInSubtitleAt(0)).isEmpty();
    assertThat(probe.burnedInSubtitleAt(2)).isEmpty();
  }

  // ADR 0114: a forced word in the written name marks a subtitle track forced, unless negated.
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Forced",
        "English (Forced)",
        "FORCED SUBS",
        "Signs-forced",
        "Songs Non-Forced, Signs Forced"
      })
  @DisplayName("Should find a forced image subtitle when only its title says forced")
  void shouldFindAForcedImageSubtitleWhenOnlyItsTitleSaysForced(String title) {
    var probe =
        probe(audio("eng"), subtitle("hdmv_pgs_subtitle", "eng").title(Optional.of(title)).build());

    assertThat(probe.forcedImageSubtitlesInAnAudioLanguage()).isNotEmpty();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"Non-Forced", "non forced", "Not Forced", "English (NOT-FORCED)", "No Forced"})
  @DisplayName("Should find no forced subtitle when the title negates the forced word")
  void shouldFindNoForcedSubtitleWhenTheTitleNegatesTheForcedWord(String title) {
    var probe =
        probe(audio("eng"), subtitle("hdmv_pgs_subtitle", "eng").title(Optional.of(title)).build());

    assertThat(probe.forcedImageSubtitlesInAnAudioLanguage()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"Reinforced", "Forcedly", "Unforced"})
  @DisplayName("Should find no forced subtitle when the title only holds forced inside a word")
  void shouldFindNoForcedSubtitleWhenTheTitleOnlyHoldsForcedInsideAWord(String title) {
    var probe =
        probe(audio("eng"), subtitle("hdmv_pgs_subtitle", "eng").title(Optional.of(title)).build());

    assertThat(probe.forcedImageSubtitlesInAnAudioLanguage()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should find a forced image subtitle when an untitled track's handler name says forced")
  void shouldFindAForcedImageSubtitleWhenAnUntitledTracksHandlerNameSaysForced() {
    var probe =
        probe(
            audio("eng"),
            subtitle("hdmv_pgs_subtitle", "eng")
                .handlerName(Optional.of("Forced Subtitles"))
                .build());

    assertThat(probe.forcedImageSubtitlesInAnAudioLanguage()).isNotEmpty();
  }

  @Test
  @DisplayName("Should find no forced subtitle when only a titled track's handler name says forced")
  void shouldFindNoForcedSubtitleWhenOnlyATitledTracksHandlerNameSaysForced() {
    var probe =
        probe(
            audio("eng"),
            subtitle("hdmv_pgs_subtitle", "eng")
                .title(Optional.of("Signs"))
                .handlerName(Optional.of("Forced Subtitles"))
                .build());

    assertThat(probe.forcedImageSubtitlesInAnAudioLanguage()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should find a forced image subtitle when the forced disposition is set and the title"
          + " says Non-Forced")
  void shouldFindAForcedImageSubtitleWhenTheForcedDispositionIsSetAndTheTitleSaysNonForced() {
    var probe =
        probe(
            audio("eng"),
            subtitle("hdmv_pgs_subtitle", "eng")
                .forcedDisposition(true)
                .title(Optional.of("Non-Forced"))
                .build());

    assertThat(probe.forcedImageSubtitlesInAnAudioLanguage()).isNotEmpty();
  }

  // The session plays the first audio stream that the probe lists, and every audio decision reads
  // the probe's audio facts.
  @Test
  @DisplayName(
      "Should list the named audio track first and take the audio facts from it when a session"
          + " names a later track")
  void shouldListTheNamedAudioTrackFirstAndTakeTheAudioFactsFromItWhenASessionNamesALaterTrack() {
    var video = StreamInfo.builder().index(0).codecType("video").build();
    var english = audioIn("eng").index(1).build();
    var french =
        audioStreamBuilder("ac3")
            .index(2)
            .language(Optional.of("fra"))
            .channels(OptionalInt.of(6))
            .bitrate(OptionalLong.of(448_000))
            .audioProperties(
                Optional.of(
                    AudioStreamProperties.builder()
                        .channelLayout(Optional.of("5.1(side)"))
                        .build()))
            .build();
    var subtitle = subtitle("subrip", "eng").index(3).build();

    var named = probe(video, english, french, subtitle).withSessionAudioTrackAt(1);

    assertThat(named.streams()).containsExactly(video, french, english, subtitle);
    assertThat(named.audioCodec()).isEqualTo("ac3");
    assertThat(named.audioChannels()).hasValue(6);
    assertThat(named.audioBitrate()).hasValue(448_000);
    assertThat(named.audioChannelLayout()).contains("5.1(side)");
    assertThat(named.sessionAudioTrackPosition()).hasValue(1);
  }

  @Test
  @DisplayName("Should keep the probe when a session names its first audio track")
  void shouldKeepTheProbeWhenASessionNamesItsFirstAudioTrack() {
    var probe = probe(audioIn("eng").index(1).build(), audioIn("fra").index(2).build());

    assertThat(probe.withSessionAudioTrackAt(0)).isEqualTo(probe);
  }

  // Chromium and Firefox start on a Matroska file's first audio track whatever its default flags
  // say. The streams are listed second track first, as for a session that names the second track,
  // so the answer must come from stream order.
  @ParameterizedTest(name = "first default {0}, second default {1}")
  @CsvSource({"false, false", "true, false", "true, true", "false, true"})
  @DisplayName(
      "Should start every non-selecting player on a Matroska file's first audio track whatever its"
          + " default flags")
  void shouldStartEveryNonSelectingPlayerOnAMatroskaFilesFirstAudioTrackWhateverItsDefaultFlags(
      boolean firstIsDefault, boolean secondIsDefault) {
    var probe =
        probeIn(
            MATROSKA_DEMUXER,
            Optional.empty(),
            audioIn("fra").index(2).isDefault(secondIsDefault).build(),
            audioIn("eng").index(1).isDefault(firstIsDefault).build());

    assertThat(probe.startsOnTheFirstAudioTrack()).isTrue();
  }

  // In an MP4 or MOV file, Chromium starts on the first audio track whose enabled flag is set,
  // which ffprobe reports as the default flag, and Firefox on the first audio track. They agree
  // unless only a later track is enabled. The streams are listed second track first.
  @ParameterizedTest(name = "major brand {0}, first enabled {1}, second enabled {2}")
  @CsvSource({
    "isom, false, false, true",
    "isom, true, false, true",
    "isom, true, true, true",
    "isom, false, true, false",
    "'qt  ', false, true, false"
  })
  @DisplayName(
      "Should start every non-selecting player on an MP4 or MOV file's first audio track unless"
          + " only a later one is enabled")
  void
      shouldStartEveryNonSelectingPlayerOnAnMp4OrMovFilesFirstAudioTrackUnlessOnlyALaterOneIsEnabled(
          String majorBrand,
          boolean firstIsEnabled,
          boolean secondIsEnabled,
          boolean startsOnTheFirst) {
    var probe =
        probeIn(
            MOV_DEMUXER,
            Optional.of(majorBrand),
            audioIn("fra").index(2).isDefault(secondIsEnabled).build(),
            audioIn("eng").index(1).isDefault(firstIsEnabled).build());

    assertThat(probe.startsOnTheFirstAudioTrack()).isEqualTo(startsOnTheFirst);
  }

  // Once any audio or video track of an MP4 or MOV file is enabled, Chromium skips every audio
  // track that is not, so it plays no audio when only the video track is enabled.
  @ParameterizedTest(name = "first audio track enabled {0}")
  @CsvSource({"false, false", "true, true"})
  @DisplayName(
      "Should start every non-selecting player on an MP4 file's first audio track beside an enabled"
          + " video track only when that audio track is enabled")
  void
      shouldStartEveryNonSelectingPlayerOnAnMp4FilesFirstAudioTrackBesideAnEnabledVideoTrackOnlyWhenThatAudioTrackIsEnabled(
          boolean firstIsEnabled, boolean startsOnTheFirst) {
    var probe =
        probeIn(
            MOV_DEMUXER,
            Optional.of("isom"),
            StreamInfo.builder().index(0).codecType("video").isDefault(true).build(),
            audioIn("eng").index(1).isDefault(firstIsEnabled).build(),
            audioIn("fra").index(2).build());

    assertThat(probe.startsOnTheFirstAudioTrack()).isEqualTo(startsOnTheFirst);
  }

  // An MP4 file reads the enabled flags, so the answer must not depend on a first audio track.
  @Test
  @DisplayName("Should start a non-selecting player on the first audio track when there is none")
  void shouldStartANonSelectingPlayerOnTheFirstAudioTrackWhenThereIsNone() {
    var probe =
        probeIn(
            MOV_DEMUXER,
            Optional.of("isom"),
            StreamInfo.builder().index(0).codecType("video").isDefault(true).build(),
            subtitle("mov_text", "eng").index(1).build());

    assertThat(probe.startsOnTheFirstAudioTrack()).isTrue();
  }

  // BT.709 is the matrix of high-definition video and BT.601 that of standard definition. ADR 0013
  // draws the line at 1280 wide or more than 576 high.
  @ParameterizedTest(name = "{0}x{1} as {2}")
  @CsvSource({
    "1920, 1080, BT709",
    "1280, 720, BT709",
    "1280, 536, BT709",
    "1024, 577, BT709",
    "1279, 576, BT601",
    "720, 576, BT601",
    "720, 480, BT601"
  })
  @DisplayName(
      "Should assume BT.709 when an SDR picture that names no matrix is at least 1280 wide or more"
          + " than 576 high and BT.601 when it is smaller")
  void
      shouldAssumeBt709WhenAnSdrPictureThatNamesNoMatrixIsAtLeast1280WideOrMoreThan576HighAndBt601WhenItIsSmaller(
          int width, int height, AssumedSourceMatrix expected) {
    var probe =
        probeWithoutAMatrix(VideoPlaybackFactsFixture.SDR).width(width).height(height).build();

    assertThat(probe.assumedSourceMatrix()).contains(expected);
  }

  @Test
  @DisplayName(
      "Should assume a matrix by the picture's size when the compatible base of a picture that"
          + " names no matrix is unspecified")
  void
      shouldAssumeAMatrixByThePicturesSizeWhenTheCompatibleBaseOfAPictureThatNamesNoMatrixIsUnspecified() {
    var probe = probeWithoutAMatrix(VideoDynamicRange.UNSPECIFIED).width(1920).height(1080).build();

    assertThat(probe.assumedSourceMatrix()).contains(AssumedSourceMatrix.BT709);
  }

  @Test
  @DisplayName("Should assume no matrix when the video stream names one")
  void shouldAssumeNoMatrixWhenTheVideoStreamNamesOne() {
    var probe =
        probeOf(
            VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                .videoProperties(
                    Optional.of(
                        VideoPlaybackFactsFixture.h264HighPropertiesBuilder()
                            .matrixCoefficients(Optional.of(MatrixCoefficients.SMPTE170M))
                            .build())));

    assertThat(probe.assumedSourceMatrix()).isEmpty();
  }

  // The size rule holds for SDR pictures only: PQ and HLG use BT.2020, and Dolby Vision without a
  // compatible base uses no YCbCr matrix.
  @ParameterizedTest(name = "{0}")
  @MethodSource("rangesThatAreNotSdr")
  @DisplayName(
      "Should assume no matrix when the compatible base of a picture that names no matrix is PQ,"
          + " HLG or none")
  void shouldAssumeNoMatrixWhenTheCompatibleBaseOfAPictureThatNamesNoMatrixIsPqHlgOrNone(
      String base, VideoDynamicRange range) {
    var probe = probeWithoutAMatrix(range).build();

    assertThat(probe.assumedSourceMatrix()).isEmpty();
  }

  static Stream<Arguments> rangesThatAreNotSdr() {
    return Stream.of(
        Arguments.of("PQ", VideoPlaybackFactsFixture.rangeWithoutEnhancement(CompatibleBase.PQ)),
        Arguments.of("HLG", VideoPlaybackFactsFixture.rangeWithoutEnhancement(CompatibleBase.HLG)),
        Arguments.of("none", VideoPlaybackFactsFixture.dolbyVisionProfile5()));
  }

  @Test
  @DisplayName("Should assume no matrix when the probe stored no color facts of the video stream")
  void shouldAssumeNoMatrixWhenTheProbeStoredNoColorFactsOfTheVideoStream() {
    var probe =
        probeOf(VideoPlaybackFactsFixture.sdrH264FactsBuilder().videoProperties(Optional.empty()));

    assertThat(probe.assumedSourceMatrix()).isEmpty();
  }

  @Test
  @DisplayName("Should assume no matrix when the probe stored no playback facts")
  void shouldAssumeNoMatrixWhenTheProbeStoredNoPlaybackFacts() {
    var probe =
        StreamSessionFixture.defaultProbeBuilder().videoPlaybackFacts(Optional.empty()).build();

    assertThat(probe.assumedSourceMatrix()).isEmpty();
  }

  // A stream of the given range whose stored color facts name no matrix.
  private static MediaProbe.MediaProbeBuilder probeWithoutAMatrix(VideoDynamicRange range) {
    return StreamSessionFixture.defaultProbeBuilder()
        .videoPlaybackFacts(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .dynamicRange(range)
                    .videoProperties(
                        Optional.of(
                            VideoPlaybackFactsFixture.h264HighPropertiesBuilder()
                                .matrixCoefficients(Optional.empty())
                                .build()))
                    .build()));
  }

  @Test
  @DisplayName("Should distinguish stated and learned ends when choosing another audio track")
  void shouldDistinguishStatedAndLearnedEndsWhenChoosingAnotherAudioTrack() {
    var stated = audioIn("eng").index(1).endTime(Optional.of(Duration.ofSeconds(10))).build();
    var unknown = audioIn("fra").index(2).endTime(Optional.empty()).build();
    var learned =
        List.of(
            LearnedStreamEnd.builder()
                .mediaFileId(UUID.randomUUID())
                .snapshot(new SourceFileSnapshot(1, Instant.EPOCH))
                .streamIndex(1)
                .endTime(Duration.ofSeconds(12))
                .build(),
            LearnedStreamEnd.builder()
                .mediaFileId(UUID.randomUUID())
                .snapshot(new SourceFileSnapshot(1, Instant.EPOCH))
                .streamIndex(2)
                .endTime(Duration.ofSeconds(20))
                .build());

    var withEnds = probe(stated, unknown).withLearnedEndTimes(learned).withLearnedEndTimes(learned);

    assertThat(withEnds.probedSessionAudioEnd()).contains(Duration.ofSeconds(10));
    var switched = withEnds.withSessionAudioTrackAt(1);
    assertThat(switched.audioStreams().getFirst().endTime()).contains(Duration.ofSeconds(20));
    assertThat(switched.probedSessionAudioEnd()).isEmpty();
    assertThat(switched.withSessionAudioTrackAt(0).probedSessionAudioEnd())
        .contains(Duration.ofSeconds(10));
  }

  // A keyframe packet scan replaces the end that a job attempt learned, so the scanned end counts
  // as a known end even when a job attempt learned the stream's end first.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @DisplayName("Should trust a scanned audio end when the header states no end")
  void shouldTrustAScannedAudioEndWhenTheHeaderStatesNoEnd(boolean learnedByAttemptFirst) {
    var probe = probe(audioIn("eng").index(1).endTime(Optional.empty()).build());
    if (learnedByAttemptFirst) {
      probe = probe.withLearnedEndTimes(List.of(attemptLearnedEnd(1, Duration.ofSeconds(10))));
    }

    var scanned = probe.withLearnedEndTimes(List.of(scannedEnd(1, Duration.ofSeconds(12))));

    assertThat(scanned.probedSessionAudioEnd()).contains(Duration.ofSeconds(12));
  }

  private static MediaProbe probeOf(VideoPlaybackFacts.VideoPlaybackFactsBuilder facts) {
    return StreamSessionFixture.defaultProbeBuilder()
        .videoPlaybackFacts(Optional.of(facts.build()))
        .build();
  }

  // A healthy file's audio can outlast its last picture. The session delivers both streams, so its
  // media ends where the audio ends, and a copy lists the audio after the last picture.
  @Test
  @DisplayName(
      "Should end the media at the audio's end when the session's audio outlasts the video")
  void shouldEndTheMediaAtTheAudiosEndWhenTheSessionsAudioOutlastsTheVideo() {
    var probe =
        probeLasting(Duration.ofSeconds(20), video(), audio(1))
            .withLearnedEndTimes(List.of(scannedEnd(0, 14_000), scannedEnd(1, 16_000)));

    assertThat(probe.mediaEnd()).isEqualTo(Duration.ofSeconds(16));
  }

  @Test
  @DisplayName(
      "Should end the media at the video's end when the video outlasts the session's audio")
  void shouldEndTheMediaAtTheVideosEndWhenTheVideoOutlastsTheSessionsAudio() {
    var probe =
        probeLasting(Duration.ofSeconds(20), video(), audio(1))
            .withLearnedEndTimes(List.of(scannedEnd(0, 14_167), scannedEnd(1, 14_101)));

    assertThat(probe.mediaEnd()).isEqualTo(Duration.ofMillis(14_167));
  }

  @Test
  @DisplayName("Should end the media at the video's end when the file has no audio stream")
  void shouldEndTheMediaAtTheVideosEndWhenTheFileHasNoAudioStream() {
    var probe =
        probeLasting(
                Duration.ofSeconds(20),
                video(),
                subtitle("subrip", "eng")
                    .index(1)
                    .endTime(Optional.of(Duration.ofSeconds(19)))
                    .build())
            .withLearnedEndTimes(List.of(scannedEnd(0, 14_167)));

    assertThat(probe.mediaEnd()).isEqualTo(Duration.ofMillis(14_167));
  }

  // The session delivers its own audio track only. A commentary track that runs on would otherwise
  // make every copy advertise time that it holds no media for.
  @Test
  @DisplayName(
      "Should end the media at the session's own streams when another audio track ends later")
  void shouldEndTheMediaAtTheSessionsOwnStreamsWhenAnotherAudioTrackEndsLater() {
    var probe =
        probeLasting(Duration.ofSeconds(30), video(), audio(1), audio(2))
            .withLearnedEndTimes(
                List.of(scannedEnd(0, 14_000), scannedEnd(1, 16_000), scannedEnd(2, 25_000)));

    assertThat(probe.mediaEnd()).isEqualTo(Duration.ofSeconds(16));
    assertThat(probe.withSessionAudioTrackAt(1).mediaEnd()).isEqualTo(Duration.ofSeconds(25));
  }

  // Direct play sends the whole file, and a player that can select an audio track inside it
  // switches tracks without telling the server (ADR 0045).
  @Test
  @DisplayName(
      "Should end a direct play at the latest scanned end of the video and every audio stream when"
          + " another audio track ends later")
  void shouldEndADirectPlayAtTheLatestScannedEndWhenAnotherAudioTrackEndsLater() {
    var probe =
        probeLasting(Duration.ofSeconds(30), video(), audio(1), audio(2))
            .withLearnedEndTimes(
                List.of(scannedEnd(0, 14_000), scannedEnd(1, 16_000), scannedEnd(2, 25_000)));

    assertThat(probe.directPlayMediaEnd()).isEqualTo(Duration.ofSeconds(25));
  }

  @Test
  @DisplayName(
      "Should end a direct play at the container's duration when no scan read the end of one of the"
          + " file's audio streams")
  void shouldEndADirectPlayAtTheContainersDurationWhenNoScanReadTheEndOfOneOfTheAudioStreams() {
    var probe =
        probeLasting(Duration.ofSeconds(30), video(), audio(1), audio(2))
            .withLearnedEndTimes(List.of(scannedEnd(0, 14_000), scannedEnd(1, 16_000)));

    assertThat(probe.directPlayMediaEnd()).isEqualTo(Duration.ofSeconds(30));
  }

  @Test
  @DisplayName("Should end a direct play at the media end when the file holds one audio stream")
  void shouldEndADirectPlayAtTheMediaEndWhenTheFileHoldsOneAudioStream() {
    var probe =
        probeLasting(Duration.ofSeconds(30), video(), audio(1))
            .withLearnedEndTimes(List.of(scannedEnd(0, 14_167), scannedEnd(1, 14_250)));

    assertThat(probe.directPlayMediaEnd()).isEqualTo(Duration.ofMillis(14_250));
  }

  // Only the container header states where each stream ends here, and a stream's header is no
  // better evidence than the container's.
  @Test
  @DisplayName(
      "Should end a direct play at the container's duration when no scan read any stream's end")
  void shouldEndADirectPlayAtTheContainersDurationWhenNoScanReadAnyStreamsEnd() {
    var probe =
        probeLasting(
            Duration.ofSeconds(24),
            videoStatedToEndAt(4_000),
            audioStatedToEndAt(1, 4_000),
            audioStatedToEndAt(2, 20_000));

    assertThat(probe.directPlayMediaEnd()).isEqualTo(Duration.ofSeconds(24));
  }

  @Test
  @DisplayName(
      "Should end the media at the container's duration when the server learned no end of the"
          + " session's audio")
  void shouldEndTheMediaAtTheContainersDurationWhenTheServerLearnedNoEndOfTheSessionsAudio() {
    var probe =
        probeLasting(Duration.ofSeconds(20), video(), audio(1))
            .withLearnedEndTimes(List.of(scannedEnd(0, 14_000)));

    assertThat(probe.mediaEnd()).isEqualTo(Duration.ofSeconds(20));
  }

  @Test
  @DisplayName(
      "Should end the media at the container's duration when the server learned no end of the"
          + " video")
  void shouldEndTheMediaAtTheContainersDurationWhenTheServerLearnedNoEndOfTheVideo() {
    var probe =
        probeLasting(Duration.ofSeconds(20), video(), audio(1))
            .withLearnedEndTimes(List.of(scannedEnd(1, 16_000)));

    assertThat(probe.mediaEnd()).isEqualTo(Duration.ofSeconds(20));
  }

  // A header's stream end is no better evidence than the header's duration. Only an end that the
  // server read from the stream's packets moves the media's end, so a stale stream header never
  // cuts a healthy file short.
  @Test
  @DisplayName(
      "Should end the media at the container's duration when only the container header states"
          + " where each stream ends")
  void
      shouldEndTheMediaAtTheContainersDurationWhenOnlyTheContainerHeaderStatesWhereEachStreamEnds() {
    var probe =
        probeLasting(
            Duration.ofSeconds(24), videoStatedToEndAt(4_000), audioStatedToEndAt(1, 4_000));

    assertThat(probe.mediaEnd()).isEqualTo(Duration.ofSeconds(24));
    assertThat(probe.videoEndTime()).contains(Duration.ofSeconds(4));
  }

  // A job attempt's FFmpeg can stop at a read error and still exit with status 0, so the end that
  // the attempt reports can lie before the real end: 12.291 s and 12.251 s of 20 s here. Such an
  // end fills a stream end that the header does not state, and never moves the media's end.
  @Test
  @DisplayName(
      "Should end the media at the container's duration when only a job attempt learned where each"
          + " stream ends")
  void shouldEndTheMediaAtTheContainersDurationWhenOnlyAJobAttemptLearnedWhereEachStreamEnds() {
    var probe =
        probeLasting(Duration.ofSeconds(20), video(), audio(1))
            .withLearnedEndTimes(
                List.of(
                    attemptLearnedEnd(0, Duration.ofMillis(12_291)),
                    attemptLearnedEnd(1, Duration.ofMillis(12_251))));

    assertThat(probe.mediaEnd()).isEqualTo(Duration.ofSeconds(20));
    assertThat(probe.videoEndTime()).contains(Duration.ofMillis(12_291));
  }

  // A job attempt learns an end only for a stream whose header states none. A later probe of the
  // same file can state an end that the earlier probe did not. After a read error, the end that
  // the attempt learned can lie before the end that the header states.
  @Test
  @DisplayName(
      "Should keep the stream end that the container header states when a job attempt learned an"
          + " earlier end")
  void shouldKeepTheStreamEndThatTheContainerHeaderStatesWhenAJobAttemptLearnedAnEarlierEnd() {
    var probe =
        probeLasting(Duration.ofSeconds(30), video(), audioStatedToEndAt(1, 30_000))
            .withLearnedEndTimes(List.of(attemptLearnedEnd(1, Duration.ofSeconds(14))));

    assertThat(probe.audioStreams())
        .singleElement()
        .extracting(StreamInfo::endTime)
        .isEqualTo(Optional.of(Duration.ofSeconds(30)));
  }

  // Packet times are not sample times: a Matroska AC-3 scan read 5.009 s where the last sample ends
  // at 5.01356 s and the container states 5.014 s, so a container ending less than 1 s after the
  // scanned end is not cut short.
  @ParameterizedTest
  @CsvSource({"5014, 5009, 5014", "6008, 5009, 6008", "6009, 5009, 5009", "30000, 5009, 5009"})
  @DisplayName(
      "Should end the media at the container's duration unless the container runs at least 1 s"
          + " past the scanned end")
  void shouldEndTheMediaAtTheContainersDurationUnlessItRunsAtLeastOneSecondPastTheScannedEnd(
      long containerMillis, long scannedAudioEndMillis, long expectedMillis) {
    var probe =
        probeLasting(Duration.ofMillis(containerMillis), video(), audio(1))
            .withLearnedEndTimes(
                List.of(scannedEnd(0, 4_000), scannedEnd(1, scannedAudioEndMillis)));

    assertThat(probe.mediaEnd()).isEqualTo(Duration.ofMillis(expectedMillis));
  }

  // A file that was written to a pipe states no duration, so its header reads as zero.
  @ParameterizedTest
  @CsvSource({"0, 5009", "5000, 5009"})
  @DisplayName("Should end the media at the scanned end when it lies past the container's duration")
  void shouldEndTheMediaAtTheScannedEndWhenItLiesPastTheContainersDuration(
      long containerMillis, long scannedAudioEndMillis) {
    var probe =
        probeLasting(Duration.ofMillis(containerMillis), video(), audio(1))
            .withLearnedEndTimes(
                List.of(scannedEnd(0, 4_000), scannedEnd(1, scannedAudioEndMillis)));

    assertThat(probe.mediaEnd()).isEqualTo(Duration.ofMillis(scannedAudioEndMillis));
  }

  // The segment list counts in whole milliseconds. Counted down, an audio stream that ends at
  // 5.035041667 s would be advertised to 5.035 s, before its last sample ends.
  @Test
  @DisplayName(
      "Should count a scanned end up to the next whole millisecond when it falls between two")
  void shouldCountAScannedEndUpToTheNextWholeMillisecondWhenItFallsBetweenTwo() {
    var probe =
        probeLasting(Duration.ofSeconds(30), video(), audio(1))
            .withLearnedEndTimes(
                List.of(
                    scannedEnd(0, Duration.ofSeconds(4)),
                    scannedEnd(1, Duration.ofSeconds(5, 35_041_667))));

    assertThat(probe.mediaEnd()).isEqualTo(Duration.ofMillis(5_036));
  }

  // A header states its duration in microseconds or finer. Counted down to the segment list's
  // whole milliseconds, a healthy file of 5.035042 s would be advertised to 5.035 s, before its
  // last sample ends.
  @Test
  @DisplayName(
      "Should count the container's duration up to the next whole millisecond when no scan read"
          + " the stream ends")
  void shouldCountTheContainersDurationUpToTheNextWholeMillisecondWhenNoScanReadTheStreamEnds() {
    var probe = probeLasting(Duration.ofNanos(5_035_042_000L), video(), audio(1));

    assertThat(probe.mediaEnd()).isEqualTo(Duration.ofMillis(5_036));
  }

  @Test
  @DisplayName(
      "Should count the container's duration up to the next whole millisecond when it stands"
          + " against a scanned end")
  void shouldCountTheContainersDurationUpToTheNextWholeMillisecondWhenItStandsAgainstAScannedEnd() {
    var probe =
        probeLasting(Duration.ofNanos(5_035_042_000L), video(), audio(1))
            .withLearnedEndTimes(
                List.of(
                    scannedEnd(0, Duration.ofSeconds(4)), scannedEnd(1, Duration.ofMillis(5_035))));

    assertThat(probe.mediaEnd()).isEqualTo(Duration.ofMillis(5_036));
  }

  // The header of a file cut near 14 s states 30 s for each stream. A keyframe packet scan read
  // where each stream's packets end.
  @Test
  @DisplayName(
      "Should end the media at the learned ends when the container header overstates each stream's"
          + " end")
  void shouldEndTheMediaAtTheLearnedEndsWhenTheContainerHeaderOverstatesEachStreamsEnd() {
    var stated =
        probeLasting(
            Duration.ofSeconds(30), videoStatedToEndAt(30_000), audioStatedToEndAt(1, 30_000));

    var learned = stated.withLearnedEndTimes(List.of(scannedEnd(0, 14_167), scannedEnd(1, 14_250)));

    assertThat(stated.mediaEnd()).isEqualTo(Duration.ofSeconds(30));
    assertThat(learned.mediaEnd()).isEqualTo(Duration.ofMillis(14_250));
    assertThat(learned.videoEndTime()).contains(Duration.ofMillis(14_167));
  }

  // The margin is one 6 s segment (ADR 0094). A stream ends early only when the media end and
  // another stream's end both lie past it, so an overstated container duration alone never does.
  @ParameterizedTest(name = "{0}")
  @MethodSource("videoEnds")
  @DisplayName(
      "Should find that the video ends early only when the media and another stream end at least"
          + " one margin after it")
  void shouldFindThatTheVideoEndsEarlyOnlyWhenTheMediaAndAnotherStreamEndAtLeastOneMarginAfterIt(
      MediaProbe probe, boolean endsEarly) {
    assertThat(probe.videoEndsEarly(ONE_SEGMENT)).isEqualTo(endsEarly);
  }

  static Stream<Arguments> videoEnds() {
    return Stream.of(
        Arguments.of(
            Named.of(
                "a scan read that the session's audio ends one margin after the video",
                probeLasting(Duration.ofSeconds(16), video(), audio(1))
                    .withLearnedEndTimes(List.of(scannedEnd(0, 10_000), scannedEnd(1, 16_000)))),
            true),
        Arguments.of(
            Named.of(
                "a scan read that the session's audio ends just under one margin after the video",
                probeLasting(Duration.ofMillis(15_999), video(), audio(1))
                    .withLearnedEndTimes(List.of(scannedEnd(0, 10_000), scannedEnd(1, 15_999)))),
            false),
        Arguments.of(
            Named.of(
                "a scan read that a track listed after the session's ends one margin after the"
                    + " video",
                probeLasting(Duration.ofSeconds(16), video(), audio(1), audio(2))
                    .withLearnedEndTimes(
                        List.of(
                            scannedEnd(0, 10_000), scannedEnd(1, 10_000), scannedEnd(2, 16_000)))),
            false),
        Arguments.of(
            Named.of(
                "a scan read that a track listed before the session's ends one margin after the"
                    + " video",
                probeLasting(Duration.ofSeconds(16), video(), audio(1), audio(2))
                    .withLearnedEndTimes(
                        List.of(
                            scannedEnd(0, 10_000), scannedEnd(1, 16_000), scannedEnd(2, 10_000)))
                    .withSessionAudioTrackAt(1)),
            false),
        Arguments.of(
            Named.of(
                "the session plays the second of two tracks, which a scan read to end one margin"
                    + " after the video",
                probeLasting(Duration.ofSeconds(16), video(), audio(1), audio(2))
                    .withLearnedEndTimes(
                        List.of(
                            scannedEnd(0, 10_000), scannedEnd(1, 10_000), scannedEnd(2, 16_000)))
                    .withSessionAudioTrackAt(1)),
            true),
        // The container's 16.2 s stands as the media end, because it runs less than 1 s past the
        // later scanned end of the two delivered streams. The other track ends at 16.1 s.
        Arguments.of(
            Named.of(
                "a scan read the ends of both delivered streams, and a track that the session"
                    + " does not play ends one margin after the video",
                probeLasting(Duration.ofMillis(16_200), video(), audio(1), audio(2))
                    .withLearnedEndTimes(
                        List.of(
                            scannedEnd(0, 10_000), scannedEnd(1, 15_500), scannedEnd(2, 16_100)))),
            false),
        Arguments.of(
            Named.of(
                "a file without audio whose second video stream ends one margin after the video,"
                    + " which a scan read",
                probeLasting(Duration.ofSeconds(16), video(), secondVideoStatedToEndAt(16_000))
                    .withLearnedEndTimes(List.of(scannedEnd(0, 10_000)))),
            false),
        Arguments.of(
            Named.of(
                "only the header states the ends, and a track that the session does not play ends"
                    + " one margin after the video",
                probeLasting(
                    Duration.ofSeconds(16),
                    videoStatedToEndAt(10_000),
                    audioStatedToEndAt(1, 10_000),
                    audioStatedToEndAt(2, 16_000))),
            true),
        Arguments.of(
            Named.of(
                "only the header states the ends, and the container runs one margin past every"
                    + " stream",
                probeLasting(
                    Duration.ofSeconds(16),
                    videoStatedToEndAt(10_000),
                    audioStatedToEndAt(1, 10_000))),
            false),
        Arguments.of(
            Named.of(
                "only the header states the end of the video, which a file without audio holds,"
                    + " and the container runs one margin past it",
                probeLasting(Duration.ofSeconds(16), videoStatedToEndAt(10_000))),
            false),
        Arguments.of(
            Named.of(
                "no scan read the session audio's end, and another track ends one margin after"
                    + " the video",
                probeLasting(Duration.ofSeconds(16), video(), audio(1), audio(2))
                    .withLearnedEndTimes(List.of(scannedEnd(0, 10_000), scannedEnd(2, 16_000)))),
            true),
        Arguments.of(
            Named.of(
                "the video has no stated end",
                probeLasting(Duration.ofSeconds(16), video(), audioStatedToEndAt(1, 16_000))),
            false));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sessionAudioEnds")
  @DisplayName(
      "Should find that the session's audio ends early only when the media and another stream end"
          + " at least one margin after it")
  void
      shouldFindThatTheSessionsAudioEndsEarlyOnlyWhenTheMediaAndAnotherStreamEndAtLeastOneMarginAfterIt(
          MediaProbe probe, boolean endsEarly) {
    assertThat(probe.sessionAudioEndsEarly(ONE_SEGMENT)).isEqualTo(endsEarly);
  }

  @Test
  @DisplayName(
      "Should refuse to find whether an audio track ends early when the track or the margin is"
          + " missing")
  void shouldRefuseToFindWhetherAnAudioTrackEndsEarlyWhenTheTrackOrTheMarginIsMissing() {
    var track = audio(1);
    var probe = probeLasting(Duration.ofSeconds(16), video(), track);

    assertThatNullPointerException()
        .isThrownBy(() -> probe.audioTrackEndsEarly(null, ONE_SEGMENT))
        .withMessageContaining("track");
    assertThatNullPointerException()
        .isThrownBy(() -> probe.audioTrackEndsEarly(track, null))
        .withMessageContaining("margin");
  }

  @Test
  @DisplayName(
      "Should refuse to find whether the session's audio stream ends early when no streams ending"
          + " early are given")
  void shouldRefuseToFindWhetherTheSessionsAudioStreamEndsEarlyWhenNoStreamsEndingEarlyAreGiven() {
    var probe = probeLasting(Duration.ofSeconds(16), video(), audio(1));

    assertThatNullPointerException()
        .isThrownBy(() -> probe.sessionAudioStreamEndsEarly(null))
        .withMessageContaining("streamsEndingEarly");
  }

  static Stream<Arguments> sessionAudioEnds() {
    return Stream.of(
        Arguments.of(
            Named.of(
                "a scan read that the video ends one margin after the session's audio",
                probeLasting(Duration.ofSeconds(16), video(), audio(1))
                    .withLearnedEndTimes(List.of(scannedEnd(0, 16_000), scannedEnd(1, 10_000)))),
            true),
        Arguments.of(
            Named.of(
                "a scan read that another track ends one margin after the session's audio",
                probeLasting(Duration.ofSeconds(16), video(), audio(1), audio(2))
                    .withLearnedEndTimes(
                        List.of(
                            scannedEnd(0, 10_000), scannedEnd(1, 10_000), scannedEnd(2, 16_000)))),
            false),
        Arguments.of(
            Named.of(
                "a scan read the ends of both delivered streams, and a track that the session"
                    + " does not play ends one margin after the session's audio",
                probeLasting(Duration.ofMillis(16_200), video(), audio(1), audio(2))
                    .withLearnedEndTimes(
                        List.of(
                            scannedEnd(0, 15_500), scannedEnd(1, 10_000), scannedEnd(2, 16_100)))),
            false),
        Arguments.of(
            Named.of(
                "the session plays the second of two tracks, which a scan read to end one margin"
                    + " before the video",
                probeLasting(Duration.ofSeconds(16), video(), audio(1), audio(2))
                    .withLearnedEndTimes(
                        List.of(
                            scannedEnd(0, 16_000), scannedEnd(1, 16_000), scannedEnd(2, 10_000)))
                    .withSessionAudioTrackAt(1)),
            true),
        Arguments.of(
            Named.of(
                "only the header states the ends, and a track that the session does not play ends"
                    + " one margin after the session's audio",
                probeLasting(
                    Duration.ofSeconds(16),
                    videoStatedToEndAt(10_000),
                    audioStatedToEndAt(1, 10_000),
                    audioStatedToEndAt(2, 16_000))),
            true),
        Arguments.of(
            Named.of(
                "only the header states the ends, and the container runs one margin past every"
                    + " stream",
                probeLasting(
                    Duration.ofSeconds(16),
                    videoStatedToEndAt(10_000),
                    audioStatedToEndAt(1, 10_000))),
            false),
        Arguments.of(
            Named.of(
                "only the header states the session audio's end, beside video whose end it does"
                    + " not state, and the container runs one margin past it",
                probeLasting(Duration.ofSeconds(16), video(), audioStatedToEndAt(1, 10_000))),
            false),
        Arguments.of(
            Named.of(
                "the session's audio has no stated end",
                probeLasting(Duration.ofSeconds(16), videoStatedToEndAt(16_000), audio(1))),
            false));
  }

  private static LearnedStreamEnd scannedEnd(int streamIndex, long endMillis) {
    return scannedEnd(streamIndex, Duration.ofMillis(endMillis));
  }

  private static LearnedStreamEnd scannedEnd(int streamIndex, Duration end) {
    return attemptLearnedEnd(streamIndex, end).toBuilder().fromPacketScan(true).build();
  }

  private static LearnedStreamEnd attemptLearnedEnd(int streamIndex, Duration end) {
    return LearnedStreamEnd.builder()
        .mediaFileId(UUID.randomUUID())
        .snapshot(new SourceFileSnapshot(1, Instant.EPOCH))
        .streamIndex(streamIndex)
        .endTime(end)
        .build();
  }

  // The default probe's chosen video stream is stream 0.
  private static StreamInfo video() {
    return StreamInfo.builder().index(0).codecType("video").build();
  }

  private static StreamInfo audio(int index) {
    return audioStreamBuilder("aac").index(index).build();
  }

  private static StreamInfo videoStatedToEndAt(long endMillis) {
    return video().toBuilder().endTime(Optional.of(Duration.ofMillis(endMillis))).build();
  }

  // A second video stream, such as another angle, which the session does not deliver.
  private static StreamInfo secondVideoStatedToEndAt(long endMillis) {
    return StreamInfo.builder()
        .index(1)
        .codecType("video")
        .endTime(Optional.of(Duration.ofMillis(endMillis)))
        .build();
  }

  private static StreamInfo audioStatedToEndAt(int index, long endMillis) {
    return audio(index).toBuilder().endTime(Optional.of(Duration.ofMillis(endMillis))).build();
  }

  private static MediaProbe probeLasting(Duration containerDuration, StreamInfo... streams) {
    return StreamSessionFixture.defaultProbeBuilder()
        .duration(containerDuration)
        .streams(List.of(streams))
        .build();
  }

  private static MediaProbe probe(StreamInfo... streams) {
    return StreamSessionFixture.defaultProbeBuilder().streams(List.of(streams)).build();
  }

  private static MediaProbe probeIn(
      String demuxer, Optional<String> majorBrand, StreamInfo... streams) {
    return StreamSessionFixture.defaultProbeBuilder()
        .containerFormat(Optional.of(demuxer))
        .majorBrand(majorBrand)
        .streams(List.of(streams))
        .build();
  }

  private static StreamInfo audio(String language) {
    return audioIn(language).build();
  }

  private static StreamInfo.StreamInfoBuilder audioIn(String language) {
    return audioStreamBuilder("aac").language(Optional.of(language));
  }

  private static StreamInfo.StreamInfoBuilder subtitle(String codec, String language) {
    return StreamInfo.builder()
        .codecType("subtitle")
        .codec(Optional.of(codec))
        .language(Optional.of(language));
  }
}
