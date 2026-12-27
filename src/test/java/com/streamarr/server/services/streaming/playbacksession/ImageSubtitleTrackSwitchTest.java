package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferenceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.endBySweep;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.EVERY_BURN_IN_FORMAT;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.declaringALayerThatDraws;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.directPlayDeclarationBuilder;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.directPlayableFileWith;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.dolbyVisionFileWith;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.fileWith;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.libx264;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.nvenc;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.subtitleTrack;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.language.LanguagePreference;
import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.BurnedInSubtitle;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.PlannedVideoOutput;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.SubtitleLayerFormat;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SessionRequest;
import java.time.Duration;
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
import org.junit.jupiter.params.provider.EnumSource;

/**
 * ADR 0097: the viewer's switch to an image subtitle track replaces the stream session with one
 * that burns the track into the video, and a switch away from it replaces it with one that burns in
 * nothing.
 */
@Tag("UnitTest")
@DisplayName("Image Subtitle Track Switch Tests")
class ImageSubtitleTrackSwitchTest {

  private static final Duration VIEWER_POSITION = Duration.ofSeconds(90);
  private static final Duration END_AFTER_THE_VIEWER = Duration.ofSeconds(120);
  private static final BurnedInSubtitle PGS_AT_INDEX_2 =
      new BurnedInSubtitle(2, ImageSubtitleFormat.PGS);
  private static final SubtitleTrackSwitchRejection REFUSED_FOR_NO_ELIGIBLE_VIDEO_FORMAT =
      new SubtitleTrackSwitchRejection.StreamSessionRefused(
          new CreateStreamSessionRejection.NoEligibleVideoFormat());
  private static final SubtitleRendition ENGLISH_AT_POSITION_0 =
      SubtitleRendition.builder()
          .trackNumber(0)
          .position(0)
          .name(new RenditionName("English", Set.of()))
          .languageTag(Optional.of("en"))
          .build();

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

  @Test
  @DisplayName("Should list the file's image tracks when the playback session starts")
  void shouldListTheFilesImageTracksWhenThePlaybackSessionStarts() {
    var copy =
        start(
            fileWith(
                subtitleTrack("subrip"),
                subtitleTrack("hdmv_pgs_subtitle"),
                subtitleTrack("dvd_subtitle")));

    assertThat(copy.imageSubtitleTracks())
        .extracting(
            ImageSubtitleTrack::position, ImageSubtitleTrack::name, ImageSubtitleTrack::format)
        .containsExactly(
            tuple(1, "English · PGS", ImageSubtitleFormat.PGS),
            tuple(2, "English · VobSub", ImageSubtitleFormat.VOBSUB));
  }

  @Test
  @DisplayName(
      "Should replace the copy with an encode that burns in the track at the viewer's position"
          + " when the viewer switches to an image track")
  void shouldReplaceTheCopyWithAnEncodeThatBurnsInTheTrackWhenTheViewerSwitchesToAnImageTrack() {
    var copy = start(fileWith(subtitleTrack("hdmv_pgs_subtitle")));

    var switched = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));

    var replacement = readySession(switched);
    assertThat(readySession(copy).getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.StreamCopy.class);
    assertThat(replacement.getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.Encode.class);
    assertThat(replacement.getTranscodeDecision().burnedInSubtitle()).contains(PGS_AT_INDEX_2);
    assertThat(replacement.getStartPosition()).contains(VIEWER_POSITION);
    assertThat(switched.formatAttemptCount()).isEqualTo(1);
    assertThat(rig.streamingService().getAllSessions()).containsExactly(replacement);
  }

  // The encode leaves the copy's output, so the copy's failure cannot fail it too.
  @Test
  @DisplayName(
      "Should keep the burn-in encode without spending a format attempt when the worker fails the"
          + " replaced copy while the encode starts")
  void shouldKeepTheBurnInEncodeWhenTheWorkerFailsTheReplacedCopyWhileTheEncodeStarts() {
    var copy = start(fileWith(subtitleTrack("hdmv_pgs_subtitle")));
    whileTheNextStreamSessionStarts = () -> failTheCopyOf(copy);

    var switched = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));

    var encode = readySession(switched);
    assertThat(encode.getTranscodeDecision().burnedInSubtitle()).contains(PGS_AT_INDEX_2);
    assertThat(switched.formatAttemptCount()).isEqualTo(1);
    assertThat(switched.formatChange()).isEmpty();
    assertThat(rig.streamingService().getAllSessions()).containsExactly(encode);
  }

  // The copy failed before the encode replaced it, so no later stream session may copy again.
  @Test
  @DisplayName(
      "Should encode without a burned-in track and spend no format attempt when the viewer turns"
          + " subtitles off after the worker failed the replaced copy while the encode started")
  void shouldEncodeWithoutABurnedInTrackWhenSubtitlesTurnOffAfterTheReplacedCopyFailedMeanwhile() {
    var copy = start(fileWith(subtitleTrack("hdmv_pgs_subtitle")));
    whileTheNextStreamSessionStarts = () -> failTheCopyOf(copy);
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));

    var off = accepted(switcher.switchSubtitleTrack(turningOff(burnedIn)));

    var replacement = readySession(off);
    assertThat(replacement.getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.Encode.class);
    assertThat(replacement.getTranscodeDecision().burnedInSubtitle()).isEmpty();
    assertThat(off.formatAttemptCount()).isEqualTo(1);
  }

  @ParameterizedTest
  @EnumSource(LateCopyFailure.class)
  @DisplayName(
      "Should encode with subtitles off when the replaced copy failed after the track switch"
          + " completed")
  void shouldEncodeWithSubtitlesOffWhenTheReplacedCopyFailedAfterTheTrackSwitchCompleted(
      LateCopyFailure failure) {
    var copy = start(fileWith(subtitleTrack("hdmv_pgs_subtitle")));
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));
    report(failure, copy);

    var off = accepted(switcher.switchSubtitleTrack(turningOff(current(burnedIn))));

    assertThat(readySession(off).getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.Encode.class);
    assertThat(off.formatAttemptCount()).isEqualTo(1);
  }

  @ParameterizedTest
  @EnumSource(LateCopyFailure.class)
  @DisplayName(
      "Should keep the burned-in encode and spend no format attempt when the replaced copy fails"
          + " after the track switch completed")
  void shouldKeepTheBurnedInEncodeWhenTheReplacedCopyFailsAfterTheTrackSwitchCompleted(
      LateCopyFailure failure) {
    var copy = start(fileWith(subtitleTrack("hdmv_pgs_subtitle")));
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));

    report(failure, copy);

    var after = current(burnedIn);
    assertThat(after.currentFormatAttempt().streamSessionId())
        .isEqualTo(burnedIn.currentFormatAttempt().streamSessionId());
    assertThat(after.formatAttemptCount()).isEqualTo(1);
    assertThat(rig.streamingService().getAllSessions()).containsExactly(readySession(burnedIn));
  }

  @Test
  @DisplayName(
      "Should keep playing when the stream session that a completed track switch replaced closes")
  void shouldKeepPlayingWhenTheStreamSessionThatACompletedTrackSwitchReplacedCloses() {
    var copy = start(fileWith(subtitleTrack("hdmv_pgs_subtitle")));
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));

    endBySweep(rig.streamingService(), playback, readySession(copy));

    assertThat(current(burnedIn).currentFormatAttempt().streamSessionId())
        .isEqualTo(burnedIn.currentFormatAttempt().streamSessionId());
  }

  // ADR 0052 puts the copy with Dolby Vision stripped before the encode.
  @Test
  @DisplayName(
      "Should copy with Dolby Vision stripped when the viewer turns subtitles off after the client"
          + " rejected the Dolby Vision copy during a switch to a burned-in subtitle")
  void
      shouldCopyWithDolbyVisionStrippedWhenTheDolbyVisionCopyFailedDuringASwitchToABurnedInSubtitle() {
    aWorkerCopiesDolbyVision();
    var dolbyVisionCopy = start(dolbyVisionFileWith(subtitleTrack("hdmv_pgs_subtitle")));
    whileTheNextStreamSessionStarts = () -> reportADecodeErrorOf(dolbyVisionCopy);
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(dolbyVisionCopy, 0)));

    var off = accepted(switcher.switchSubtitleTrack(turningOff(burnedIn)));

    assertThat(readySession(dolbyVisionCopy).getTranscodeDecision().plannedVideoOutput())
        .isInstanceOfSatisfying(
            PlannedVideoOutput.StreamCopy.class,
            copy -> assertThat(copy.dolbyVisionOutput()).isPresent());
    assertThat(readySession(burnedIn).getTranscodeDecision().burnedInSubtitle())
        .contains(PGS_AT_INDEX_2);
    assertThat(readySession(off).getTranscodeDecision().plannedVideoOutput())
        .isInstanceOfSatisfying(
            PlannedVideoOutput.StreamCopy.class,
            copy ->
                assertThat(copy.bitstreamRewrites()).contains(BitstreamRewrite.STRIP_DOLBY_VISION));
    assertThat(off.formatAttemptCount()).isEqualTo(1);
  }

  // The copy's hardware encoder failure names no output that failed, so the copy stays possible.
  @Test
  @DisplayName(
      "Should copy the video again when the viewer turns subtitles off after a failure that the"
          + " playback session ignores named the replaced copy")
  void shouldCopyAgainWithSubtitlesOffWhenAnIgnoredFailureNamedTheReplacedCopy() {
    var copy = start(fileWith(subtitleTrack("hdmv_pgs_subtitle")));
    whileTheNextStreamSessionStarts = () -> failTheHardwareEncoderOf(copy);
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));

    var off = accepted(switcher.switchSubtitleTrack(turningOff(burnedIn)));

    assertThat(readySession(off).getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.StreamCopy.class);
    assertThat(off.formatAttemptCount()).isEqualTo(1);
  }

  // ADR 0044: a failed hardware encoder narrows only where its codec family encodes, never the
  // copy.
  @Test
  @DisplayName(
      "Should copy the video again when the viewer turns subtitles off after the burn-in encode"
          + " continued on a software encoder")
  void shouldCopyAgainWithSubtitlesOffAfterTheBurnInEncodeContinuedOnASoftwareEncoder() {
    rig.transcodeExecutor()
        .setTargetEncoders(ExecutionTargetId.LOCAL, List.of(nvenc(EVERY_BURN_IN_FORMAT)));
    rig.transcodeExecutor()
        .setTargetSoftwareEncoders(ExecutionTargetId.LOCAL, List.of(libx264(EVERY_BURN_IN_FORMAT)));
    var copy = start(fileWith(subtitleTrack("hdmv_pgs_subtitle")));
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));
    failTheHardwareEncoderOf(burnedIn);
    var continued = current(burnedIn);

    var off = accepted(switcher.switchSubtitleTrack(turningOff(continued)));

    assertThat(continued.decisions().getLast().reasons())
        .contains(DecisionReason.HARDWARE_ENCODER_FAILED);
    assertThat(readySession(off).getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.StreamCopy.class);
    assertThat(off.formatAttemptCount()).isEqualTo(1);
  }

  // Direct play failed while the encode replaced it, which leaves later stream sessions free to
  // copy.
  @Test
  @DisplayName(
      "Should copy the video over HLS when the viewer turns subtitles off after the client reported"
          + " that the replaced direct play failed while the encode started")
  void shouldCopyOverHlsWhenSubtitlesTurnOffAfterTheReplacedDirectPlayFailedMeanwhile() {
    var directPlay = start(directPlayableFileWith(subtitleTrack("hdmv_pgs_subtitle")));
    whileTheNextStreamSessionStarts = () -> reportADecodeErrorOf(directPlay);
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(directPlay, 0)));

    var off = accepted(switcher.switchSubtitleTrack(turningOff(burnedIn)));

    assertThat(readySession(burnedIn).getTranscodeDecision().burnedInSubtitle())
        .contains(PGS_AT_INDEX_2);
    assertThat(readySession(off).getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(readySession(off).getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.StreamCopy.class);
  }

  // The failure counts against the choice that direct play had, not against the encode's.
  @Test
  @DisplayName(
      "Should copy the video over HLS when the viewer turns subtitles off after the client reported"
          + " that the replaced direct play failed once the encode played")
  void shouldCopyOverHlsWhenSubtitlesTurnOffAfterTheReplacedDirectPlayFailedOnceTheEncodePlayed() {
    var directPlay = start(directPlayableFileWith(subtitleTrack("hdmv_pgs_subtitle")));
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(directPlay, 0)));
    reportADecodeErrorOf(directPlay);

    var off = accepted(switcher.switchSubtitleTrack(turningOff(burnedIn)));

    assertThat(readySession(off).getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(readySession(off).getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.StreamCopy.class);
  }

  // A worker copies far ahead of the viewer, so the end is known long before playback reaches it.
  @Test
  @DisplayName(
      "Should burn in the chosen track at the viewer's position when the viewer switches to it"
          + " before the end that the copy already found")
  void shouldBurnInTheChosenTrackWhenTheViewerSwitchesToItBeforeTheEndThatTheCopyAlreadyFound() {
    var copy = start(fileWith(subtitleTrack("hdmv_pgs_subtitle")));
    readySession(copy).tryMarkShortCopy(new ShortCopy(19, END_AFTER_THE_VIEWER, true));

    var switched = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));

    assertThat(readySession(switched).getTranscodeDecision().burnedInSubtitle())
        .contains(PGS_AT_INDEX_2);
    assertThat(readySession(switched).getStartPosition()).contains(VIEWER_POSITION);
  }

  // Every source stream ended there, so the encode has nothing to draw the subtitle on after it.
  @Test
  @DisplayName(
      "Should end the replacement where the copy ended when the viewer switches to an image track"
          + " before that end")
  void shouldEndTheReplacementWhereTheCopyEndedWhenTheViewerSwitchesToAnImageTrackBeforeThatEnd() {
    var copy = start(fileWith(subtitleTrack("hdmv_pgs_subtitle")));
    readySession(copy).tryMarkShortCopy(new ShortCopy(19, END_AFTER_THE_VIEWER, true));

    var switched = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));

    assertThat(readySession(copy).getMediaEnd()).isGreaterThan(END_AFTER_THE_VIEWER);
    assertThat(readySession(switched).getMediaEnd()).isEqualTo(END_AFTER_THE_VIEWER);
  }

  @Test
  @DisplayName("Should burn in the listed track when the viewer switches to the track's position")
  void shouldBurnInTheListedTrackWhenTheViewerSwitchesToTheTracksPosition() {
    var copy =
        start(
            fileWith(
                subtitleTrack("subrip"),
                subtitleTrack("hdmv_pgs_subtitle"),
                subtitleTrack("dvd_subtitle")));
    var vobSub = copy.imageSubtitleTracks().getLast();

    var switched = accepted(switcher.switchSubtitleTrack(switchingTo(copy, vobSub.position())));

    assertThat(readySession(switched).getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(4, ImageSubtitleFormat.VOBSUB));
  }

  // Direct play sends the file as it is. Original that reaches an encode plays it in Auto (ADR
  // 0052), and the change tells the viewer why.
  @Test
  @DisplayName(
      "Should move from direct play to an encode over HLS in Auto when the viewer switches to an"
          + " image track")
  void shouldMoveFromDirectPlayToAnEncodeOverHlsInAutoWhenTheViewerSwitchesToAnImageTrack() {
    var directPlay = start(directPlayableFileWith(subtitleTrack("hdmv_pgs_subtitle")));

    var switched = accepted(switcher.switchSubtitleTrack(switchingTo(directPlay, 0)));

    assertThat(readySession(directPlay).getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(readySession(switched).getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(readySession(switched).getTranscodeDecision().burnedInSubtitle())
        .contains(PGS_AT_INDEX_2);
    assertThat(switched.requestedChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(switched.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(switched.formatChange()).contains(PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED);
    assertThat(switched.decisions().getLast().reasons())
        .containsOnlyOnce(DecisionReason.IMAGE_SUBTITLE_BURNED_IN)
        .doesNotContain(DecisionReason.DIRECT_PLAY_SUBTITLE_TRACK_NOT_DRAWN);
  }

  @Test
  @DisplayName("Should name no format change when the viewer switches to an image track in Auto")
  void shouldNameNoFormatChangeWhenTheViewerSwitchesToAnImageTrackInAuto() {
    var copy = start(fileWith(subtitleTrack("hdmv_pgs_subtitle")));

    var switched = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));

    assertThat(readySession(switched).getTranscodeDecision().burnedInSubtitle())
        .contains(PGS_AT_INDEX_2);
    assertThat(switched.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(switched.formatChange()).isEmpty();
  }

  @Test
  @DisplayName("Should keep the stream session when it already burns in the chosen image track")
  void shouldKeepTheStreamSessionWhenItAlreadyBurnsInTheChosenImageTrack() {
    var copy = start(fileWith(subtitleTrack("hdmv_pgs_subtitle")));
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));

    var kept = accepted(switcher.switchSubtitleTrack(switchingTo(burnedIn, 0)));

    assertThat(kept.currentFormatAttempt()).isEqualTo(burnedIn.currentFormatAttempt());
    assertThat(kept.decisions()).isEqualTo(burnedIn.decisions());
    assertThat(rig.streamingService().getAllSessions()).containsExactly(readySession(burnedIn));
  }

  // The encode that plays ends before its replacement, an encode too, starts.
  @Test
  @DisplayName(
      "Should burn in the next track when the viewer switches from one burned-in image track to"
          + " another")
  void shouldBurnInTheNextTrackWhenTheViewerSwitchesFromOneBurnedInImageTrackToAnother() {
    var copy = start(fileWith(subtitleTrack("hdmv_pgs_subtitle"), subtitleTrack("dvb_subtitle")));
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));

    var next = accepted(switcher.switchSubtitleTrack(switchingTo(burnedIn, 1)));

    assertThat(readySession(next).getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(3, ImageSubtitleFormat.DVB));
    assertThat(readySession(next).getStartPosition()).contains(VIEWER_POSITION);
    assertThat(next.formatAttemptCount()).isEqualTo(1);
    assertThat(rig.streamingService().getAllSessions()).containsExactly(readySession(next));
  }

  @Test
  @DisplayName(
      "Should refuse the switch and play the copy on when no worker burns in the image track's"
          + " format")
  void shouldRefuseTheSwitchAndPlayTheCopyOnWhenNoWorkerBurnsInTheImageTracksFormat() {
    rig.transcodeExecutor()
        .setTargetEncoders(
            ExecutionTargetId.LOCAL, List.of(libx264(Set.of(VideoEncodeFeature.BURN_IN_PGS))));
    var copy = start(fileWith(subtitleTrack("dvd_subtitle")));

    var outcome = switcher.switchSubtitleTrack(switchingTo(copy, 0));

    assertThat(rejectionOf(outcome)).isEqualTo(REFUSED_FOR_NO_ELIGIBLE_VIDEO_FORMAT);
    assertThat(current(copy).currentFormatAttempt()).isEqualTo(copy.currentFormatAttempt());
    assertThat(rig.streamingService().getAllSessions()).containsExactly(readySession(copy));
  }

  // The encode ended to make room, so the earlier track plays again in a new stream session.
  @Test
  @DisplayName(
      "Should burn in the earlier track again when no worker burns in the format of the image"
          + " track that the viewer switches to next")
  void shouldBurnInTheEarlierTrackAgainWhenNoWorkerBurnsInTheFormatOfTheNextImageTrack() {
    rig.transcodeExecutor()
        .setTargetEncoders(
            ExecutionTargetId.LOCAL, List.of(libx264(Set.of(VideoEncodeFeature.BURN_IN_PGS))));
    var copy = start(fileWith(subtitleTrack("hdmv_pgs_subtitle"), subtitleTrack("dvb_subtitle")));
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));

    var outcome = switcher.switchSubtitleTrack(switchingTo(burnedIn, 1));

    assertThat(rejectionOf(outcome)).isEqualTo(REFUSED_FOR_NO_ELIGIBLE_VIDEO_FORMAT);
    var restored = readySession(current(copy));
    assertThat(restored.getStreamSessionId())
        .isNotEqualTo(readySession(burnedIn).getStreamSessionId());
    assertThat(restored.getTranscodeDecision().burnedInSubtitle()).contains(PGS_AT_INDEX_2);
    assertThat(restored.getStartPosition()).contains(VIEWER_POSITION);
  }

  // A text rendition beside the burned-in track would show two subtitles at once.
  @Test
  @DisplayName(
      "Should start no text rendition when the viewer switches to an image track although the"
          + " Profile's languages would start one")
  void shouldStartNoTextRenditionWhenTheViewerSwitchesToAnImageTrack() {
    preferEnglishSubtitles();
    stored = StreamSessionSubtitles.of(UUID.randomUUID(), List.of(ENGLISH_AT_POSITION_0));
    var copy = start(fileWith(subtitleTrack("subrip"), subtitleTrack("hdmv_pgs_subtitle")));

    var switched = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 1)));

    assertThat(readySession(copy).getStartingSubtitleRendition()).contains(ENGLISH_AT_POSITION_0);
    assertThat(readySession(switched).getStartingSubtitleRendition()).isEmpty();
    assertThat(readySession(switched).getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(3, ImageSubtitleFormat.PGS));
  }

  @Test
  @DisplayName(
      "Should copy the video again when the viewer turns subtitles off during a burned-in session")
  void shouldCopyTheVideoAgainWhenTheViewerTurnsSubtitlesOffDuringABurnedInSession() {
    var copy = start(fileWith(subtitleTrack("hdmv_pgs_subtitle")));
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));

    var off = accepted(switcher.switchSubtitleTrack(turningOff(burnedIn)));

    var replacement = readySession(off);
    assertThat(replacement.getStreamSessionId())
        .isNotEqualTo(readySession(burnedIn).getStreamSessionId());
    assertThat(replacement.getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.StreamCopy.class);
    assertThat(replacement.getTranscodeDecision().burnedInSubtitle()).isEmpty();
    assertThat(replacement.getStartPosition()).contains(VIEWER_POSITION);
    assertThat(off.formatAttemptCount()).isEqualTo(1);
    assertThat(rig.streamingService().getAllSessions()).containsExactly(replacement);
  }

  // The worker burns the track in only in SDR, and the copy keeps the source's PQ base (ADR 0106).
  @Test
  @DisplayName(
      "Should take back HDR_NOT_KEPT when the viewer turns a burned-in track off and the HDR copy"
          + " plays again")
  void shouldTakeBackHdrNotKeptWhenTheViewerTurnsABurnedInTrackOffAndTheHdrCopyPlaysAgain() {
    aWorkerCopiesDolbyVision();
    var copy = start(dolbyVisionFileWith(subtitleTrack("hdmv_pgs_subtitle")));
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));

    var off = accepted(switcher.switchSubtitleTrack(turningOff(burnedIn)));

    assertThat(readySession(copy).getVideoRange()).isEqualTo(VideoRange.PQ);
    assertThat(readySession(burnedIn).getVideoRange()).isEqualTo(VideoRange.SDR);
    assertThat(burnedIn.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(readySession(off).getVideoRange()).isEqualTo(VideoRange.PQ);
    assertThat(off.formatChange()).isEmpty();
  }

  // Original that reached an encode stays in Auto, and the viewer still sees why (ADR 0106).
  @Test
  @DisplayName(
      "Should keep SUBTITLE_TRACK_SWITCHED when the viewer turns a burned-in track off and the HDR"
          + " copy plays again")
  void shouldKeepSubtitleTrackSwitchedWhenTheViewerTurnsABurnedInTrackOffAndTheHdrCopyPlays() {
    aWorkerCopiesDolbyVision();
    var copy =
        start(
            dolbyVisionFileWith(subtitleTrack("hdmv_pgs_subtitle"))
                .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL)));
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));

    var off = accepted(switcher.switchSubtitleTrack(turningOff(burnedIn)));

    assertThat(readySession(burnedIn).getVideoRange()).isEqualTo(VideoRange.SDR);
    assertThat(readySession(off).getVideoRange()).isEqualTo(VideoRange.PQ);
    assertThat(off.formatChange()).contains(PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED);
  }

  // The burned-in stream session serves the stored text track as a rendition, but it would go on
  // drawing the image track into the picture.
  @Test
  @DisplayName(
      "Should burn in nothing and start on the text track when the viewer switches from a"
          + " burned-in track to a text track that the stream session serves")
  void shouldBurnInNothingAndStartOnTheTextTrackWhenTheViewerSwitchesToAServedTextTrack() {
    stored = StreamSessionSubtitles.of(UUID.randomUUID(), List.of(ENGLISH_AT_POSITION_0));
    var copy = start(fileWith(subtitleTrack("subrip"), subtitleTrack("hdmv_pgs_subtitle")));
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 1)));

    var text = accepted(switcher.switchSubtitleTrack(switchingTo(burnedIn, 0)));

    var replacement = readySession(text);
    assertThat(readySession(burnedIn).getSubtitles().renditions())
        .containsExactly(ENGLISH_AT_POSITION_0);
    assertThat(replacement.getStreamSessionId())
        .isNotEqualTo(readySession(burnedIn).getStreamSessionId());
    assertThat(replacement.getTranscodeDecision().burnedInSubtitle()).isEmpty();
    assertThat(replacement.getStartingSubtitleRendition()).contains(ENGLISH_AT_POSITION_0);
  }

  // Only the first format attempt may direct-play (ADR 0045), and Original that reached an encode
  // stays in Auto (ADR 0052).
  @Test
  @DisplayName(
      "Should copy the video over HLS in Auto when the viewer turns subtitles off after a switch"
          + " from direct play")
  void shouldCopyTheVideoOverHlsInAutoWhenTheViewerTurnsSubtitlesOffAfterASwitchFromDirectPlay() {
    var directPlay = start(directPlayableFileWith(subtitleTrack("hdmv_pgs_subtitle")));
    var burnedIn = accepted(switcher.switchSubtitleTrack(switchingTo(directPlay, 0)));

    var off = accepted(switcher.switchSubtitleTrack(turningOff(burnedIn)));

    assertThat(readySession(off).getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(readySession(off).getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.StreamCopy.class);
    assertThat(off.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(off.formatChange()).contains(PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED);
  }

  // ADR 0097: the server never burns in a track that the client's subtitle layer draws.
  @Test
  @DisplayName(
      "Should keep the copy when the viewer switches to a PGS track that the subtitle layer draws")
  void shouldKeepTheCopyWhenTheViewerSwitchesToAPgsTrackThatTheSubtitleLayerDraws() {
    var copy =
        start(
            fileWith(subtitleTrack("hdmv_pgs_subtitle"))
                .declaration(declaringALayerThatDraws(SubtitleLayerFormat.PGS)));
    var startedJobs = rig.transcodeExecutor().getStartedRequests().size();

    var kept = accepted(switcher.switchSubtitleTrack(switchingTo(copy, 0)));

    assertThat(kept.currentFormatAttempt()).isEqualTo(copy.currentFormatAttempt());
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(startedJobs);
  }

  // ADR 0045 counts a subtitle that the client's layer draws as covered for direct play.
  @Test
  @DisplayName(
      "Should keep direct play when the viewer switches to a PGS track that the subtitle layer"
          + " draws")
  void shouldKeepDirectPlayWhenTheViewerSwitchesToAPgsTrackThatTheSubtitleLayerDraws() {
    var directPlay =
        start(
            directPlayableFileWith(subtitleTrack("hdmv_pgs_subtitle"))
                .declaration(
                    directPlayDeclarationBuilder()
                        .subtitleLayerFormats(List.of(SubtitleLayerFormat.PGS))
                        .build()));

    var kept = accepted(switcher.switchSubtitleTrack(switchingTo(directPlay, 0)));

    assertThat(kept.currentFormatAttempt()).isEqualTo(directPlay.currentFormatAttempt());
    assertThat(readySession(kept).getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
  }

  @Test
  @DisplayName(
      "Should copy the video with nothing burned in when the viewer switches from a burned-in"
          + " forced VobSub track to a PGS track that the subtitle layer draws")
  void
      shouldCopyTheVideoWhenTheViewerSwitchesFromABurnedInVobSubTrackToAPgsTrackThatTheLayerDraws() {
    var vobSub =
        start(
            fileWith(
                    subtitleTrack("dvd_subtitle").forcedDisposition(true),
                    subtitleTrack("hdmv_pgs_subtitle"))
                .declaration(declaringALayerThatDraws(SubtitleLayerFormat.PGS)));
    assertThat(readySession(vobSub).getTranscodeDecision().burnedInSubtitle())
        .contains(new BurnedInSubtitle(2, ImageSubtitleFormat.VOBSUB));

    var switched = accepted(switcher.switchSubtitleTrack(switchingTo(vobSub, 1)));

    var replacement = readySession(switched);
    assertThat(replacement.getTranscodeDecision().plannedVideoOutput())
        .isInstanceOf(PlannedVideoOutput.StreamCopy.class);
    assertThat(replacement.getTranscodeDecision().burnedInSubtitle()).isEmpty();
    assertThat(rig.streamingService().getAllSessions()).containsExactly(replacement);
  }

  @Test
  @DisplayName(
      "Should keep the copy when the viewer turns subtitles off and the subtitle layer draws the"
          + " forced PGS track")
  void shouldKeepTheCopyWhenTheViewerTurnsSubtitlesOffAndTheSubtitleLayerDrawsTheForcedPgsTrack() {
    var copy =
        start(
            fileWith(subtitleTrack("hdmv_pgs_subtitle").forcedDisposition(true))
                .declaration(declaringALayerThatDraws(SubtitleLayerFormat.PGS)));
    var startedJobs = rig.transcodeExecutor().getStartedRequests().size();

    var kept = accepted(switcher.switchSubtitleTrack(turningOff(copy)));

    assertThat(kept.currentFormatAttempt()).isEqualTo(copy.currentFormatAttempt());
    assertThat(rig.transcodeExecutor().getStartedRequests()).hasSize(startedJobs);
  }

  private void preferEnglishSubtitles() {
    preference =
        noLanguagePreferenceBuilder()
            .subtitleLanguage(Optional.of(Language.EN))
            .subtitleLanguages(List.of(Language.EN))
            .subtitleMode(SubtitlePreferenceMode.ALWAYS)
            .build();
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

  private void failTerminally(PlaybackSessionSnapshot snapshot) {
    playback.onTerminalTranscodeFailure(
        TerminalTranscodeFailureEvent.builder()
            .registration(readySession(snapshot).getRegistration())
            .jobAttemptId(UUID.randomUUID())
            .variantLabel("default")
            .failure(TranscodeFailure.INVALID_SPECIFICATION)
            .build());
  }

  private void failTheHardwareEncoderOf(PlaybackSessionSnapshot snapshot) {
    playback.onRequestedVariantHardwareEncoderFailed(
        new RequestedVariantHardwareEncoderFailedEvent(
            snapshot.currentFormatAttempt().registration(), "default"));
  }

  private enum LateCopyFailure {
    THE_WORKERS_OUTPUT_MISMATCH,
    THE_WORKERS_TERMINAL_FAILURE,
    THE_CLIENTS_DECODE_ERROR
  }

  private void report(LateCopyFailure failure, PlaybackSessionSnapshot copy) {
    switch (failure) {
      case THE_WORKERS_OUTPUT_MISMATCH -> failTheCopyOf(copy);
      case THE_WORKERS_TERMINAL_FAILURE -> failTerminally(copy);
      case THE_CLIENTS_DECODE_ERROR -> reportADecodeErrorOf(copy);
    }
  }

  private void reportADecodeErrorOf(PlaybackSessionSnapshot snapshot) {
    playback.reportFormatFailure(
        new ReportPlaybackFormatFailureCommand(
            snapshot.playbackSessionId(),
            snapshot.currentFormatAttempt().streamSessionId(),
            viewer,
            PlaybackFormatFailure.DECODE_ERROR));
  }

  private void aWorkerCopiesDolbyVision() {
    rig.transcodeExecutor()
        .setVideoCopySupportByWorker(
            List.of(
                WorkerVideoCopySupport.builder()
                    .plannedOutput(true)
                    .bitstreamRewrites(Set.of(BitstreamRewrite.values()))
                    .build()));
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
    return playback
        .access(
            PlaybackSessionRequest.builder()
                .playbackSessionId(snapshot.playbackSessionId())
                .identity(viewer)
                .build())
        .orElseThrow();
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

  private static StreamSession readySession(PlaybackSessionSnapshot snapshot) {
    assertThat(snapshot.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    return ((PlaybackFormatAttempt.Ready) snapshot.currentFormatAttempt()).session();
  }
}
