package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferenceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.EVERY_BURN_IN_FORMAT;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.directPlayDeclarationBuilder;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.directPlayableFileWith;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.fileWith;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.libx264;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.subtitleTrack;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.language.LanguagePreference;
import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.BurnedInSubtitle;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.PlannedVideoOutput;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleLayerFormat;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.exceptions.PlaybackSessionClosedException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.StartPlaybackSessionRejection;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SessionRequest;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * ADR 0097: the client may name the subtitle track that a playback session starts on. Its first
 * stream session burns in a named image track or starts on a named extracted text track.
 */
@Tag("UnitTest")
@DisplayName("Starting Subtitle Track Tests")
class StartingSubtitleTrackTest {

  private static final StartPlaybackSessionRejection SUBTITLE_TRACK_NOT_EXTRACTED =
      new StartPlaybackSessionRejection.SubtitleTrackNotExtracted();
  private static final SubtitleRendition ENGLISH_AT_POSITION_0 =
      textTrack(0, "English", "en").build();
  private static final SubtitleRendition FRENCH_AT_POSITION_1 =
      textTrack(1, "French", "fr").trackNumber(1).build();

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

  @BeforeEach
  void setUp() {
    rig.transcodeExecutor()
        .setTargetEncoders(ExecutionTargetId.LOCAL, List.of(libx264(EVERY_BURN_IN_FORMAT)));
  }

  // A text rendition beside the burned-in track would show two subtitles at once.
  @Test
  @DisplayName(
      "Should burn in the named image track from the first stream session when the start names"
          + " it")
  void shouldBurnInTheNamedImageTrackFromTheFirstStreamSessionWhenTheStartNamesIt() {
    preferEnglishSubtitles();
    stored = StreamSessionSubtitles.of(UUID.randomUUID(), List.of(ENGLISH_AT_POSITION_0));

    var started =
        accepted(
            startOn(
                fileWith(subtitleTrack("subrip"), subtitleTrack("hdmv_pgs_subtitle")),
                OptionalInt.of(1)));

    var session = readySession(started);
    assertThat(session.getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.Encode.class);
    assertThat(session.getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(3, ImageSubtitleFormat.PGS));
    assertThat(session.getStartingSubtitleRendition()).isEmpty();
    assertThat(started.formatAttemptCount()).isEqualTo(1);
    assertThat(rig.streamingService().getAllSessions()).containsExactly(session);
  }

  @Test
  @DisplayName(
      "Should start on the named text track when the Profile's languages would start on another")
  void shouldStartOnTheNamedTextTrackWhenTheProfilesLanguagesWouldStartOnAnother() {
    preferEnglishSubtitles();
    storeEnglishAndFrenchTextTracks();

    var started = accepted(startOn(englishAndFrenchTextTracks(), OptionalInt.of(1)));

    var session = readySession(started);
    assertThat(session.getStartingSubtitleRendition()).contains(FRENCH_AT_POSITION_1);
    assertThat(session.getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.StreamCopy.class);
  }

  @Test
  @DisplayName("Should start on the Profile's languages when the start names no subtitle track")
  void shouldStartOnTheProfilesLanguagesWhenTheStartNamesNoSubtitleTrack() {
    preferEnglishSubtitles();
    storeEnglishAndFrenchTextTracks();

    var started = accepted(startOn(englishAndFrenchTextTracks(), OptionalInt.empty()));

    assertThat(readySession(started).getStartingSubtitleRendition())
        .contains(ENGLISH_AT_POSITION_0);
  }

  // The fixture allows two format attempts, so the copy's failure starts the last one.
  @Test
  @DisplayName("Should start the next format attempt on the named text track when the copy fails")
  void shouldStartTheNextFormatAttemptOnTheNamedTextTrackWhenTheCopyFails() {
    preferEnglishSubtitles();
    storeEnglishAndFrenchTextTracks();
    var started = accepted(startOn(englishAndFrenchTextTracks(), OptionalInt.of(1)));

    failTheCopyOf(started);

    var recovered = current(started);
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(readySession(recovered).getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.Encode.class);
    assertThat(readySession(recovered).getStartingSubtitleRendition())
        .contains(FRENCH_AT_POSITION_1);
  }

  @Test
  @DisplayName(
      "Should burn in the named image track instead of the forced track in the audio's language")
  void shouldBurnInTheNamedImageTrackInsteadOfTheForcedTrackInTheAudiosLanguage() {
    preferOnlyForcedSubtitles();

    var started =
        accepted(
            startOn(
                fileWith(forcedEnglish("hdmv_pgs_subtitle"), subtitleTrack("dvd_subtitle")),
                OptionalInt.of(1)));

    assertThat(readySession(started).getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(3, ImageSubtitleFormat.VOBSUB));
  }

  @Test
  @DisplayName(
      "Should copy the video with nothing burned in when the start names a text track and the"
          + " file holds a forced image track in the audio's language")
  void shouldCopyTheVideoWithNothingBurnedInWhenTheStartNamesATextTrackBesideAForcedImageTrack() {
    preferOnlyForcedSubtitles();
    var french = textTrack(1, "French", "fr").build();
    stored = StreamSessionSubtitles.of(UUID.randomUUID(), List.of(french));

    var started =
        accepted(
            startOn(
                fileWith(
                    forcedEnglish("hdmv_pgs_subtitle"),
                    subtitleTrack("subrip").language(Optional.of("fre"))),
                OptionalInt.of(1)));

    var session = readySession(started);
    assertThat(session.getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.StreamCopy.class);
    assertThat(session.getTranscodeDecision().burnedInSubtitle()).isEmpty();
    assertThat(session.getStartingSubtitleRendition()).contains(french);
  }

  // Position 1 lies past the file's one subtitle track.
  @ParameterizedTest
  @ValueSource(ints = {-1, 1})
  @DisplayName(
      "Should refuse the start and leave no session open when the named position holds no"
          + " subtitle track")
  void shouldRefuseTheStartWhenTheNamedPositionHoldsNoSubtitleTrack(int position) {
    var outcome = startOn(fileWith(subtitleTrack("hdmv_pgs_subtitle")), OptionalInt.of(position));

    assertThat(rejectionOf(outcome)).isEqualTo(SUBTITLE_TRACK_NOT_EXTRACTED);
    assertThat(rig.streamingService().getAllSessions()).isEmpty();
    assertThat(playback.activity()).isEmpty();
  }

  // Each close ends the playback session's stream sessions before the first one exists.
  @Test
  @DisplayName(
      "Should leave no session open when the start is refused after its media file closes while its"
          + " first stream session starts")
  void shouldLeaveNoStreamSessionWhenTheStartIsRefusedAfterItsMediaFileCloses() {
    var file = fileWith(subtitleTrack("hdmv_pgs_subtitle"));
    var mediaFileId = rig.storeFile(file.build());
    whileTheNextStreamSessionStarts = () -> playback.closeMediaFiles(Set.of(mediaFileId));

    var outcome = startOn(file, OptionalInt.of(1));

    assertThat(rejectionOf(outcome)).isEqualTo(SUBTITLE_TRACK_NOT_EXTRACTED);
    assertThat(rig.streamingService().getAllSessions()).isEmpty();
    assertThat(playback.activity()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should name the shutdown and leave no session open when the server shuts down while a start"
          + " that names no subtitle track of the file runs")
  void shouldNameTheShutdownAndLeaveNoStreamSessionWhenTheServerShutsDownDuringARefusedStart() {
    var file = fileWith(subtitleTrack("hdmv_pgs_subtitle"));
    var position = OptionalInt.of(1);
    whileTheNextStreamSessionStarts = playback::closeAll;

    assertThatThrownBy(() -> startOn(file, position))
        .isInstanceOf(PlaybackSessionClosedException.class);

    assertThat(rig.streamingService().getAllSessions()).isEmpty();
    assertThat(playback.activity()).isEmpty();
  }

  // Only the forced-track rule refuses direct play here, and it applies only when the start names
  // no track.
  @Test
  @DisplayName(
      "Should direct-play the file when the start names a PGS track that the subtitle layer draws"
          + " beside a forced VobSub track in the audio's language")
  void shouldDirectPlayTheFileWhenTheStartNamesADrawnPgsTrackBesideAForcedVobSubTrack() {
    preferOnlyForcedSubtitles();

    var started =
        accepted(
            startOn(
                directPlayableFileWith(
                        forcedEnglish("dvd_subtitle"), subtitleTrack("hdmv_pgs_subtitle"))
                    .declaration(
                        directPlayDeclarationBuilder()
                            .subtitleLayerFormats(List.of(SubtitleLayerFormat.PGS))
                            .build()),
                OptionalInt.of(1)));

    assertThat(readySession(started).getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
  }

  @Test
  @DisplayName(
      "Should refuse the start and leave no session open when no stored extraction holds the"
          + " named text track")
  void shouldRefuseTheStartWhenNoStoredExtractionHoldsTheNamedTextTrack() {
    var outcome = startOn(fileWith(subtitleTrack("subrip")), OptionalInt.of(0));

    assertThat(rejectionOf(outcome)).isEqualTo(SUBTITLE_TRACK_NOT_EXTRACTED);
    assertThat(rig.streamingService().getAllSessions()).isEmpty();
    assertThat(playback.activity()).isEmpty();
  }

  // ADR 0045 counts a subtitle that the client's layer draws as covered for direct play.
  @Test
  @DisplayName(
      "Should direct-play the file when the start names a PGS track that the subtitle layer draws")
  void shouldDirectPlayTheFileWhenTheStartNamesAPgsTrackThatTheSubtitleLayerDraws() {
    var started =
        accepted(
            startOn(
                directPlayableFileWith(subtitleTrack("hdmv_pgs_subtitle"))
                    .declaration(
                        directPlayDeclarationBuilder()
                            .subtitleLayerFormats(List.of(SubtitleLayerFormat.PGS))
                            .build()),
                OptionalInt.of(0)));

    assertThat(readySession(started).getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
  }

  @Test
  @DisplayName(
      "Should burn in the named image track over HLS when the file could direct-play without it")
  void shouldBurnInTheNamedImageTrackOverHlsWhenTheFileCouldDirectPlayWithoutIt() {
    var started =
        accepted(
            startOn(directPlayableFileWith(subtitleTrack("hdmv_pgs_subtitle")), OptionalInt.of(0)));

    var session = readySession(started);
    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(session.getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(2, ImageSubtitleFormat.PGS));
    assertThat(session.getTranscodeDecision().reasons())
        .contains(DecisionReason.IMAGE_SUBTITLE_BURNED_IN);
  }

  // Direct play draws no text track, so the rendition needs HLS.
  @Test
  @DisplayName(
      "Should start on the named text track over HLS when the file could direct-play without it")
  void shouldStartOnTheNamedTextTrackOverHlsWhenTheFileCouldDirectPlayWithoutIt() {
    stored = StreamSessionSubtitles.of(UUID.randomUUID(), List.of(ENGLISH_AT_POSITION_0));

    var started =
        accepted(startOn(directPlayableFileWith(subtitleTrack("subrip")), OptionalInt.of(0)));

    var session = readySession(started);
    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(session.getStartingSubtitleRendition()).contains(ENGLISH_AT_POSITION_0);
    assertThat(session.getTranscodeDecision().reasons())
        .contains(DecisionReason.DIRECT_PLAY_SUBTITLE_TRACK_NOT_DRAWN);
  }

  private void preferEnglishSubtitles() {
    preference =
        noLanguagePreferenceBuilder()
            .subtitleLanguage(Optional.of(Language.EN))
            .subtitleLanguages(List.of(Language.EN))
            .subtitleMode(SubtitlePreferenceMode.ALWAYS)
            .build();
  }

  private void preferOnlyForcedSubtitles() {
    preference = noLanguagePreferenceBuilder().subtitleMode(SubtitlePreferenceMode.FORCED).build();
  }

  private void storeEnglishAndFrenchTextTracks() {
    stored =
        StreamSessionSubtitles.of(
            UUID.randomUUID(), List.of(ENGLISH_AT_POSITION_0, FRENCH_AT_POSITION_1));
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

  private Outcome<PlaybackSessionSnapshot, StartPlaybackSessionRejection> startOn(
      SessionRequest.SessionRequestBuilder file, OptionalInt subtitleTrackPosition) {
    var request = file.build();
    return playback.start(
        StartPlaybackSessionCommand.builder()
            .networkRoute(NetworkRoute.INTERNET)
            .playbackSessionId(UUID.randomUUID())
            .mediaFileId(rig.storeFile(request))
            .identity(viewer)
            .options(request.options().build())
            .capabilityDeclaration(request.declaration())
            .subtitleTrackPosition(subtitleTrackPosition)
            .build());
  }

  private PlaybackSessionSnapshot current(PlaybackSessionSnapshot snapshot) {
    return playback
        .access(
            PlaybackSessionRequest.builder()
                .playbackSessionId(snapshot.playbackSessionId())
                .identity(viewer)
                .build())
        .orElseThrow();
  }

  private static SessionRequest.SessionRequestBuilder englishAndFrenchTextTracks() {
    return fileWith(subtitleTrack("subrip"), subtitleTrack("subrip").language(Optional.of("fre")));
  }

  private static StreamInfo.StreamInfoBuilder forcedEnglish(String codec) {
    return subtitleTrack(codec).forcedDisposition(true);
  }

  private static SubtitleRendition.SubtitleRenditionBuilder textTrack(
      int position, String name, String languageTag) {
    return SubtitleRendition.builder()
        .trackNumber(0)
        .position(position)
        .name(new RenditionName(name, Set.of()))
        .languageTag(Optional.of(languageTag));
  }

  private static StreamSession readySession(PlaybackSessionSnapshot snapshot) {
    assertThat(snapshot.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    return ((PlaybackFormatAttempt.Ready) snapshot.currentFormatAttempt()).session();
  }
}
