package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferenceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.services.streaming.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.AudioSessionRig.sessionWith;
import static com.streamarr.server.services.streaming.ImageSubtitleSessions.EVERY_BURN_IN_FORMAT;
import static com.streamarr.server.services.streaming.ImageSubtitleSessions.directPlayableFileWith;
import static com.streamarr.server.services.streaming.ImageSubtitleSessions.fileWith;
import static com.streamarr.server.services.streaming.ImageSubtitleSessions.libx264;
import static com.streamarr.server.services.streaming.ImageSubtitleSessions.subtitleTrack;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.language.LanguagePreference;
import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.domain.streaming.BurnedInSubtitle;
import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import com.streamarr.server.domain.streaming.PlannedVideoOutput;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.AudioSessionRig.SessionRequest;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * ADR 0097: unless the subtitle mode is OFF, a stream session that plays no subtitle track burns in
 * the forced image track in its audio's language, as a client shows a forced text track.
 */
@Tag("UnitTest")
@DisplayName("Forced Image Subtitle Tests")
class ForcedImageSubtitleTest {

  private static final Duration VIEWER_POSITION = Duration.ofSeconds(90);
  private static final BurnedInSubtitle PGS_AT_INDEX_2 =
      new BurnedInSubtitle(2, ImageSubtitleFormat.PGS);

  private StreamSessionSubtitles stored = StreamSessionSubtitles.none();
  private LanguagePreference preference = noLanguagePreferenceBuilder().build();
  private final AudioSessionRig rig = new AudioSessionRig((_, _) -> preference, (_, _) -> stored);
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
    assertThat(replacement.getSessionId()).isNotEqualTo(readySession(chosen).getSessionId());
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

  private PlaybackSessionSnapshot start(SessionRequest.SessionRequestBuilder file) {
    var request = file.build();
    return accepted(
        playback.start(
            StartPlaybackSessionCommand.builder()
                .mediaFileId(rig.storeFile(request))
                .identity(viewer)
                .options(request.options().build())
                .capabilityDeclaration(request.declaration())
                .build()));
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
    var tracks =
        Stream.concat(
                Stream.of(
                    english("aac", STEREO).isDefault(true),
                    english("aac", STEREO).language(Optional.of("fra"))),
                Stream.of(subtitleTracks))
            .toList();
    return sessionWith(tracks).declaration(declaring());
  }

  private static StreamInfo.StreamInfoBuilder forced(String codec, String language) {
    return subtitleTrack(codec).language(Optional.of(language)).isForced(true);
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
