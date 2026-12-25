package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferenceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SEVEN_ONE;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SURROUND;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.sessionWith;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.upTo;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.EVERY_BURN_IN_FORMAT;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.declaringALayerThatDraws;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.directPlayDeclarationBuilder;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.directPlayableFileWith;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.fileWith;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.libx264;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.subtitleTrack;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.language.LanguagePreference;
import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.BurnedInSubtitle;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.PlannedVideoOutput;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.SubtitleLayerFormat;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackDecision;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SessionRequest;
import com.streamarr.server.services.streaming.subtitle.PreferredSubtitleTrack;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * ADR 0097: unless the subtitle mode is OFF, a stream session that plays no subtitle track burns in
 * the forced image track in its audio's language, as a client shows a forced text track.
 */
@Tag("UnitTest")
@DisplayName("Forced Image Subtitle Tests")
class ForcedImageSubtitleTest {

  private static final Duration VIEWER_POSITION = Duration.ofSeconds(90);
  private static final String FRENCH_TRUE_HD = "French · TrueHD 7.1";
  private static final Duration END_AFTER_THE_VIEWER = Duration.ofSeconds(120);
  private static final Duration FRENCH_END = Duration.ofSeconds(105);
  private static final Duration END_OF_THE_LAST_FRENCH_SEGMENT = Duration.ofSeconds(108);
  private static final int FRENCH_STREAM_INDEX = 2;
  private static final BurnedInSubtitle PGS_AT_INDEX_2 =
      new BurnedInSubtitle(2, ImageSubtitleFormat.PGS);
  private static final BurnedInSubtitle PGS_AT_INDEX_3 =
      new BurnedInSubtitle(3, ImageSubtitleFormat.PGS);
  private static final BurnedInSubtitle PGS_AT_INDEX_4 =
      new BurnedInSubtitle(4, ImageSubtitleFormat.PGS);
  private static final BurnedInSubtitle PGS_AT_INDEX_5 =
      new BurnedInSubtitle(5, ImageSubtitleFormat.PGS);
  private static final int ENGLISH_AUDIO = 0;
  private static final int FRENCH_AUDIO = 1;
  private static final int GERMAN_AUDIO = 2;
  private static final AudioTrackSwitchRejection REFUSED_FOR_NO_ELIGIBLE_VIDEO_FORMAT =
      new AudioTrackSwitchRejection.StreamSessionRefused(
          new CreateStreamSessionRejection.NoEligibleVideoFormat());

  private StreamSessionSubtitles stored = StreamSessionSubtitles.none();
  private LanguagePreference preference = noLanguagePreferenceBuilder().build();
  private Runnable whileTheNextStreamSessionStarts = () -> {};
  private final AudioSessionRig rig =
      new AudioSessionRig(this::preferenceReadAsAStreamSessionStarts, (_, _) -> stored);
  private final AuthenticatedIdentity viewer =
      identityFor(defaultPlaybackAuthorityBuilder().build());
  private final PlaybackSessionService playback =
      PlaybackSessionService.builder()
          .eventPublisher(new CapturingEventPublisher())
          .streamingService(rig.streamingService())
          .authorityGate(new FakePlaybackAuthorityGate())
          .executor(Runnable::run)
          .maximumFormatAttempts(2)
          .clock(new MutableClock())
          .build();
  private final SubtitleTrackSwitcher switcher =
      new SubtitleTrackSwitcher(
          playback, new ReplacementSubtitleTracks((_, _) -> stored, rig.mediaFiles()));

  @BeforeEach
  void setUp() {
    rig.transcodeExecutor()
        .setTargetEncoders(ExecutionTargetId.LOCAL, List.of(libx264(EVERY_BURN_IN_FORMAT)));
  }

  @ParameterizedTest
  @EnumSource(
      value = SubtitlePreferenceMode.class,
      names = {"FORCED", "ALWAYS"})
  @DisplayName(
      "Should burn in the forced image track in the audio's language when no subtitle track starts"
          + " and the subtitle mode shows forced tracks")
  void shouldBurnInTheForcedImageTrackInTheAudiosLanguageWhenNoSubtitleTrackStarts(
      SubtitlePreferenceMode mode) {
    preference = noLanguagePreferenceBuilder().subtitleMode(mode).build();

    var started = start(fileWith(forced("hdmv_pgs_subtitle", "eng")));

    var session = readySession(started);
    assertThat(session.getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.Encode.class);
    assertThat(session.getTranscodeDecision().burnedInSubtitle()).contains(PGS_AT_INDEX_2);
    assertThat(started.formatAttemptCount()).isEqualTo(1);
  }

  // A client marks this position in its subtitle menu, and switchPlaybackSubtitleTrack takes it.
  @Test
  @DisplayName(
      "Should give the burned-in track's position among the file's subtitle tracks when the forced"
          + " rule chose it")
  void shouldGiveTheBurnedInTracksPositionAmongTheFilesSubtitleTracksWhenTheForcedRuleChoseIt() {
    var started =
        start(
            fileWith(
                subtitleTrack("subrip"),
                subtitleTrack("hdmv_pgs_subtitle"),
                forced("hdmv_pgs_subtitle", "eng")));

    var session = readySession(started);
    assertThat(session.facts().burnedInSubtitle())
        .contains(new BurnedInSubtitle(4, ImageSubtitleFormat.PGS));
    assertThat(session.getBurnedInSubtitleTrackPosition()).hasValue(2);
  }

  @Test
  @DisplayName("Should give no burned-in track position when no forced image track applies")
  void shouldGiveNoBurnedInTrackPositionWhenNoForcedImageTrackApplies() {
    var started = start(fileWith(subtitleTrack("subrip"), subtitleTrack("hdmv_pgs_subtitle")));

    assertThat(readySession(started).getBurnedInSubtitleTrackPosition()).isEmpty();
  }

  @Test
  @DisplayName("Should burn in nothing when the subtitle mode is OFF")
  void shouldBurnInNothingWhenTheSubtitleModeIsOff() {
    preferOnlyTheModeOff();

    var started = start(fileWith(forced("hdmv_pgs_subtitle", "eng")));

    assertCopiesWithoutABurnedInTrack(readySession(started));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("tracksThatAreNoForcedImageTrackInTheAudiosLanguage")
  @DisplayName(
      "Should burn in nothing when no forced image track is in the audio's language while no"
          + " subtitle track starts")
  void shouldBurnInNothingWhenNoForcedImageTrackIsInTheAudiosLanguage(
      String name, StreamInfo.StreamInfoBuilder track) {
    var started = start(fileWith(track));

    assertCopiesWithoutABurnedInTrack(readySession(started));
  }

  private static Stream<Arguments> tracksThatAreNoForcedImageTrackInTheAudiosLanguage() {
    return Stream.of(
        Arguments.of("a forced image track in another language", forced("dvd_subtitle", "fra")),
        Arguments.of("an image track that is not forced", subtitleTrack("hdmv_pgs_subtitle")),
        Arguments.of("a forced text track", forced("subrip", "eng")));
  }

  // The English track is the file's default, and the Profile prefers French.
  @Test
  @DisplayName(
      "Should burn in the forced track of the preferred audio language when the file holds"
          + " forced tracks in two languages")
  void shouldBurnInTheForcedTrackOfThePreferredAudioLanguageWhenTheFileHoldsTwoLanguages() {
    preference = noLanguagePreferenceBuilder().audioLanguages(List.of(Language.FR)).build();

    var started =
        start(
            englishAndFrenchWith(
                forced("hdmv_pgs_subtitle", "eng"), forced("dvd_subtitle", "fre")));

    assertThat(readySession(started).getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(4, ImageSubtitleFormat.VOBSUB));
  }

  // A text rendition beside the burned-in track would show two subtitles at once.
  @Test
  @DisplayName("Should burn in nothing when the Profile's languages start a full text track")
  void shouldBurnInNothingWhenTheProfilesLanguagesStartAFullTextTrack() {
    preferEnglishSubtitles();
    var english = storeEnglishTextTrackAt(0);

    var started = start(fileWith(subtitleTrack("subrip"), forced("hdmv_pgs_subtitle", "eng")));

    assertCopiesWithoutABurnedInTrack(readySession(started));
    assertThat(readySession(started).getStartingSubtitleRendition()).contains(english);
  }

  // The client shows the forced text track as a rendition (streamarr/streamarr-web#258).
  @Test
  @DisplayName(
      "Should burn in nothing when the file also holds a forced text track in the audio's"
          + " language")
  void shouldBurnInNothingWhenTheFileAlsoHoldsAForcedTextTrackInTheAudiosLanguage() {
    var started = start(fileWith(forced("subrip", "eng"), forced("hdmv_pgs_subtitle", "eng")));

    assertCopiesWithoutABurnedInTrack(readySession(started));
  }

  @Test
  @DisplayName("Should play the file over HLS when a forced image track applies")
  void shouldPlayTheFileOverHlsWhenAForcedImageTrackApplies() {
    var started = start(directPlayableFileWith(forced("hdmv_pgs_subtitle", "eng")));

    var session = readySession(started);
    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(session.getTranscodeDecision().burnedInSubtitle()).contains(PGS_AT_INDEX_2);
  }

  @Test
  @DisplayName("Should direct-play the file when the subtitle mode is OFF")
  void shouldDirectPlayTheFileWhenTheSubtitleModeIsOff() {
    preferOnlyTheModeOff();

    var started = start(directPlayableFileWith(forced("hdmv_pgs_subtitle", "eng")));

    assertThat(readySession(started).getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
  }

  // ADR 0097: the client selects a forced track that its subtitle layer draws by itself.
  @Test
  @DisplayName(
      "Should copy the video with nothing burned in when the subtitle layer draws the forced PGS"
          + " track")
  void shouldCopyTheVideoWithNothingBurnedInWhenTheSubtitleLayerDrawsTheForcedPgsTrack() {
    var started =
        start(
            fileWith(forced("hdmv_pgs_subtitle", "eng"))
                .declaration(declaringALayerThatDraws(SubtitleLayerFormat.PGS)));

    assertCopiesWithoutABurnedInTrack(readySession(started));
  }

  @Test
  @DisplayName("Should burn in the forced VobSub track when the subtitle layer draws PGS")
  void shouldBurnInTheForcedVobSubTrackWhenTheSubtitleLayerDrawsPgs() {
    var started =
        start(
            fileWith(forced("dvd_subtitle", "eng"))
                .declaration(declaringALayerThatDraws(SubtitleLayerFormat.PGS)));

    assertThat(readySession(started).getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(2, ImageSubtitleFormat.VOBSUB));
  }

  @Test
  @DisplayName("Should direct-play the file when the subtitle layer draws its forced PGS track")
  void shouldDirectPlayTheFileWhenTheSubtitleLayerDrawsItsForcedPgsTrack() {
    var started =
        start(
            directPlayableFileWith(forced("hdmv_pgs_subtitle", "eng"))
                .declaration(
                    directPlayDeclarationBuilder()
                        .subtitleLayerFormats(List.of(SubtitleLayerFormat.PGS))
                        .build()));

    assertThat(readySession(started).getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
  }

  @Test
  @DisplayName("Should keep direct play when the viewer turns subtitles off and the mode stays OFF")
  void shouldKeepDirectPlayWhenTheViewerTurnsSubtitlesOffAndTheModeStaysOff() {
    preferOnlyTheModeOff();
    var directPlay = start(directPlayableFileWith(forced("hdmv_pgs_subtitle", "eng")));

    var off = accepted(switcher.switchSubtitleTrack(turningOff(directPlay)));

    assertThat(off.currentFormatAttempt()).isEqualTo(directPlay.currentFormatAttempt());
  }

  @Test
  @DisplayName(
      "Should keep the stream session when the viewer turns subtitles off while the forced track"
          + " is burned in")
  void shouldKeepTheStreamSessionWhenTheViewerTurnsSubtitlesOffWhileTheForcedTrackIsBurnedIn() {
    var forcedTrack = start(fileWith(forced("hdmv_pgs_subtitle", "eng")));
    var startedJobs = rig.transcodeExecutor().getStartedRequests().size();

    var off = accepted(switcher.switchSubtitleTrack(turningOff(forcedTrack)));

    assertThat(off.currentFormatAttempt()).isEqualTo(forcedTrack.currentFormatAttempt());
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(startedJobs);
  }

  // ADR 0096: turning subtitles off stores FORCED, or OFF when the levels wider than the title
  // give OFF, whatever mode the title had.
  @ParameterizedTest(name = "the mode {0} after subtitles are off")
  @MethodSource("whatTurningSubtitlesOffBurnsIn")
  @DisplayName(
      "Should burn in what the mode after subtitles are off shows when the viewer turns off an"
          + " image track that they chose")
  void shouldBurnInWhatTheModeAfterSubtitlesAreOffShowsWhenTheViewerTurnsOffTheirImageTrack(
      SubtitlePreferenceMode afterOff, Optional<BurnedInSubtitle> burnedIn) {
    preference =
        noLanguagePreferenceBuilder()
            .subtitleMode(SubtitlePreferenceMode.ALWAYS)
            .subtitleModeAfterOff(afterOff)
            .build();
    var forcedTrack = start(fileWith(forced("hdmv_pgs_subtitle", "eng"), vobSub()));
    var chosen = accepted(switcher.switchSubtitleTrack(switchingTo(forcedTrack, 1)));

    var off = accepted(switcher.switchSubtitleTrack(turningOff(chosen)));

    var replacement = readySession(off);
    assertThat(readySession(chosen).getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(3, ImageSubtitleFormat.VOBSUB));
    assertThat(replacement.getStreamSessionId())
        .isNotEqualTo(readySession(chosen).getStreamSessionId());
    assertThat(replacement.getTranscodeDecision().burnedInSubtitle()).isEqualTo(burnedIn);
    assertThat(replacement.getStartPosition()).contains(VIEWER_POSITION);
    assertThat(off.formatAttemptCount()).isEqualTo(1);
  }

  private static Stream<Arguments> whatTurningSubtitlesOffBurnsIn() {
    return Stream.of(
        Arguments.of(SubtitlePreferenceMode.FORCED, Optional.of(PGS_AT_INDEX_2)),
        Arguments.of(SubtitlePreferenceMode.OFF, Optional.empty()));
  }

  @Test
  @DisplayName(
      "Should burn in the forced track when the viewer turns off a text track and the mode after"
          + " subtitles are off is FORCED")
  void shouldBurnInTheForcedTrackWhenTheViewerTurnsOffATextTrackAndTheModeAfterOffIsForced() {
    preferEnglishSubtitles();
    storeEnglishTextTrackAt(0);
    var text = start(fileWith(subtitleTrack("subrip"), forced("hdmv_pgs_subtitle", "eng")));

    var off = accepted(switcher.switchSubtitleTrack(turningOff(text)));

    var replacement = readySession(off);
    assertCopiesWithoutABurnedInTrack(readySession(text));
    assertThat(replacement.getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(3, ImageSubtitleFormat.PGS));
    assertThat(replacement.getStartingSubtitleRendition()).isEmpty();
    assertThat(replacement.getStartPosition()).contains(VIEWER_POSITION);
  }

  @Test
  @DisplayName(
      "Should burn in nothing when the viewer turns off their image track while the file holds a"
          + " forced text track in the audio's language")
  void shouldBurnInNothingWhenTheViewerTurnsOffTheirImageTrackBesideAForcedTextTrack() {
    var copy =
        start(fileWith(forced("subrip", "eng"), forced("hdmv_pgs_subtitle", "eng"), vobSub()));
    var chosen = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 2)));

    var off = accepted(switcher.switchSubtitleTrack(turningOff(chosen)));

    assertThat(readySession(chosen).getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(4, ImageSubtitleFormat.VOBSUB));
    assertCopiesWithoutABurnedInTrack(readySession(off));
  }

  @Test
  @DisplayName(
      "Should burn in the chosen track in place of the forced track when the viewer switches to an"
          + " image track")
  void shouldBurnInTheChosenTrackInPlaceOfTheForcedTrackWhenTheViewerSwitchesToAnImageTrack() {
    var forcedTrack = start(fileWith(forced("hdmv_pgs_subtitle", "eng"), vobSub()));

    var chosen = accepted(switcher.switchSubtitleTrack(switchingTo(forcedTrack, 1)));

    assertThat(readySession(chosen).getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(3, ImageSubtitleFormat.VOBSUB));
  }

  @Test
  @DisplayName(
      "Should copy the video without the forced track when the viewer switches to a text track")
  void shouldCopyTheVideoWithoutTheForcedTrackWhenTheViewerSwitchesToATextTrack() {
    var english = storeEnglishTextTrackAt(1);
    var forcedTrack = start(fileWith(forced("hdmv_pgs_subtitle", "eng"), subtitleTrack("subrip")));

    var text = accepted(switcher.switchSubtitleTrack(switchingTo(forcedTrack, 1)));

    assertThat(readySession(forcedTrack).getTranscodeDecision().burnedInSubtitle())
        .contains(PGS_AT_INDEX_2);
    assertCopiesWithoutABurnedInTrack(readySession(text));
    assertThat(readySession(text).getStartingSubtitleRendition()).contains(english);
  }

  @Test
  @DisplayName(
      "Should replace the stream session at the viewer's position when an audio change brings a"
          + " forced image track")
  void shouldReplaceTheStreamSessionAtTheViewersPositionWhenAnAudioChangeBringsAForcedTrack() {
    var copy = start(englishAndFrenchWith(forced("hdmv_pgs_subtitle", "fra")));

    var switched = accepted(playback.switchAudioTrack(changingAudioTo(copy, FRENCH_AUDIO)));

    var replacement = readySession(switched);
    assertThat(replacement.getTranscodeDecision().burnedInSubtitle()).contains(PGS_AT_INDEX_3);
    assertThat(replacement.getMediaProbe().sessionAudioTrackPosition()).hasValue(FRENCH_AUDIO);
    assertThat(replacement.getStartPosition()).contains(VIEWER_POSITION);
    assertThat(switched.formatAttemptCount()).isEqualTo(1);
    assertThat(switched.decisions())
        .extracting(PlaybackDecision::formatAttempt, PlaybackDecision::streamSessionId)
        .containsExactly(
            tuple(1, readySession(copy).getStreamSessionId()),
            tuple(2, replacement.getStreamSessionId()));
    assertThat(rig.streamingService().getAllSessions()).containsExactly(replacement);
  }

  @Test
  @DisplayName(
      "Should burn in the forced image at the viewer's position when the second French rendition follows a dependent track")
  void
      shouldBurnInTheForcedImageAtTheViewersPositionWhenTheSecondFrenchRenditionFollowsADependentTrack() {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
    var dependent = AudioStreamProperties.builder().dependent(true).build();
    var first = french().audioProperties(Optional.of(dependent));
    var english = start(englishBeside(first, french(), french(), forcedFrenchPgs()));
    var position = Duration.ofMillis(73_250);

    var french =
        accepted(
            playback.switchAudioTrack(
                audioChange(english)
                    .audioRenditionName("French · AAC Stereo 2")
                    .position(position)
                    .build()));

    var replacement = assertPlayingAt(french, 3, position);
    assertThat(french.playbackSessionId()).isEqualTo(english.playbackSessionId());
    assertThat(replacement.getStreamSessionId())
        .isNotEqualTo(readySession(english).getStreamSessionId());
    assertThat(replacement.facts().burnedInSubtitle()).contains(PGS_AT_INDEX_5);
  }

  @ParameterizedTest
  @CsvSource({"100, 100, 110250", "130, 70, 73250", "130, 70, 72000"})
  @DisplayName("Should keep English playing when either selector needs an ended replacement")
  void shouldKeepEnglishPlayingWhenEitherSelectorNeedsAnEndedReplacement(
      int videoSeconds, int frenchSeconds, int positionMillis) {
    var english = start(scannedTrueHd(videoSeconds, frenchSeconds));
    var jobs = rig.transcodeExecutor().getStartedRequests().size();
    var position = Duration.ofMillis(positionMillis);
    assertThat(readySession(english).facts().replacementAudioTracks()).hasSize(1);

    var rendition = switchToFrenchTrueHdRendition(english, position);
    var copy = switchToFrenchCopy(english, position);

    assertThat(rejectionOf(rendition)).isEqualTo(new AudioTrackSwitchRejection.AudioTrackEnded());
    assertThat(rejectionOf(copy)).isEqualTo(new AudioTrackSwitchRejection.AudioTrackEnded());
    assertThat(current(english)).isEqualTo(english);
    assertThat(rig.streamingService().getAllSessions()).containsExactly(readySession(english));
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(jobs);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1})
  @DisplayName("Should keep the copy playing when a switch needs an encode with no frame rate")
  void shouldKeepTheCopyPlayingWhenASwitchNeedsAnEncodeWithNoFrameRate(int freeSlots) {
    var english = playingWithoutAFrameRate();
    assertCopiesWithoutABurnedInTrack(readySession(english));
    rig.transcodeExecutor().setEncodeSlots(Map.of("h264", freeSlots));
    var jobs = rig.transcodeExecutor().getStartedRequests().size();

    var outcome = switchToFrenchTrueHdRendition(english, Duration.ofMillis(73_250));

    CreateStreamSessionRejection refusal =
        freeSlots == 0
            ? new CreateStreamSessionRejection.TranscodeCapacityUnavailable()
            : new CreateStreamSessionRejection.FrameRateUnknown();
    assertThat(rejectionOf(outcome))
        .isEqualTo(new AudioTrackSwitchRejection.StreamSessionRefused(refusal));
    assertThat(current(english)).isEqualTo(english);
    assertThat(rig.streamingService().getAllSessions()).containsExactly(readySession(english));
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(jobs);
  }

  @Test
  @DisplayName(
      "Should play the last audio segment when the replacement can copy video without a frame rate")
  void shouldPlayTheLastAudioSegmentWhenTheReplacementCanCopyVideoWithoutAFrameRate() {
    preferOnlyTheModeOff();
    var english = playingWithoutAFrameRate();

    var french = accepted(switchToFrenchCopy(english, Duration.ofMillis(71_999)));

    assertCopiesWithoutABurnedInTrack(readySession(french));
    assertFrenchCopyAt(french, Duration.ofMillis(71_999));
  }

  @Test
  @DisplayName(
      "Should play the last copied audio segment when the viewer switches just before its end")
  void shouldPlayTheLastCopiedAudioSegmentWhenTheViewerSwitchesJustBeforeItsEnd() {
    var english = start(scannedTrueHd(130, 70));
    var position = Duration.ofMillis(71_999);

    var french = accepted(switchToFrenchTrueHdRendition(english, position));

    assertFrenchCopyAt(french, position);
    assertThat(readySession(french).facts().burnedInSubtitle()).contains(PGS_AT_INDEX_3);
  }

  @Test
  @DisplayName(
      "Should keep the only encode running when the new forced track would end at the viewer")
  void shouldKeepTheOnlyEncodeRunningWhenTheNewForcedTrackWouldEndAtTheViewer() {
    rig.transcodeExecutor().limitJobSlots(1);
    var english =
        start(
            scannedTracks(
                130, trueHdEndingAt(70), forcedFrenchPgs(), forced("hdmv_pgs_subtitle", "eng")));
    assertThat(readySession(english).facts().burnedInSubtitle()).isPresent();

    var outcome = switchToFrenchTrueHdRendition(english, Duration.ofSeconds(72));

    assertThat(rejectionOf(outcome)).isEqualTo(new AudioTrackSwitchRejection.AudioTrackEnded());
    assertThat(current(english)).isEqualTo(english);
    assertThat(rig.transcodeExecutor().getStopped()).isEmpty();
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should recover English when its copy fails while the server looks up where French ends")
  void shouldRecoverEnglishWhenItsCopyFailsWhileTheServerLooksUpWhereFrenchEnds() {
    var english = start(scannedTrueHd(130, 70));
    whileTheServerLooksUpWhereTheCopiedAudioEnds(() -> reportCopyFailureOnAnotherThread(english));

    var outcome = switchToFrenchTrueHdRendition(english, Duration.ofMillis(71_999));

    var recovered = current(english);
    assertThat(rejectionOf(outcome))
        .isEqualTo(new AudioTrackSwitchRejection.StreamSessionReplaced(recovered));
    assertThat(readySession(recovered).getMediaProbe().sessionAudioTrackPosition())
        .hasValue(ENGLISH_AUDIO);
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(rig.streamingService().getAllSessions()).containsExactly(readySession(recovered));
  }

  @Test
  @DisplayName("Should answer closed when the viewer stops while the server looks up the end")
  void shouldAnswerClosedWhenTheViewerStopsWhileTheServerLooksUpTheEnd() {
    var english = start(scannedTrueHd(130, 70));
    whileTheServerLooksUpWhereTheCopiedAudioEnds(
        () -> onAnotherThread(() -> playback.close(requestFor(english))));

    var outcome = switchToFrenchTrueHdRendition(english, Duration.ofMillis(71_999));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new AudioTrackSwitchRejection.PlaybackSessionClosed());
    assertThat(rig.streamingService().getAllSessions()).isEmpty();
    assertThat(rig.transcodeExecutor().getRunningCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should add and remove the forced image when switching before the shorter track ends")
  void shouldAddAndRemoveTheForcedImageWhenSwitchingBeforeTheShorterTrackEnds() {
    var english = start(scannedTrueHd(100, 100));
    var position = Duration.ofMillis(73_250);

    var french = accepted(switchToFrenchTrueHdRendition(english, position));
    var back =
        accepted(
            playback.switchAudioTrack(
                audioChange(french).audioTrackPosition(ENGLISH_AUDIO).position(position).build()));

    assertThat(readySession(french).getMediaEnd()).isEqualTo(Duration.ofSeconds(100));
    assertThat(readySession(french).getStartPosition()).contains(position);
    assertThat(readySession(french).facts().burnedInSubtitle()).contains(PGS_AT_INDEX_3);
    assertThat(readySession(back).facts().burnedInSubtitle()).isEmpty();
    assertThat(readySession(back).getMediaEnd()).isEqualTo(Duration.ofSeconds(130));
    assertThat(readySession(back).getStartPosition()).contains(position);
    assertThat(back.formatAttemptCount()).isEqualTo(english.formatAttemptCount());
  }

  @Test
  @DisplayName(
      "Should keep the encoded rendition playing when only its standalone copy would have ended")
  void shouldKeepTheEncodedRenditionPlayingWhenOnlyItsStandaloneCopyWouldHaveEnded() {
    preferOnlyTheModeOff();
    var english = start(scannedTrueHd(130, 70));
    var jobs = rig.transcodeExecutor().getStartedRequests().size();

    var french = accepted(switchToFrenchTrueHdRendition(english, Duration.ofMillis(73_250)));

    assertThat(french.currentFormatAttempt()).isEqualTo(english.currentFormatAttempt());
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(jobs);
  }

  @ParameterizedTest
  @CsvSource({"true, false", "false, false", "true, true", "false, true"})
  @DisplayName(
      "Should refuse a burn-in for a rendition alone when the copy found the end at the viewer")
  void shouldRefuseABurnInForARenditionAloneWhenTheCopyFoundTheEndAtTheViewer(
      boolean byName, boolean duringStartup) {
    var english = startRenditionsWith(forcedFrenchPgs());
    assertThat(readySession(english).facts().replacementAudioTracks()).isEmpty();
    Runnable report =
        () -> readySession(english).tryMarkShortCopy(new ShortCopy(14, VIEWER_POSITION, true));
    if (duringStartup) {
      whileTheNextStreamSessionStarts = report;
    } else {
      report.run();
    }

    var change =
        byName ? choosingRendition(english, "French") : changingAudioTo(english, FRENCH_AUDIO);

    var outcome = playback.switchAudioTrack(change);

    assertThat(rejectionOf(outcome)).isEqualTo(new AudioTrackSwitchRejection.AudioTrackEnded());
    assertThat(rig.streamingService().getAllSessions()).containsExactly(readySession(english));
    assertThat(current(english)).isEqualTo(english);
    assertThat(rig.transcodeExecutor().getRunningCount()).isOne();
  }

  @Test
  @DisplayName(
      "Should refuse ended French without asking a worker when the copy found the end at the"
          + " viewer")
  void shouldRefuseEndedFrenchWithoutAskingAWorkerWhenTheCopyFoundTheEndAtTheViewer() {
    var english = startRenditionsWith(forcedFrenchPgs());
    readySession(english).tryMarkShortCopy(new ShortCopy(14, VIEWER_POSITION, true));
    rig.transcodeExecutor().setVerifiedVideoCodecFamiliesByWorker(List.of());

    var outcome = playback.switchAudioTrack(changingAudioTo(english, FRENCH_AUDIO));

    assertThat(rejectionOf(outcome)).isEqualTo(new AudioTrackSwitchRejection.AudioTrackEnded());
    assertThat(current(english)).isEqualTo(english);
  }

  @Test
  @DisplayName(
      "Should play past the last French sample when the replacement pads a short rendition")
  void shouldPlayPastTheLastFrenchSampleWhenTheReplacementPadsAShortRendition() {
    var english = start(scannedTracks(130, shortFrenchAac(), forcedFrenchPgs()));

    var french = accepted(playback.switchAudioTrack(choosingRendition(english, "French")));

    assertThat(readySession(french).facts().burnedInSubtitle()).contains(PGS_AT_INDEX_3);
    assertThat(readySession(french).getMediaEnd()).isEqualTo(Duration.ofSeconds(130));
    assertThat(readySession(french).getNormalEnd()).isEmpty();
  }

  @ParameterizedTest(name = "Video end {0}, close during startup {1}")
  @CsvSource({"100,false", "130,false", "100,true", "130,true"})
  @DisplayName("Should restore English only for open playback when a replacement loses padding")
  void shouldRestoreEnglishOnlyForOpenPlaybackWhenAReplacementLosesPadding(
      int videoSeconds, boolean close) {
    var english = start(scannedTracks(videoSeconds, shortFrenchAac(), forcedFrenchPgs()));
    var request = requestFor(english);
    whileTheNextStreamSessionStarts =
        () -> {
          rig.transcodeExecutor().setDeliversAudioRenditions(false);
          if (close) {
            playback.close(request);
          }
        };

    var outcome = playback.switchAudioTrack(choosingRendition(english, "French"));

    if (close) {
      assertThat(rejectionOf(outcome))
          .isEqualTo(new AudioTrackSwitchRejection.PlaybackSessionClosed());
      assertThat(playback.access(request)).isEmpty();
      assertThat(rig.streamingService().getAllSessions()).isEmpty();
      assertThat(rig.transcodeExecutor().getRunningCount()).isZero();
      return;
    }

    assertThat(rejectionOf(outcome)).isEqualTo(new AudioTrackSwitchRejection.AudioTrackEnded());
    var playing = current(english);
    assertThat(readySession(playing).getMediaProbe().sessionAudioTrackPosition())
        .hasValue(ENGLISH_AUDIO);
    assertThat(readySession(playing).getNormalEnd()).isEmpty();
    assertThat(rig.streamingService().getAllSessions()).containsExactly(readySession(playing));
    assertThat(playing.formatAttemptCount()).isEqualTo(english.formatAttemptCount());
  }

  @Test
  @DisplayName(
      "Should refuse ended French and recover English when the copy fails as padding disappears")
  void shouldRefuseEndedFrenchAndRecoverEnglishWhenTheCopyFailsAsPaddingDisappears() {
    var english = start(scannedTracks(130, shortFrenchAac(), forcedFrenchPgs()));
    whileTheNextStreamSessionStarts = () -> failCopyAndLoseRenditions(english);

    var outcome = playback.switchAudioTrack(choosingRendition(english, "French"));

    var recovered = current(english);
    var playing = assertLiveJobAt(recovered, ENGLISH_AUDIO, VIEWER_POSITION);
    assertThat(rejectionOf(outcome)).isEqualTo(new AudioTrackSwitchRejection.AudioTrackEnded());
    assertThat(playing.facts().burnedInSubtitle()).isEmpty();
    assertThat(playing.getMediaEnd()).isEqualTo(Duration.ofSeconds(130));
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
  }

  @Test
  @DisplayName("Should keep padded French when the copy fails while the new encode starts")
  void shouldKeepPaddedFrenchWhenTheCopyFailsWhileTheNewEncodeStarts() {
    var english = start(scannedTracks(130, shortFrenchAac(), forcedFrenchPgs()));
    whileTheNextStreamSessionStarts = () -> reportCopyFailureOnAnotherThread(english);

    var french = accepted(playback.switchAudioTrack(choosingRendition(english, "French")));

    var playing = assertPlayingAt(french, FRENCH_AUDIO, VIEWER_POSITION);
    assertThat(playing.getMediaEnd()).isEqualTo(Duration.ofSeconds(130));
    assertThat(playing.facts().burnedInSubtitle()).contains(PGS_AT_INDEX_3);
  }

  private static Stream<Arguments> frenchRenditionBoundaries() {
    return Stream.concat(
        Stream.of(71_999, 72_000, 90_000, 99_999, 100_000, 110_250)
            .map(position -> Arguments.of(100, position)),
        Stream.of(71_999, 72_000, 90_000).map(position -> Arguments.of(130, position)));
  }

  @ParameterizedTest
  @MethodSource("frenchRenditionBoundaries")
  @DisplayName("Should keep the French rendition playing when German burn-in is refused")
  void shouldKeepTheFrenchRenditionPlayingWhenGermanBurnInIsRefused(int videoSeconds, int millis) {
    var position = Duration.ofMillis(millis);
    var french = playingTheFrenchRendition(videoSeconds, position);

    var outcome =
        playback.switchAudioTrack(
            audioChange(french).audioRenditionName("German").position(position).build());

    assertThat(rejectionOf(outcome)).isEqualTo(REFUSED_FOR_NO_ELIGIBLE_VIDEO_FORMAT);
    var recovered = current(french);
    var playing = readySession(recovered);
    assertThat(playing.facts().burnedInSubtitle()).isEmpty();
    assertThat(preferredAmongLateForcedTracks(playing)).hasValue(FRENCH_AUDIO);
    assertThat(recovered.formatAttemptCount()).isEqualTo(1);
    assertThat(rig.streamingService().getAllSessions()).containsExactly(playing);
    assertThat(rig.transcodeExecutor().getRunningCount()).isPositive();
    if (videoSeconds == 100) {
      assertFrenchRenditionAt(recovered, position);
    } else {
      assertThat(playing).isSameAs(readySession(french));
    }
  }

  @ParameterizedTest
  @MethodSource("frenchRenditionBoundaries")
  @DisplayName("Should keep the French rendition playing when the viewer chooses PGS")
  void shouldKeepTheFrenchRenditionPlayingWhenTheViewerChoosesPgs(int videoSeconds, int millis) {
    var position = Duration.ofMillis(millis);
    var french = playingTheFrenchRendition(videoSeconds, position);

    var chosen = choosingPgsAt(french, position);

    assertPgsOverFrenchRendition(chosen, position);
  }

  @ParameterizedTest
  @CsvSource({"100,false", "130,false", "130,true"})
  @DisplayName("Should switch to the French copy just before its end when its rendition plays")
  void shouldSwitchToTheFrenchCopyJustBeforeItsEndWhenItsRenditionPlays(
      int videoSeconds, boolean withPgs) {
    var position = Duration.ofMillis(71_999);
    var french = playingTheFrenchRendition(videoSeconds, position);
    var chosen = withPgs ? choosingPgsAt(french, position) : french;

    var copy = accepted(switchToFrenchCopy(chosen, position));

    assertThat(readySession(chosen).facts().replacementAudioTracks())
        .extracting(track -> track.position())
        .contains(FRENCH_AUDIO);
    assertThat(readySession(copy)).isNotSameAs(readySession(chosen));
    assertFrenchCopyAt(copy, position);
  }

  @ParameterizedTest
  @CsvSource({"100,72000", "100,90000", "130,72000", "130,90000"})
  @DisplayName("Should keep French through a PGS switch when the ended French copy is refused")
  void shouldKeepFrenchThroughAPgsSwitchWhenTheEndedFrenchCopyIsRefused(
      int videoSeconds, int millis) {
    var position = Duration.ofMillis(millis);
    var french = playingTheFrenchRendition(videoSeconds, position);

    var refused = switchToFrenchCopy(french, position);

    assertThat(rejectionOf(refused)).isEqualTo(new AudioTrackSwitchRejection.AudioTrackEnded());
    assertThat(current(french)).isEqualTo(french);
    assertThat(rig.transcodeExecutor().getStopped()).isEmpty();
    var chosen = choosingPgsAt(french, position);
    assertPgsOverFrenchRendition(chosen, position);
  }

  private PlaybackSessionSnapshot choosingPgsAt(PlaybackSessionSnapshot french, Duration position) {
    return accepted(
        switcher.switchSubtitleTrack(
            switching(french).subtitleTrackPosition(OptionalInt.of(1)).position(position).build()));
  }

  @Test
  @DisplayName("Should bound a chosen rendition when the playing copy finds an earlier source end")
  void shouldBoundAChosenRenditionWhenThePlayingCopyFindsAnEarlierSourceEnd() {
    var french = playingTheFrenchRendition(130, VIEWER_POSITION);
    var end = Duration.ofSeconds(96);
    readySession(french).tryMarkShortCopy(new ShortCopy(15, end, true));

    var chosen = choosingPgsAt(french, VIEWER_POSITION);

    var playing = assertPlayingAt(chosen, FRENCH_AUDIO, VIEWER_POSITION);
    assertFrenchPadding(playing, "ac3", end);
  }

  private void assertFrenchCopyAt(PlaybackSessionSnapshot snapshot, Duration position) {
    var playing = assertPlayingAt(snapshot, FRENCH_AUDIO, position);
    var audio = playing.getTranscodeDecision().defaultTrackAudio();
    assertThat(audio.mode()).isEqualTo(AudioMode.COPY);
    assertThat(audio.codec()).isEqualTo("truehd");
    assertThat(playing.getMediaEnd()).isEqualTo(Duration.ofSeconds(72));
  }

  private void assertPgsOverFrenchRendition(PlaybackSessionSnapshot chosen, Duration position) {
    assertFrenchRenditionAt(chosen, position);
    assertThat(readySession(chosen).facts().burnedInSubtitle()).contains(PGS_AT_INDEX_5);
    assertThat(chosen.formatAttemptCount()).isEqualTo(1);
  }

  private void assertFrenchRenditionAt(PlaybackSessionSnapshot snapshot, Duration position) {
    var playing = assertLiveJobAt(snapshot, FRENCH_AUDIO, position);
    assertFrenchPadding(playing, "ac3", Duration.ofSeconds(130));
    var job = rig.transcodeExecutor().getStartedRequests().getLast();
    assertThat(job.transcodeDecision().transcodeMode().copiesVideo()).isFalse();
    assertThat(job.videoEnd()).isEqualTo(playing.getMediaProbe().scannedVideoEnd());
  }

  private PlaybackSessionSnapshot playingTheFrenchRendition(int videoSeconds, Duration position) {
    acceptOnlyPgsBurnIn();
    var english =
        start(
            scannedTracks(
                videoSeconds,
                trueHdEndingAt(70),
                germanAacEndingAt(130),
                forced("dvd_subtitle", "deu"),
                germanPgs()));
    var french = accepted(switchToFrenchTrueHdRendition(english, position));
    assertThat(readySession(french)).isSameAs(readySession(english));
    return french;
  }

  @ParameterizedTest
  @CsvSource({"true,true", "false,true", "true,false"})
  @DisplayName("Should keep French playing when German loses padding during startup")
  void shouldKeepFrenchPlayingWhenGermanLosesPaddingDuringStartup(
      boolean byName, boolean copyFails) {
    var french = playingShortFrenchAac();
    whileTheNextStreamSessionStarts =
        copyFails
            ? () -> failCopyAndLoseRenditions(french)
            : () -> rig.transcodeExecutor().setDeliversAudioRenditions(false);
    var german =
        byName ? choosingRendition(french, "German") : changingAudioTo(french, GERMAN_AUDIO);

    var outcome = playback.switchAudioTrack(german);

    assertThat(rejectionOf(outcome)).isEqualTo(new AudioTrackSwitchRejection.AudioTrackEnded());
    if (!copyFails) {
      assertThat(current(french)).isEqualTo(french);
      assertThat(preferredAmongLateForcedTracks(readySession(french))).hasValue(FRENCH_AUDIO);
      assertThat(rig.transcodeExecutor().getRunningCount()).isPositive();
      return;
    }

    var recovered = current(french);
    assertFrenchRenditionAt(recovered, VIEWER_POSITION);
    assertThat(readySession(recovered).getTranscodeDecision().audioDelivery())
        .isInstanceOf(SessionAudioDelivery.Multiplexed.class);
    assertThat(readySession(recovered).facts().burnedInSubtitle()).isEmpty();
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
  }

  @Test
  @DisplayName("Should keep padded French when PGS starts without rendition support")
  void shouldKeepPaddedFrenchWhenPgsStartsWithoutRenditionSupport() {
    var french = playingShortFrenchAac();
    rig.transcodeExecutor().setDeliversAudioRenditions(false);

    var chosen = choosingPgsAt(french, VIEWER_POSITION);

    assertPgsOverFrenchRendition(chosen, VIEWER_POSITION);
    assertThat(readySession(chosen).getTranscodeDecision().audioDelivery())
        .isInstanceOf(SessionAudioDelivery.Multiplexed.class);
  }

  @Test
  @DisplayName("Should play padded German when only the earlier video copy fails")
  void shouldPlayPaddedGermanWhenOnlyTheEarlierVideoCopyFails() {
    var french = playingShortFrenchAac();
    whileTheNextStreamSessionStarts = () -> reportCopyFailureOnAnotherThread(french);

    var german = accepted(playback.switchAudioTrack(choosingRendition(french, "German")));

    var playing = assertPlayingAt(german, GERMAN_AUDIO, VIEWER_POSITION);
    assertThat(playing.getMediaEnd()).isEqualTo(Duration.ofSeconds(130));
    assertThat(playing.getTranscodeDecision().defaultTrackAudio().mode())
        .isEqualTo(AudioMode.TRANSCODE);
    assertThat(playing.facts().burnedInSubtitle()).contains(PGS_AT_INDEX_4);
  }

  @Test
  @DisplayName("Should keep the second French choice when the first French replacement fails")
  void shouldKeepTheSecondFrenchChoiceWhenTheFirstFrenchReplacementFails() {
    var english = startRenditionsWith(french(), forcedFrenchPgs());
    var french = accepted(playback.switchAudioTrack(changingAudioTo(english, FRENCH_AUDIO)));
    var second =
        accepted(playback.switchAudioTrack(choosingRendition(french, "French · AAC Stereo 2")));
    assertThat(readySession(second)).isSameAs(readySession(french));

    failTheSpecificationOf(second);

    var recovered = current(second);
    assertPlayingAt(recovered, 2, VIEWER_POSITION);
    assertThat(readySession(recovered).facts().burnedInSubtitle()).contains(PGS_AT_INDEX_4);
  }

  @Test
  @DisplayName("Should restore the French rendition when its same-index copy fails before playing")
  void shouldRestoreTheFrenchRenditionWhenItsSameIndexCopyFailsBeforePlaying() {
    var position = Duration.ofMillis(71_999);
    var french = playingTheFrenchRendition(130, position);
    var copy = accepted(switchToFrenchCopy(french, position));
    assertFrenchCopyAt(copy, position);

    failTheSpecificationOf(copy);

    var recovered = current(copy);
    assertThat(recovered.trackSwitchFailure()).contains(SwitchedTrack.AUDIO);
    var playing = assertPlayingAt(recovered, FRENCH_AUDIO, position);
    assertFrenchPadding(playing, "ac3", Duration.ofSeconds(130));
  }

  @Test
  @DisplayName("Should bound admitted padding by the discovered end when the new subtitle fails")
  void shouldBoundAdmittedPaddingByTheDiscoveredEndWhenTheNewSubtitleFails() {
    var english = beforePaddedFrench();
    var end = Duration.ofSeconds(96);
    readySession(english).tryMarkShortCopy(new ShortCopy(15, end, true));
    var french = accepted(playback.switchAudioTrack(changingAudioTo(english, FRENCH_AUDIO)));
    storeFirstSegment(french);
    rig.transcodeExecutor().setDeliversAudioRenditions(false);
    var chosen = choosingPgsAt(french, VIEWER_POSITION);

    failTheSpecificationOf(chosen);

    var recovered = current(chosen);
    assertThat(recovered.trackSwitchFailure()).contains(SwitchedTrack.SUBTITLE);
    assertThat(readySession(recovered).facts().burnedInSubtitle()).contains(PGS_AT_INDEX_4);
    assertPaddedFrenchPlays(recovered, false, end);
  }

  private enum Confirmation {
    NONE,
    NAME,
    POSITION
  }

  private PlaybackSessionSnapshot confirmFrench(
      PlaybackSessionSnapshot french, Confirmation confirmation) {
    var confirmed =
        switch (confirmation) {
          case NONE -> french;
          case NAME -> accepted(playback.switchAudioTrack(choosingRendition(french, "French")));
          case POSITION ->
              accepted(playback.switchAudioTrack(changingAudioTo(french, FRENCH_AUDIO)));
        };
    assertThat(readySession(confirmed)).isSameAs(readySession(french));
    return confirmed;
  }

  @ParameterizedTest
  @EnumSource(Confirmation.class)
  @DisplayName("Should restore English when the confirmed French replacement fails before playing")
  void shouldRestoreEnglishWhenTheConfirmedFrenchReplacementFailsBeforePlaying(
      Confirmation confirmation) {
    var french = startingPaddedFrench();
    var jobs = rig.transcodeExecutor().getStartedRequests().size();
    var confirmed = confirmFrench(french, confirmation);
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(jobs);

    failTheSpecificationOf(confirmed);

    var recovered = current(confirmed);
    assertThat(recovered.trackSwitchFailure()).contains(SwitchedTrack.AUDIO);
    assertPlayingAt(recovered, ENGLISH_AUDIO, VIEWER_POSITION);
    assertThat(readySession(recovered).facts().burnedInSubtitle()).isEmpty();
    assertThat(readySession(recovered).getMediaEnd()).isEqualTo(Duration.ofSeconds(130));
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(jobs + 1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  @DisplayName("Should restore the admitted French padding when German burn-in is refused")
  void shouldRestoreTheAdmittedFrenchPaddingWhenGermanBurnInIsRefused(boolean renditions) {
    var french = playingPaddedFrench();
    rig.transcodeExecutor().setDeliversAudioRenditions(renditions);

    var outcome = playback.switchAudioTrack(choosingRendition(french, "German"));

    assertThat(rejectionOf(outcome)).isEqualTo(REFUSED_FOR_NO_ELIGIBLE_VIDEO_FORMAT);
    var recovered = current(french);
    assertThat(readySession(recovered).facts().burnedInSubtitle()).contains(PGS_AT_INDEX_4);
    assertPaddedFrenchPlays(recovered, renditions, Duration.ofSeconds(130));
  }

  @ParameterizedTest(name = "Profile default {0}, confirmation {1}, renditions {2}")
  @CsvSource({"false,NONE,true", "false,NONE,false", "true,NONE,false", "true,POSITION,false"})
  @DisplayName("Should keep the admitted French padding when the viewer chooses German PGS")
  void shouldKeepTheAdmittedFrenchPaddingWhenTheViewerChoosesGermanPgs(
      boolean profileDefault, Confirmation confirmation, boolean renditions) {
    var french = profileDefault ? playingTheProfilesFrench() : playingPaddedFrench();
    confirmFrench(french, confirmation);
    rig.transcodeExecutor().setDeliversAudioRenditions(renditions);

    var chosen = choosingPgsAt(french, VIEWER_POSITION);

    assertThat(readySession(chosen).facts().burnedInSubtitle()).contains(PGS_AT_INDEX_5);
    assertPaddedFrenchPlays(chosen, renditions, Duration.ofSeconds(130));
  }

  private void assertPaddedFrenchPlays(
      PlaybackSessionSnapshot snapshot, boolean renditions, Duration end) {
    var playing = assertPlayingAt(snapshot, FRENCH_AUDIO, VIEWER_POSITION);
    var delivery = playing.getTranscodeDecision().audioDelivery();
    assertThat(delivery instanceof SessionAudioDelivery.Renditions).isEqualTo(renditions);
    assertFrenchPadding(playing, "aac", end);
  }

  private void assertFrenchPadding(StreamSession playing, String codec, Duration end) {
    assertThat(playing.getMediaEnd()).isEqualTo(end);
    var audio = playing.getTranscodeDecision().defaultTrackAudio();
    assertThat(audio.mode()).isEqualTo(AudioMode.TRANSCODE);
    assertThat(audio.codec()).isEqualTo(codec);
    var job = rig.transcodeExecutor().getStartedRequests().getLast();
    assertThat(job.advertisedEnd()).contains(end);
    assertThat(job.audioStreamEnds())
        .contains(new SourceStreamEnd(FRENCH_STREAM_INDEX, Duration.ofSeconds(70)));
    assertThat(job.transcodeDecision().defaultTrackAudio()).isEqualTo(audio);
  }

  private StreamSession assertPlayingAt(
      PlaybackSessionSnapshot snapshot, int audio, Duration position) {
    assertThat(snapshot.formatAttemptCount()).isEqualTo(1);
    return assertLiveJobAt(snapshot, audio, position);
  }

  private StreamSession assertLiveJobAt(
      PlaybackSessionSnapshot snapshot, int audio, Duration position) {
    var playing = readySession(snapshot);
    assertThat(playing.getMediaProbe().sessionAudioTrackPosition()).hasValue(audio);
    assertThat(playing.getStartPosition()).contains(position);
    assertThat(playing.getNormalEnd()).isEmpty();
    var job = rig.transcodeExecutor().getStartedRequests().getLast();
    assertThat(job.registration().streamSessionId()).isEqualTo(playing.getStreamSessionId());
    assertThat(rig.streamingService().getAllSessions()).containsExactly(playing);
    assertThat(rig.transcodeExecutor().getRunningCount()).isPositive();
    return playing;
  }

  @ParameterizedTest
  @EnumSource(
      value = Confirmation.class,
      names = {"NONE", "NAME"})
  @DisplayName("Should restore the Profile's padded French when German loses padding at startup")
  void shouldRestoreTheProfilesPaddedFrenchWhenGermanLosesPaddingAtStartup(
      Confirmation confirmation) {
    var french = playingTheProfilesFrench();
    confirmFrench(french, confirmation);

    whileTheNextStreamSessionStarts =
        () -> rig.transcodeExecutor().setDeliversAudioRenditions(false);

    var refused = playback.switchAudioTrack(choosingRendition(french, "German"));

    assertThat(rejectionOf(refused)).isEqualTo(new AudioTrackSwitchRejection.AudioTrackEnded());
    var recovered = current(french);
    assertThat(readySession(recovered).facts().burnedInSubtitle()).contains(PGS_AT_INDEX_4);
    assertPaddedFrenchPlays(recovered, false, Duration.ofSeconds(130));
  }

  @Test
  @DisplayName(
      "Should keep the Profile's original encode when German lacks padding before admission")
  void shouldKeepTheProfilesOriginalEncodeWhenGermanLacksPaddingBeforeAdmission() {
    var french = playingTheProfilesFrench();
    rig.transcodeExecutor().setDeliversAudioRenditions(false);

    var refused = playback.switchAudioTrack(choosingRendition(french, "German"));

    assertThat(rejectionOf(refused)).isEqualTo(new AudioTrackSwitchRejection.AudioTrackEnded());
    assertThat(current(french)).isEqualTo(french);
    assertThat(rig.transcodeExecutor().getStopped()).isEmpty();
    assertThat(rig.transcodeExecutor().getRunningCount()).isPositive();
  }

  @Test
  @DisplayName(
      "Should restore the Profile's French when the admitted German encode fails before playing")
  void shouldRestoreTheProfilesFrenchWhenTheAdmittedGermanEncodeFailsBeforePlaying() {
    var french = playingTheProfilesFrench();
    var german = accepted(playback.switchAudioTrack(choosingRendition(french, "German")));
    assertPlayingAt(german, GERMAN_AUDIO, VIEWER_POSITION);
    assertThat(readySession(german).facts().burnedInSubtitle()).contains(PGS_AT_INDEX_5);
    preference = noLanguagePreferenceBuilder().build();
    rig.transcodeExecutor().setDeliversAudioRenditions(false);

    failTheSpecificationOf(german);

    var recovered = current(german);
    assertThat(recovered.trackSwitchFailure()).contains(SwitchedTrack.AUDIO);
    assertThat(readySession(recovered).facts().burnedInSubtitle()).contains(PGS_AT_INDEX_4);
    assertPaddedFrenchPlays(recovered, false, Duration.ofSeconds(130));
  }

  private PlaybackSessionSnapshot playingTheProfilesFrench() {
    preference = noLanguagePreferenceBuilder().audioLanguages(List.of(Language.FR)).build();
    var french =
        startWithAacRenditions(
            shortFrenchAac(),
            germanAacEndingAt(70),
            forcedFrenchPgs(),
            forced("hdmv_pgs_subtitle", "deu"));
    storeFirstSegment(french);
    assertThat(readySession(french).getMediaProbe().sessionAudioTrackPosition())
        .hasValue(FRENCH_AUDIO);
    assertThat(readySession(french).getTranscodeDecision().defaultTrackAudio().mode())
        .isEqualTo(AudioMode.TRANSCODE);
    return french;
  }

  private PlaybackSessionSnapshot playingPaddedFrench() {
    var french = startingPaddedFrench();
    storeFirstSegment(french);
    return french;
  }

  private void storeFirstSegment(PlaybackSessionSnapshot french) {
    playback.onMediaSegmentStored(
        new MediaSegmentStoredEvent(readySession(french).getRegistration(), "segment0.m4s"));
  }

  private PlaybackSessionSnapshot startingPaddedFrench() {
    var english = beforePaddedFrench();
    var french = accepted(playback.switchAudioTrack(choosingRendition(english, "French")));
    assertThat(readySession(french)).isNotSameAs(readySession(english));
    assertThat(readySession(french).facts().burnedInSubtitle()).contains(PGS_AT_INDEX_4);
    assertPaddedFrenchPlays(french, true, Duration.ofSeconds(130));
    return french;
  }

  private PlaybackSessionSnapshot beforePaddedFrench() {
    acceptOnlyPgsBurnIn();
    return startWithAacRenditions(
        shortFrenchAac(),
        germanAacEndingAt(130),
        forcedFrenchPgs(),
        germanPgs(),
        forced("dvd_subtitle", "deu"));
  }

  private PlaybackSessionSnapshot playingShortFrenchAac() {
    var english =
        startWithAacRenditions(
            shortFrenchAac(),
            germanAacEndingAt(70),
            forced("hdmv_pgs_subtitle", "deu"),
            germanPgs());
    var french = accepted(playback.switchAudioTrack(choosingRendition(english, "French")));
    assertThat(readySession(french)).isSameAs(readySession(english));
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(1);
    return french;
  }

  private void failCopyAndLoseRenditions(PlaybackSessionSnapshot snapshot) {
    reportCopyFailureOnAnotherThread(snapshot);
    rig.transcodeExecutor().setDeliversAudioRenditions(false);
  }

  // The look-up reads what the workers encode before anything else in the switch does.
  private void whileTheServerLooksUpWhereTheCopiedAudioEnds(Runnable event) {
    rig.transcodeExecutor().changeWorkersAroundNextVerifiedFamiliesRead(event, () -> {});
  }

  private void reportCopyFailureOnAnotherThread(PlaybackSessionSnapshot english) {
    onAnotherThread(() -> failTheCopyOf(english));
  }

  // A lock lets its own thread in again, so an event on the switching thread would not wait for it.
  private static void onAnotherThread(Runnable event) {
    CompletableFuture.runAsync(event, Thread::startVirtualThread)
        .orTimeout(5, TimeUnit.SECONDS)
        .join();
  }

  // Every source stream ended there, so the encode has no picture to draw the track on after it.
  @Test
  @DisplayName(
      "Should end the burn-in replacement where the copy ended when an audio change brings a forced"
          + " track before that end")
  void shouldEndTheBurnInReplacementWhereTheCopyEndedWhenAnAudioChangeBringsAForcedTrack() {
    var copy = start(englishAndFrenchWith(forced("hdmv_pgs_subtitle", "fra")));
    readySession(copy).tryMarkShortCopy(new ShortCopy(19, END_AFTER_THE_VIEWER, true));

    var switched = accepted(playback.switchAudioTrack(changingAudioTo(copy, FRENCH_AUDIO)));

    assertThat(readySession(copy).getMediaEnd()).isGreaterThan(END_AFTER_THE_VIEWER);
    assertThat(readySession(switched).getTranscodeDecision().burnedInSubtitle())
        .contains(PGS_AT_INDEX_3);
    assertThat(readySession(switched).getMediaEnd()).isEqualTo(END_AFTER_THE_VIEWER);
  }

  // A copy found where every source stream ended, and no encode after it reports that end again.
  @Test
  @DisplayName(
      "Should end each later burn-in replacement where the copy ended when audio changes follow one"
          + " another")
  void shouldEndEachLaterBurnInReplacementWhereTheCopyEndedWhenAudioChangesFollowOneAnother() {
    var copy =
        start(
            sessionWith(
                    english("aac", STEREO).isDefault(true),
                    english("aac", STEREO).language(Optional.of("fra")),
                    english("aac", STEREO).language(Optional.of("deu")),
                    forced("hdmv_pgs_subtitle", "fra"),
                    forced("hdmv_pgs_subtitle", "deu"))
                .declaration(declaring()));
    readySession(copy).tryMarkShortCopy(new ShortCopy(19, END_AFTER_THE_VIEWER, true));
    var french = accepted(playback.switchAudioTrack(changingAudioTo(copy, FRENCH_AUDIO)));

    var german = accepted(playback.switchAudioTrack(changingAudioTo(french, GERMAN_AUDIO)));

    var replacement = readySession(german);
    assertThat(replacement.getMediaProbe().sessionAudioTrackPosition()).hasValue(GERMAN_AUDIO);
    assertThat(replacement.getTranscodeDecision().burnedInSubtitle())
        .isPresent()
        .isNotEqualTo(readySession(french).getTranscodeDecision().burnedInSubtitle());
    assertThat(replacement.getMediaEnd()).isEqualTo(END_AFTER_THE_VIEWER);
  }

  @Test
  @DisplayName(
      "Should end a later stream session where the copy ended when the viewer picked another audio"
          + " rendition after a track switch")
  void shouldEndALaterStreamSessionWhereTheCopyEndedWhenTheViewerPickedAnotherAudioRendition() {
    var french =
        pickingTheFrenchRenditionAfterTheCopyFoundTheEnd(
            englishAndFrenchWith(subtitleTrack("hdmv_pgs_subtitle")));

    var off = accepted(switcher.switchSubtitleTrack(turningOff(french)));

    var later = readySession(off);
    assertThat(later.getMediaProbe().sessionAudioTrackPosition()).hasValue(FRENCH_AUDIO);
    assertThat(later.getMediaEnd()).isEqualTo(END_AFTER_THE_VIEWER);
  }

  @Test
  @DisplayName(
      "Should end a later stream session where the French rendition ends when the viewer picked it"
          + " and it ends before the copy ended")
  void shouldEndALaterStreamSessionWhereTheFrenchRenditionEndsWhenItEndsBeforeTheCopyEnded() {
    var french =
        pickingTheFrenchRenditionAfterTheCopyFoundTheEnd(
            englishAndAShorterFrenchWith(subtitleTrack("hdmv_pgs_subtitle")));

    var off = accepted(switcher.switchSubtitleTrack(turningOff(french)));

    var later = readySession(off);
    assertThat(later.getMediaProbe().sessionAudioTrackPosition()).hasValue(FRENCH_AUDIO);
    assertThat(later.getMediaEnd()).isEqualTo(END_OF_THE_LAST_FRENCH_SEGMENT);
  }

  @Test
  @DisplayName(
      "Should end the audio change's burn-in replacement where the French track ends when it ends"
          + " before the copy ended")
  void shouldEndTheBurnInReplacementWhereTheFrenchTrackEndsWhenItEndsBeforeTheCopyEnded() {
    var copy = start(englishAndAShorterFrenchWith(forced("hdmv_pgs_subtitle", "fra")));
    readySession(copy).tryMarkShortCopy(new ShortCopy(19, END_AFTER_THE_VIEWER, true));

    var french = accepted(playback.switchAudioTrack(changingAudioTo(copy, FRENCH_AUDIO)));

    var replacement = readySession(french);
    assertThat(replacement.getTranscodeDecision().burnedInSubtitle()).contains(PGS_AT_INDEX_3);
    assertThat(replacement.getMediaEnd()).isEqualTo(END_OF_THE_LAST_FRENCH_SEGMENT);
  }

  @Test
  @DisplayName(
      "Should end the earlier audio track where the copy ended when the audio change's burn-in"
          + " encode fails before its first media segment")
  void
      shouldEndTheEarlierAudioTrackWhereTheCopyEndedWhenTheAudioChangesEncodeFailsBeforeItsFirstMediaSegment() {
    var copy = start(englishAndFrenchWith(forced("hdmv_pgs_subtitle", "fra")));
    readySession(copy).tryMarkShortCopy(new ShortCopy(19, END_AFTER_THE_VIEWER, true));
    var french = accepted(playback.switchAudioTrack(changingAudioTo(copy, FRENCH_AUDIO)));

    failTheSpecificationOf(french);

    var english = readySession(current(copy));
    assertThat(english.getMediaProbe().sessionAudioTrackPosition()).hasValue(ENGLISH_AUDIO);
    assertThat(english.getMediaEnd()).isEqualTo(END_AFTER_THE_VIEWER);
  }

  @Test
  @DisplayName(
      "Should end each later stream session where the copy ended when the copy finds that end"
          + " while its replacement starts")
  void
      shouldEndEachLaterStreamSessionWhereTheCopyEndedWhenTheCopyFindsThatEndWhileItsReplacementStarts() {
    var copy = start(englishAndFrenchWith(subtitleTrack("hdmv_pgs_subtitle")));
    whileTheNextStreamSessionStarts =
        () -> readySession(copy).tryMarkShortCopy(new ShortCopy(19, END_AFTER_THE_VIEWER, true));
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));
    assertThat(readySession(burnedIn).getMediaEnd()).isGreaterThan(END_AFTER_THE_VIEWER);

    var off = accepted(switcher.switchSubtitleTrack(turningOff(burnedIn)));

    assertThat(readySession(off).getMediaEnd()).isEqualTo(END_AFTER_THE_VIEWER);
  }

  @Test
  @DisplayName(
      "Should copy the video again when an audio change leaves no forced image track to burn in")
  void shouldCopyTheVideoAgainWhenAnAudioChangeLeavesNoForcedImageTrackToBurnIn() {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
    preference = noLanguagePreferenceBuilder().audioLanguages(List.of(Language.FR)).build();
    var forcedTrack = start(englishAndFrenchWith(forced("hdmv_pgs_subtitle", "fra")));

    var switched = accepted(playback.switchAudioTrack(choosingRendition(forcedTrack, "English")));

    var replacement = readySession(switched);
    assertThat(switched.playbackSessionId()).isEqualTo(forcedTrack.playbackSessionId());
    assertThat(replacement.getStreamSessionId())
        .isNotEqualTo(readySession(forcedTrack).getStreamSessionId());
    assertThat(readySession(forcedTrack).getTranscodeDecision().burnedInSubtitle())
        .contains(PGS_AT_INDEX_3);
    assertCopiesWithoutABurnedInTrack(replacement);
    assertThat(replacement.getMediaProbe().sessionAudioTrackPosition()).hasValue(ENGLISH_AUDIO);
    assertThat(replacement.getStartPosition()).contains(VIEWER_POSITION);
    assertThat(switched.formatAttemptCount()).isEqualTo(1);
  }

  // One job slot holds one encode, so the encode that plays ends before its replacement starts.
  @Test
  @DisplayName(
      "Should burn in the next forced track when an audio change alters it while the only job slot"
          + " encodes the earlier one")
  void shouldBurnInTheNextForcedTrackWhenAnAudioChangeAltersItWhileTheOnlyJobSlotEncodes() {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
    rig.transcodeExecutor().limitJobSlots(1);
    var english =
        start(
            englishAndFrenchWith(
                forced("hdmv_pgs_subtitle", "eng"), forced("hdmv_pgs_subtitle", "fra")));

    var french = accepted(playback.switchAudioTrack(choosingRendition(english, "French")));

    assertThat(readySession(english).facts().burnedInSubtitle()).contains(PGS_AT_INDEX_3);
    assertThat(french.playbackSessionId()).isEqualTo(english.playbackSessionId());
    assertThat(readySession(french).getStreamSessionId())
        .isNotEqualTo(readySession(english).getStreamSessionId());
    assertThat(french.formatAttemptCount()).isEqualTo(1);
    assertThat(readySession(french).getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(4, ImageSubtitleFormat.PGS));
    assertThat(readySession(french).getStartPosition()).contains(VIEWER_POSITION);
    assertThat(rig.streamingService().getAllSessions()).containsExactly(readySession(french));
  }

  // Original that reaches an encode plays it in Auto (ADR 0052), and the change says why.
  @Test
  @DisplayName(
      "Should play Auto with the audio track switched when an audio change in Original starts an"
          + " encode")
  void shouldPlayAutoWithTheAudioTrackSwitchedWhenAnAudioChangeInOriginalStartsAnEncode() {
    var copy =
        start(
            englishAndFrenchWith(forced("hdmv_pgs_subtitle", "fra"))
                .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL)));

    var switched = accepted(playback.switchAudioTrack(changingAudioTo(copy, FRENCH_AUDIO)));

    assertThat(readySession(copy).getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(readySession(switched).getTranscodeDecision().burnedInSubtitle())
        .contains(PGS_AT_INDEX_3);
    assertThat(switched.requestedChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(switched.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(switched.formatChange()).contains(PlaybackFormatChange.AUDIO_TRACK_SWITCHED);
  }

  @Test
  @DisplayName("Should name no format change when an audio change in Auto starts an encode")
  void shouldNameNoFormatChangeWhenAnAudioChangeInAutoStartsAnEncode() {
    var copy = start(englishAndFrenchWith(forced("hdmv_pgs_subtitle", "fra")));

    var switched = accepted(playback.switchAudioTrack(changingAudioTo(copy, FRENCH_AUDIO)));

    assertThat(readySession(switched).getTranscodeDecision().burnedInSubtitle())
        .contains(PGS_AT_INDEX_3);
    assertThat(switched.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(switched.formatChange()).isEmpty();
  }

  // The encode leaves the copy's output, so the copy's failure cannot fail it too.
  @Test
  @DisplayName(
      "Should keep the audio change's encode without spending a format attempt when the worker"
          + " fails the replaced copy while the encode starts")
  void shouldKeepTheAudioChangesEncodeWhenTheWorkerFailsTheReplacedCopyWhileTheEncodeStarts() {
    var copy = start(englishAndFrenchWith(forced("hdmv_pgs_subtitle", "fra")));
    whileTheNextStreamSessionStarts = () -> failTheCopyOf(copy);

    var switched = accepted(playback.switchAudioTrack(changingAudioTo(copy, FRENCH_AUDIO)));

    var encode = readySession(switched);
    assertThat(encode.getTranscodeDecision().burnedInSubtitle()).contains(PGS_AT_INDEX_3);
    assertThat(encode.getMediaProbe().sessionAudioTrackPosition()).hasValue(FRENCH_AUDIO);
    assertThat(switched.formatAttemptCount()).isEqualTo(1);
    assertThat(switched.formatChange()).isEmpty();
    assertThat(rig.streamingService().getAllSessions()).containsExactly(encode);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("audioChangesThatLeaveTheBurnedInTrackAsItIs")
  @DisplayName(
      "Should keep the stream session when an audio change leaves the burned-in track as it is")
  void shouldKeepTheStreamSessionWhenAnAudioChangeLeavesTheBurnedInTrackAsItIs(
      String name, SubtitlePreferenceMode mode, StreamInfo.StreamInfoBuilder track, int audio) {
    preference = noLanguagePreferenceBuilder().subtitleMode(mode).build();
    var playing = start(englishAndFrenchWith(track));
    var startedJobs = rig.transcodeExecutor().getStartedRequests().size();

    var kept = accepted(playback.switchAudioTrack(changingAudioTo(playing, audio)));

    assertThat(kept.currentFormatAttempt()).isEqualTo(playing.currentFormatAttempt());
    assertThat(kept.decisions()).isEqualTo(playing.decisions());
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(startedJobs);
  }

  @Test
  @DisplayName(
      "Should start no job attempt when an audio change brings a forced PGS track that the"
          + " subtitle layer draws")
  void shouldStartNoJobAttemptWhenAnAudioChangeBringsAForcedPgsTrackThatTheSubtitleLayerDraws() {
    var copy =
        start(
            englishAndFrenchWith(forced("hdmv_pgs_subtitle", "fra"))
                .declaration(declaringALayerThatDraws(SubtitleLayerFormat.PGS)));
    var startedJobs = rig.transcodeExecutor().getStartedRequests().size();

    var kept = accepted(playback.switchAudioTrack(changingAudioTo(copy, FRENCH_AUDIO)));

    assertThat(kept.currentFormatAttempt()).isEqualTo(copy.currentFormatAttempt());
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(startedJobs);
  }

  private static Stream<Arguments> audioChangesThatLeaveTheBurnedInTrackAsItIs() {
    return Stream.of(
        Arguments.of(
            "no forced image track in either audio's language",
            SubtitlePreferenceMode.FORCED,
            forced("hdmv_pgs_subtitle", "deu"),
            FRENCH_AUDIO),
        Arguments.of(
            "a forced image track in the chosen audio's language under OFF",
            SubtitlePreferenceMode.OFF,
            forced("hdmv_pgs_subtitle", "fra"),
            FRENCH_AUDIO),
        Arguments.of(
            "the audio track that plays",
            SubtitlePreferenceMode.FORCED,
            forced("hdmv_pgs_subtitle", "fra"),
            ENGLISH_AUDIO));
  }

  // The Profile's languages started the text rendition, so a forced track burned in beside it
  // would show two subtitles at once.
  @Test
  @DisplayName(
      "Should keep the stream session when an audio change brings a forced track while the"
          + " Profile's languages started a text track")
  void shouldKeepTheSessionWhenAnAudioChangeBringsAForcedTrackWhileTheProfileStartedATextTrack() {
    preferEnglishSubtitles();
    var english = storeEnglishTextTrackAt(0);
    var copy = start(englishAndFrenchWith(subtitleTrack("subrip"), forced("dvd_subtitle", "fra")));
    var startedJobs = rig.transcodeExecutor().getStartedRequests().size();

    var french = accepted(playback.switchAudioTrack(changingAudioTo(copy, FRENCH_AUDIO)));

    assertThat(french.currentFormatAttempt()).isEqualTo(copy.currentFormatAttempt());
    assertCopiesWithoutABurnedInTrack(readySession(french));
    assertThat(readySession(french).getStartingSubtitleRendition()).contains(english);
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(startedJobs);
  }

  // The player switched to the served rendition itself, so a forced track burned in beside it
  // would show two subtitles at once.
  @Test
  @DisplayName(
      "Should keep showing the served text track without a forced track when the viewer changes"
          + " to French audio")
  void shouldKeepShowingTheServedTextTrackWithoutAForcedTrackWhenTheViewerChangesToFrenchAudio() {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
    var english = storeEnglishTextTrackAt(0);
    var copy = start(englishAndFrenchWith(subtitleTrack("subrip"), forced("dvd_subtitle", "fra")));
    var text = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));
    var startedJobs = rig.transcodeExecutor().getStartedRequests().size();

    var french = accepted(playback.switchAudioTrack(choosingRendition(text, "French")));

    assertThat(text.currentFormatAttempt()).isEqualTo(copy.currentFormatAttempt());
    assertThat(french.currentFormatAttempt()).isEqualTo(copy.currentFormatAttempt());
    assertCopiesWithoutABurnedInTrack(readySession(french));
    assertThat(readySession(french).getSubtitles().renditions()).containsExactly(english);
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(startedJobs);
  }

  @Test
  @DisplayName(
      "Should keep the chosen English forced track burned in when the viewer changes to French"
          + " audio")
  void shouldKeepTheChosenEnglishForcedTrackBurnedInWhenTheViewerChangesToFrenchAudio() {
    var english =
        start(
            englishAndFrenchWith(
                forced("hdmv_pgs_subtitle", "eng"), forced("hdmv_pgs_subtitle", "fra")));
    var chosen = accepted(switcher.switchSubtitleTrack(switchingTo(english, 0)));
    var startedJobs = rig.transcodeExecutor().getStartedRequests().size();

    var french = accepted(playback.switchAudioTrack(changingAudioTo(chosen, FRENCH_AUDIO)));

    assertThat(chosen.currentFormatAttempt()).isEqualTo(english.currentFormatAttempt());
    assertThat(french.currentFormatAttempt()).isEqualTo(english.currentFormatAttempt());
    assertThat(readySession(french).getTranscodeDecision().burnedInSubtitle())
        .contains(PGS_AT_INDEX_3);
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(startedJobs);
  }

  // The stream session plays on after the audio change, so turning subtitles off reads the forced
  // track of the chosen audio, not of the audio that the stream session started with.
  @Test
  @DisplayName(
      "Should burn in the forced track of the chosen audio when the viewer turns subtitles off"
          + " after an audio change kept the stream session")
  void
      shouldBurnInTheForcedTrackOfTheChosenAudioWhenTheViewerTurnsSubtitlesOffAfterAnAudioChange() {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
    var english =
        start(
            englishAndFrenchWith(
                forced("hdmv_pgs_subtitle", "eng"), forced("hdmv_pgs_subtitle", "fra")));
    var chosen = accepted(switcher.switchSubtitleTrack(switchingTo(english, 0)));
    var jobs = rig.transcodeExecutor().getStartedRequests().size();
    var french = accepted(playback.switchAudioTrack(choosingRendition(chosen, "French")));
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(jobs);

    var off = accepted(switcher.switchSubtitleTrack(turningOff(french)));

    var replacement = readySession(off);
    assertThat(french.currentFormatAttempt()).isEqualTo(english.currentFormatAttempt());
    assertThat(replacement.getStreamSessionId())
        .isNotEqualTo(readySession(english).getStreamSessionId());
    assertThat(replacement.getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(4, ImageSubtitleFormat.PGS));
    assertThat(replacement.getMediaProbe().sessionAudioTrackPosition()).hasValue(FRENCH_AUDIO);
    assertThat(replacement.getStartPosition()).contains(VIEWER_POSITION);
  }

  // A later format attempt plays the audio track that the player plays, so the forced track that
  // it burns in is the one in that track's language.
  @Test
  @DisplayName(
      "Should play the chosen audio track in the next format attempt when an audio change kept the"
          + " stream session")
  void shouldPlayTheChosenAudioTrackInTheNextFormatAttemptWhenAnAudioChangeKeptTheSession() {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
    var copy = start(englishAndFrenchWith(forced("hdmv_pgs_subtitle", "deu")));
    var kept = accepted(playback.switchAudioTrack(choosingRendition(copy, "French")));

    var recovered =
        playback
            .reportFormatFailure(
                ReportPlaybackFormatFailureCommand.builder()
                    .playbackSessionId(kept.playbackSessionId())
                    .streamSessionId(readySession(kept).getStreamSessionId())
                    .identity(viewer)
                    .reason(PlaybackFormatFailure.DECODE_ERROR)
                    .build())
            .orElseThrow();

    assertThat(kept.currentFormatAttempt()).isEqualTo(copy.currentFormatAttempt());
    assertThat(readySession(recovered).getStreamSessionId())
        .isNotEqualTo(readySession(kept).getStreamSessionId());
    assertThat(readySession(recovered).getMediaProbe().sessionAudioTrackPosition())
        .hasValue(FRENCH_AUDIO);
  }

  @Test
  @DisplayName(
      "Should refuse the audio change and play the copy on when no worker burns in the forced"
          + " track of the chosen audio")
  void shouldRefuseTheAudioChangeAndPlayTheCopyOnWhenNoWorkerBurnsInTheChosenAudiosForcedTrack() {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
    acceptOnlyPgsBurnIn();
    var copy = start(englishAndFrenchWith(forced("dvd_subtitle", "fra")));

    var outcome = playback.switchAudioTrack(choosingRendition(copy, "French"));

    assertThat(rejectionOf(outcome)).isEqualTo(REFUSED_FOR_NO_ELIGIBLE_VIDEO_FORMAT);
    assertThat(current(copy).currentFormatAttempt()).isEqualTo(copy.currentFormatAttempt());
    assertThat(rig.streamingService().getAllSessions()).containsExactly(readySession(copy));
  }

  // The encode that played made room for the replacement, so the earlier audio track's stream
  // session starts again at the viewer's position.
  @Test
  @DisplayName(
      "Should burn in the earlier forced track again when no worker burns in the forced track of"
          + " the chosen audio")
  void shouldBurnInTheEarlierForcedTrackAgainWhenNoWorkerBurnsInTheForcedTrackOfTheChosenAudio() {
    acceptOnlyPgsBurnIn();
    var english =
        start(
            englishAndFrenchWith(
                forced("hdmv_pgs_subtitle", "eng"), forced("dvd_subtitle", "fra")));

    var outcome = playback.switchAudioTrack(changingAudioTo(english, FRENCH_AUDIO));

    assertThat(rejectionOf(outcome)).isEqualTo(REFUSED_FOR_NO_ELIGIBLE_VIDEO_FORMAT);
    var restarted = readySession(current(english));
    assertThat(restarted.getStreamSessionId())
        .isNotEqualTo(readySession(english).getStreamSessionId());
    assertThat(restarted.getTranscodeDecision().burnedInSubtitle()).contains(PGS_AT_INDEX_3);
    assertThat(restarted.getMediaProbe().sessionAudioTrackPosition()).hasValue(ENGLISH_AUDIO);
    assertThat(restarted.getStartPosition()).contains(VIEWER_POSITION);
    assertThat(current(english).formatAttemptCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should refuse the audio change when the viewer's position is negative")
  void shouldRefuseTheAudioChangeWhenTheViewersPositionIsNegative() {
    var copy = start(englishAndFrenchWith(forced("hdmv_pgs_subtitle", "fra")));

    var outcome =
        playback.switchAudioTrack(
            audioChange(copy)
                .audioTrackPosition(FRENCH_AUDIO)
                .position(Duration.ofMillis(-1))
                .build());

    assertThat(rejectionOf(outcome))
        .isEqualTo(
            new AudioTrackSwitchRejection.StreamSessionRefused(
                new CreateStreamSessionRejection.StartPositionOutOfRange()));
    assertThat(current(copy).currentFormatAttempt()).isEqualTo(copy.currentFormatAttempt());
  }

  @Test
  @DisplayName(
      "Should refuse the audio change with the current playback session when it names a replaced"
          + " stream session")
  void shouldRefuseTheAudioChangeWithTheCurrentPlaybackSessionWhenItNamesAReplacedStreamSession() {
    var copy = start(englishAndFrenchWith(forced("hdmv_pgs_subtitle", "fra")));
    var french = accepted(playback.switchAudioTrack(changingAudioTo(copy, FRENCH_AUDIO)));

    var late = rejectionOf(playback.switchAudioTrack(changingAudioTo(copy, ENGLISH_AUDIO)));

    assertThat(late).isEqualTo(new AudioTrackSwitchRejection.StreamSessionReplaced(french));
    assertThat(current(french).chosenAudioTrackPosition()).hasValue(FRENCH_AUDIO);
    assertThat(rig.streamingService().getAllSessions()).containsExactly(readySession(french));
  }

  @Test
  @DisplayName("Should start no job when the viewer changes renditions under subtitle mode OFF")
  void shouldStartNoJobWhenTheViewerChangesRenditionsUnderSubtitleModeOff() {
    preferOnlyTheModeOff();
    var english = startRenditionsWith(forcedFrenchPgs());
    var jobs = rig.transcodeExecutor().getStartedRequests().size();

    var french = accepted(playback.switchAudioTrack(choosingRendition(english, "French")));

    assertThat(french.currentFormatAttempt()).isEqualTo(english.currentFormatAttempt());
    assertCopiesWithoutABurnedInTrack(readySession(french));
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(jobs);
  }

  @ParameterizedTest
  @ValueSource(strings = {"french", "French ", "fra", ""})
  @DisplayName("Should refuse a rendition name when it is not an exact match")
  void shouldRefuseARenditionNameWhenItIsNotAnExactMatch(String name) {
    var english = startRenditionsWith(forcedFrenchPgs());

    var outcome = playback.switchAudioTrack(choosingRendition(english, name));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new AudioTrackSwitchRejection.AudioRenditionNotFound());
    assertThat(current(english).currentFormatAttempt()).isEqualTo(english.currentFormatAttempt());
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName("Should refuse a rendition name when playback is direct or multiplexes audio")
  void shouldRefuseARenditionNameWhenPlaybackIsDirectOrMultiplexesAudio(StreamDelivery delivery) {
    rig.transcodeExecutor().setDeliversAudioRenditions(false);
    var playing =
        start(
            switch (delivery) {
              case DIRECT_PLAY -> directPlayableFileWith();
              case HLS -> fileWith();
            });
    assertThat(readySession(playing).getDelivery()).isEqualTo(delivery);

    var outcome = playback.switchAudioTrack(choosingRendition(playing, "Audio"));

    assertThat(rejectionOf(outcome))
        .isEqualTo(new AudioTrackSwitchRejection.AudioRenditionNotFound());
    assertThat(current(playing).currentFormatAttempt()).isEqualTo(playing.currentFormatAttempt());
  }

  @Test
  @DisplayName("Should hide the available renditions when another viewer asks to switch")
  void shouldHideTheAvailableRenditionsWhenAnotherViewerAsksToSwitch() {
    var playing = startRenditionsWith(forcedFrenchPgs());
    var other = identityFor(defaultPlaybackAuthorityBuilder().build());

    var outcome =
        playback.switchAudioTrack(
            audioChange(playing).identity(other).audioRenditionName("unlisted").build());

    assertThat(rejectionOf(outcome))
        .isEqualTo(new AudioTrackSwitchRejection.PlaybackSessionClosed());
    assertThat(current(playing).currentFormatAttempt()).isEqualTo(playing.currentFormatAttempt());
  }

  @Test
  @DisplayName("Should ignore an unknown rendition name when the request competes or arrives late")
  void shouldIgnoreAnUnknownRenditionNameWhenTheRequestCompetesOrArrivesLate() {
    var english = startRenditionsWith(forcedFrenchPgs());
    var request = choosingRendition(english, "unlisted");
    var competing = new AtomicReference<PlaybackSessionSnapshot>();
    whileTheNextStreamSessionStarts =
        () -> competing.set(accepted(playback.switchAudioTrack(request)));

    var french = accepted(playback.switchAudioTrack(choosingRendition(english, "French")));
    var stale = rejectionOf(playback.switchAudioTrack(request));

    assertThat(competing.get().currentFormatAttempt()).isEqualTo(english.currentFormatAttempt());
    assertThat(readySession(french).facts().burnedInSubtitle()).contains(PGS_AT_INDEX_3);
    assertThat(stale).isEqualTo(new AudioTrackSwitchRejection.StreamSessionReplaced(french));
    assertThat(rig.streamingService().getAllSessions()).containsExactly(readySession(french));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @DisplayName("Should respect subtitle mode when French forced text arrives after a switch")
  void shouldRespectSubtitleModeWhenFrenchForcedTextArrivesAfterASwitch(boolean off) {
    if (off) {
      preferOnlyTheModeOff();
    }

    var english = startRenditionsWith(forced("subrip", "eng"), forced("subrip", "fra"));
    var original = readySession(english);
    var french = accepted(playback.switchAudioTrack(choosingRendition(english, "French")));

    var preferred = preferredAmongLateForcedTracks(readySession(french));

    assertThat(preferred).isEqualTo(off ? OptionalInt.empty() : OptionalInt.of(1));
    assertThat(readySession(french)).isSameAs(original);
    assertThat(original.getMediaProbe().sessionAudioTrackPosition()).hasValue(ENGLISH_AUDIO);
    assertThat(original.facts().audioRenditionNamed("French").orElseThrow().trackPosition())
        .isEqualTo(FRENCH_AUDIO);
  }

  @Test
  @DisplayName("Should keep English preferred when changing to French fails to start")
  void shouldKeepEnglishPreferredWhenChangingToFrenchFailsToStart() {
    var english = startRenditionsWith(forcedFrenchPgs());
    rig.transcodeExecutor().setTargetEncoders(ExecutionTargetId.LOCAL, List.of());

    var refused = playback.switchAudioTrack(choosingRendition(english, "French"));

    assertThat(rejectionOf(refused)).isEqualTo(REFUSED_FOR_NO_ELIGIBLE_VIDEO_FORMAT);
    assertThat(preferredAmongLateForcedTracks(readySession(current(english)))).hasValue(0);
  }

  @Test
  @DisplayName("Should keep French preferred when a stale or unowned switch requests English")
  void shouldKeepFrenchPreferredWhenAStaleOrUnownedSwitchRequestsEnglish() {
    var english = startRenditionsWith(forced("subrip", "eng"), forced("subrip", "fra"));
    var french = accepted(playback.switchAudioTrack(choosingRendition(english, "French")));
    var other = identityFor(defaultPlaybackAuthorityBuilder().build());

    rejectionOf(
        playback.switchAudioTrack(
            audioChange(french)
                .streamSessionId(UUID.randomUUID())
                .audioRenditionName("English")
                .build()));
    var unauthorized =
        playback.switchAudioTrack(
            audioChange(french).identity(other).audioRenditionName("English").build());

    assertThat(rejectionOf(unauthorized))
        .isEqualTo(new AudioTrackSwitchRejection.PlaybackSessionClosed());
    assertThat(preferredAmongLateForcedTracks(readySession(current(french)))).hasValue(1);
  }

  private PlaybackSessionSnapshot startRenditionsWith(StreamInfo.StreamInfoBuilder... subtitles) {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
    return start(englishAndFrenchWith(subtitles));
  }

  private OptionalInt preferredAmongLateForcedTracks(StreamSession playing) {
    var tracks = List.of(forcedText(0, "en"), forcedText(1, "fr"));
    return new PreferredSubtitleTrack(rig.mediaFiles(), (_, _) -> preference, playback)
        .positionAmong(playing, tracks);
  }

  private static SubtitleRendition forcedText(int position, String language) {
    return SubtitleRendition.builder()
        .trackNumber(position)
        .position(position)
        .name(new RenditionName(language, Set.of()))
        .languageTag(Optional.of(language))
        .forced(true)
        .build();
  }

  private void preferOnlyTheModeOff() {
    preference =
        noLanguagePreferenceBuilder()
            .subtitleMode(SubtitlePreferenceMode.OFF)
            .subtitleModeAfterOff(SubtitlePreferenceMode.OFF)
            .build();
  }

  private void preferEnglishSubtitles() {
    preference =
        noLanguagePreferenceBuilder()
            .subtitleLanguage(Optional.of(Language.EN))
            .subtitleLanguages(List.of(Language.EN))
            .subtitleMode(SubtitlePreferenceMode.ALWAYS)
            .build();
  }

  private SubtitleRendition storeEnglishTextTrackAt(int position) {
    var english =
        SubtitleRendition.builder()
            .trackNumber(0)
            .position(position)
            .name(new RenditionName("English", Set.of()))
            .languageTag(Optional.of("en"))
            .build();
    stored = StreamSessionSubtitles.of(UUID.randomUUID(), List.of(english));
    return english;
  }

  private LanguagePreference preferenceReadAsAStreamSessionStarts(UUID profileId, MediaFile file) {
    var interleaved = whileTheNextStreamSessionStarts;
    whileTheNextStreamSessionStarts = () -> {};
    interleaved.run();
    return preference;
  }

  private void failTheCopyOf(PlaybackSessionSnapshot snapshot) {
    playback.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(
            readySession(snapshot).getRegistration(), UUID.randomUUID(), "default"));
  }

  private PlaybackSessionSnapshot pickingTheFrenchRenditionAfterTheCopyFoundTheEnd(
      SessionRequest.SessionRequestBuilder file) {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
    var copy = start(file);
    readySession(copy).tryMarkShortCopy(new ShortCopy(19, END_AFTER_THE_VIEWER, true));
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));
    assertThat(readySession(burnedIn).getTranscodeDecision().audioRenditionStreamIndexes())
        .contains(FRENCH_STREAM_INDEX);
    var french = accepted(playback.switchAudioTrack(changingAudioTo(burnedIn, FRENCH_AUDIO)));
    assertThat(french.currentFormatAttempt()).isEqualTo(burnedIn.currentFormatAttempt());
    return french;
  }

  private void failTheSpecificationOf(PlaybackSessionSnapshot snapshot) {
    playback.onTerminalTranscodeFailure(
        TerminalTranscodeFailureEvent.builder()
            .registration(readySession(snapshot).getRegistration())
            .jobAttemptId(UUID.randomUUID())
            .variantLabel("default")
            .failure(TranscodeFailure.INVALID_SPECIFICATION)
            .build());
  }

  private PlaybackSessionSnapshot start(SessionRequest.SessionRequestBuilder file) {
    var request = file.build();
    return accepted(
        playback.start(
            StartPlaybackSessionCommand.builder()
                .networkRoute(NetworkRoute.INTERNET)
                .playbackSessionId(UUID.randomUUID())
                .mediaFileId(rig.storeFile(request))
                .identity(viewer)
                .options(request.options().build())
                .capabilityDeclaration(request.declaration())
                .build()));
  }

  private PlaybackSessionSnapshot current(PlaybackSessionSnapshot snapshot) {
    return playback.access(requestFor(snapshot)).orElseThrow();
  }

  private PlaybackSessionRequest requestFor(PlaybackSessionSnapshot snapshot) {
    return PlaybackSessionRequest.builder()
        .playbackSessionId(snapshot.playbackSessionId())
        .identity(viewer)
        .build();
  }

  private void acceptOnlyPgsBurnIn() {
    rig.transcodeExecutor()
        .setTargetEncoders(
            ExecutionTargetId.LOCAL, List.of(libx264(Set.of(VideoEncodeFeature.BURN_IN_PGS))));
  }

  private SwitchPlaybackAudioTrackCommand choosingRendition(
      PlaybackSessionSnapshot snapshot, String name) {
    return audioChange(snapshot).audioRenditionName(name).build();
  }

  private SwitchPlaybackAudioTrackCommand changingAudioTo(
      PlaybackSessionSnapshot snapshot, int audioTrackPosition) {
    return audioChange(snapshot).audioTrackPosition(audioTrackPosition).build();
  }

  private SwitchPlaybackAudioTrackCommand.SwitchPlaybackAudioTrackCommandBuilder audioChange(
      PlaybackSessionSnapshot snapshot) {
    return SwitchPlaybackAudioTrackCommand.builder()
        .playbackSessionId(snapshot.playbackSessionId())
        .streamSessionId(snapshot.currentFormatAttempt().streamSessionId())
        .identity(viewer)
        .position(VIEWER_POSITION);
  }

  private SwitchPlaybackSubtitleTrackCommand switchingTo(
      PlaybackSessionSnapshot snapshot, int position) {
    return switching(snapshot).subtitleTrackPosition(OptionalInt.of(position)).build();
  }

  private SwitchPlaybackSubtitleTrackCommand turningOff(PlaybackSessionSnapshot snapshot) {
    return switching(snapshot).subtitleTrackPosition(OptionalInt.empty()).build();
  }

  private SwitchPlaybackSubtitleTrackCommand.SwitchPlaybackSubtitleTrackCommandBuilder switching(
      PlaybackSessionSnapshot snapshot) {
    return SwitchPlaybackSubtitleTrackCommand.builder()
        .playbackSessionId(snapshot.playbackSessionId())
        .streamSessionId(snapshot.currentFormatAttempt().streamSessionId())
        .identity(viewer)
        .position(VIEWER_POSITION);
  }

  // English stereo AAC, the file's default, at index 1, French at index 2, then each subtitle
  // track from index 3.
  private static SessionRequest.SessionRequestBuilder englishAndFrenchWith(
      StreamInfo.StreamInfoBuilder... subtitleTracks) {
    return englishBeside(french(), subtitleTracks);
  }

  private static SessionRequest.SessionRequestBuilder englishAndAShorterFrenchWith(
      StreamInfo.StreamInfoBuilder... subtitleTracks) {
    return englishBeside(french().endTime(Optional.of(FRENCH_END)), subtitleTracks);
  }

  private static SessionRequest.SessionRequestBuilder englishBeside(
      StreamInfo.StreamInfoBuilder french, StreamInfo.StreamInfoBuilder... subtitleTracks) {
    var tracks =
        Stream.concat(
                Stream.of(english("aac", STEREO).isDefault(true), french),
                Stream.of(subtitleTracks))
            .toList();
    return sessionWith(tracks).declaration(declaring());
  }

  private Outcome<PlaybackSessionSnapshot, AudioTrackSwitchRejection> switchToFrenchTrueHdRendition(
      PlaybackSessionSnapshot playing, Duration position) {
    return playback.switchAudioTrack(
        audioChange(playing).audioRenditionName(FRENCH_TRUE_HD).position(position).build());
  }

  private Outcome<PlaybackSessionSnapshot, AudioTrackSwitchRejection> switchToFrenchCopy(
      PlaybackSessionSnapshot playing, Duration position) {
    return playback.switchAudioTrack(
        audioChange(playing).audioTrackPosition(FRENCH_AUDIO).position(position).build());
  }

  private PlaybackSessionSnapshot playingWithoutAFrameRate() {
    var probe =
        defaultProbeBuilder().duration(Duration.ofSeconds(130)).framerate(OptionalDouble.empty());
    return start(scannedTrueHd(130, 70).probe(probe));
  }

  private SessionRequest.SessionRequestBuilder scannedTrueHd(int videoSeconds, int frenchSeconds) {
    return scannedTracks(videoSeconds, trueHdEndingAt(frenchSeconds), forcedFrenchPgs());
  }

  private static StreamInfo.StreamInfoBuilder trueHdEndingAt(int seconds) {
    return english("truehd", SEVEN_ONE)
        .language(Optional.of("fra"))
        .endTime(Optional.of(Duration.ofSeconds(seconds)));
  }

  private static StreamInfo.StreamInfoBuilder shortFrenchAac() {
    return french().endTime(Optional.of(Duration.ofSeconds(70)));
  }

  private static StreamInfo.StreamInfoBuilder germanAacEndingAt(int seconds) {
    return english("aac", STEREO)
        .language(Optional.of("deu"))
        .endTime(Optional.of(Duration.ofSeconds(seconds)));
  }

  private static StreamInfo.StreamInfoBuilder germanPgs() {
    return subtitleTrack("hdmv_pgs_subtitle").language(Optional.of("deu"));
  }

  private static StreamInfo.StreamInfoBuilder forcedFrenchPgs() {
    return forced("hdmv_pgs_subtitle", "fra");
  }

  private PlaybackSessionSnapshot startWithAacRenditions(StreamInfo.StreamInfoBuilder... tracks) {
    return start(scannedTracks(130, tracks).declaration(declaring(upTo(AudioCodec.AC3, 6))));
  }

  private SessionRequest.SessionRequestBuilder scannedTracks(
      int videoSeconds, StreamInfo.StreamInfoBuilder... others) {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
    var duration = Duration.ofSeconds(130);
    var english = english("ac3", SURROUND).isDefault(true).endTime(Optional.of(duration));
    var tracks = Stream.concat(Stream.of(english), Stream.of(others)).toList();
    return sessionWith(tracks)
        .probe(defaultProbeBuilder().duration(duration))
        .videoEnd(Optional.of(Duration.ofSeconds(videoSeconds)))
        .scannedEnds(true)
        .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.TRUEHD, 8)));
  }

  private static StreamInfo.StreamInfoBuilder french() {
    return english("aac", STEREO).language(Optional.of("fra"));
  }

  private static StreamInfo.StreamInfoBuilder forced(String codec, String language) {
    return subtitleTrack(codec).language(Optional.of(language)).forcedDisposition(true);
  }

  private static StreamInfo.StreamInfoBuilder vobSub() {
    return subtitleTrack("dvd_subtitle");
  }

  private static void assertCopiesWithoutABurnedInTrack(StreamSession session) {
    assertThat(session.getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.StreamCopy.class);
    assertThat(session.getTranscodeDecision().burnedInSubtitle()).isEmpty();
  }

  private static StreamSession readySession(PlaybackSessionSnapshot snapshot) {
    assertThat(snapshot.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    return ((PlaybackFormatAttempt.Ready) snapshot.currentFormatAttempt()).session();
  }
}
