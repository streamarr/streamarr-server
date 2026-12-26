package com.streamarr.server.services.playbackreport;

import static com.streamarr.server.fixtures.AccountFixture.defaultAccountBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.declarationBuilderFor;
import static com.streamarr.server.fixtures.PlaybackReportFixture.newReportBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.PlayerFiguresFixture.tvFiguresBuilder;
import static com.streamarr.server.fixtures.PlayerFiguresFixture.unknownDisplayBuilder;
import static com.streamarr.server.fixtures.PlayerFiguresFixture.unknownFiguresBuilder;
import static com.streamarr.server.fixtures.PlayerFiguresFixture.webFiguresBuilder;
import static com.streamarr.server.fixtures.ProfileFixture.defaultProfileBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.domain.notification.SubjectReference;
import com.streamarr.server.domain.playbackreport.PlayerFigures;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PictureSize;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerAudio;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerAudioOutput;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerBrowser;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerChannelLayout;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerDisplay;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerScreen;
import com.streamarr.server.domain.playbackreport.PlayerFigures.QualityStep;
import com.streamarr.server.domain.playbackreport.PlayerHdrMode;
import com.streamarr.server.domain.playbackreport.ReportedMedia;
import com.streamarr.server.domain.playbackreport.StoredPlaybackReport;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.ProfileRequiredException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakePlaybackReportRepository;
import com.streamarr.server.fakes.FakeProfileRepository;
import com.streamarr.server.fakes.FakeUserAccountRepository;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.services.events.notification.PlaybackReportNotificationKinds;
import com.streamarr.server.services.events.notification.PlaybackReportSharedSnapshot;
import com.streamarr.server.services.events.notification.TellNotificationEvent;
import com.streamarr.server.services.playbackreport.SharePlaybackReportRejection.NoteTooLong;
import com.streamarr.server.services.playbackreport.SharePlaybackReportRejection.PlaybackReportLimitReached;
import com.streamarr.server.services.playbackreport.SharePlaybackReportRejection.PlaybackSessionMissing;
import com.streamarr.server.services.playbackreport.SharePlaybackReportRejection.PlayerFigureInvalid;
import com.streamarr.server.services.playbackreport.events.PlaybackReportsChangedEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatFailure;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.playbacksession.ReportPlaybackFormatFailureCommand;
import com.streamarr.server.services.streaming.playbacksession.ReportablePlayback;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionAgainCommand;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Playback Report Service Tests")
class PlaybackReportServiceTest {

  private static final String PROFILE_NAME = "Robin";
  private static final Instant NOW = Instant.parse("2026-11-04T20:00:00Z");

  private final AtomicReference<Instant> now = new AtomicReference<>(NOW);
  private final MutableClock clock = new MutableClock(now);
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final FakePlaybackAuthorityGate authorityGate = new FakePlaybackAuthorityGate();
  private final PlaybackSessionService playbackSessions =
      playbackServiceBuilder(new FakeCreatingStreamingService())
          .authorityGate(authorityGate)
          .build();
  private final FakeProfileRepository profiles = new FakeProfileRepository();
  private final FakeUserAccountRepository accounts = new FakeUserAccountRepository();
  private final FakePlaybackReportRepository repository = new FakePlaybackReportRepository();
  private final PlaybackReportService service = serviceWith(playbackSessions);

  private final StartPlaybackSessionCommand start =
      startPlaybackBuilder()
          .capabilityDeclaration(declarationBuilderFor(ProbedCodecFamily.HEVC).build())
          .build();
  private PlaybackSessionSnapshot playing;

  @BeforeEach
  void startPlayback() {
    profiles.save(
        defaultProfileBuilder().id(start.identity().profileId()).name(PROFILE_NAME).build());
    playing = acceptedPlayback(playbackSessions.start(start));
  }

  @Test
  @DisplayName(
      "Should store what the server decided with the player's figures and the note when a viewer"
          + " shares their own playback session")
  void shouldStoreWhatTheServerDecidedWithTheFiguresAndTheNoteWhenAViewerSharesTheirOwnSession() {
    var figures = tvFiguresBuilder().build();
    var command =
        shareBuilder().note(Optional.of(" Stutters every few seconds.\n")).player(figures).build();

    var reportId = accepted(service.sharePlaybackReport(command));

    var decided =
        playbackSessions
            .reportable(playbackRequest(playing, start), command.streamSessionId())
            .flatMap(ReportablePlayback::decided)
            .orElseThrow();
    var stored = repository.findById(reportId).orElseThrow();
    assertThat(stored)
        .isEqualTo(
            StoredPlaybackReport.builder()
                .id(reportId)
                .sharedAt(NOW)
                .readAt(Optional.empty())
                .profileId(start.identity().profileId())
                .profileName("Profile")
                .playbackSessionId(playing.playbackSessionId())
                .streamSessionId(command.streamSessionId())
                .mediaFileId(Optional.of(start.mediaFileId()))
                .note(Optional.of("Stutters every few seconds."))
                .decidedPlayback(stored.decidedPlayback())
                .player(figures)
                .capabilityDeclaration(Optional.of(start.capabilityDeclaration()))
                .build());
    assertThat(DecidedPlaybackCodec.decode(stored.decidedPlayback())).isEqualTo(decided);
  }

  @Test
  @DisplayName("Should return the stored report when the client resends a submission")
  void shouldReturnTheStoredReportWhenTheClientResendsASubmission() {
    var submission = shareBuilder().build();

    var first = accepted(service.sharePlaybackReport(submission));
    var resent = accepted(service.sharePlaybackReport(submission));

    assertThat(resent).isEqualTo(first);
    assertThat(repository.storedReports()).hasSize(1);
  }

  @Test
  @DisplayName("Should store another report when the viewer presses Share again")
  void shouldStoreAnotherReportWhenTheViewerPressesShareAgain() {
    var first = accepted(service.sharePlaybackReport(shareBuilder().build()));
    var second = accepted(service.sharePlaybackReport(shareBuilder().build()));

    assertThat(repository.storedReports())
        .extracting(StoredPlaybackReport::id)
        .containsExactly(first, second);
  }

  @Test
  @DisplayName(
      "Should read the session as missing and keep the stored report when a resend arrives after"
          + " the playback session closed")
  void shouldReadTheSessionAsMissingAndKeepTheReportWhenAResendArrivesAfterTheSessionClosed() {
    var submission = shareBuilder().build();
    accepted(service.sharePlaybackReport(submission));
    playbackSessions.close(playbackRequest(playing, start));

    var resent = service.sharePlaybackReport(submission);

    assertThat(rejectionOf(resent)).isEqualTo(new PlaybackSessionMissing());
    assertThat(repository.storedReports()).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should read the session as missing when another viewer sends the submission ID of a stored"
          + " report")
  void shouldReadTheSessionAsMissingWhenAnotherViewerSendsTheSubmissionIdOfAStoredReport() {
    var submission = shareBuilder().build();
    accepted(service.sharePlaybackReport(submission));
    var otherViewer = identityFor(defaultPlaybackAuthorityBuilder().build());
    profiles.save(defaultProfileBuilder().id(otherViewer.profileId()).build());

    var outcome = service.sharePlaybackReport(submission.toBuilder().identity(otherViewer).build());

    assertThat(rejectionOf(outcome)).isEqualTo(new PlaybackSessionMissing());
    assertThat(repository.storedReports()).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should read the session as missing when the same Profile resends a submission from another"
          + " sign-in")
  void shouldReadTheSessionAsMissingWhenTheSameProfileResendsASubmissionFromAnotherSignIn() {
    var submission = shareBuilder().build();
    accepted(service.sharePlaybackReport(submission));
    var owner = start.identity().playbackAuthority();
    var otherSignIn =
        identityFor(
            defaultPlaybackAuthorityBuilder()
                .accountId(owner.accountId())
                .householdId(owner.householdId())
                .profileId(owner.profileId())
                .build());

    var outcome = service.sharePlaybackReport(submission.toBuilder().identity(otherSignIn).build());

    assertThat(rejectionOf(outcome)).isEqualTo(new PlaybackSessionMissing());
  }

  @Test
  @DisplayName(
      "Should store a report of its own when another viewer reuses a closed playback session's ID"
          + " and a submission ID")
  void shouldStoreAReportOfItsOwnWhenAnotherViewerReusesAClosedSessionsIdAndASubmissionId() {
    var submission = shareBuilder().build();
    var first = accepted(service.sharePlaybackReport(submission));
    playbackSessions.close(playbackRequest(playing, start));
    var otherViewer = identityFor(defaultPlaybackAuthorityBuilder().build());
    profiles.save(defaultProfileBuilder().id(otherViewer.profileId()).build());
    var replayed =
        acceptedPlayback(
            playbackSessions.start(
                startPlaybackBuilder()
                    .playbackSessionId(playing.playbackSessionId())
                    .identity(otherViewer)
                    .build()));

    var second =
        accepted(
            service.sharePlaybackReport(
                submission.toBuilder()
                    .identity(otherViewer)
                    .streamSessionId(replayed.currentFormatAttempt().streamSessionId())
                    .build()));

    assertThat(second).isNotEqualTo(first);
    assertThat(repository.findById(second).orElseThrow().profileId())
        .isEqualTo(otherViewer.profileId());
  }

  @Test
  @DisplayName(
      "Should return the stored report when a resend reaches a server instance that never held the"
          + " captured stream session")
  void shouldReturnTheStoredReportWhenAResendReachesAnInstanceThatNeverHeldTheStreamSession() {
    var submission = shareBuilder().build();
    var stored = accepted(service.sharePlaybackReport(submission));
    var otherInstance =
        playbackServiceBuilder(new FakeCreatingStreamingService())
            .authorityGate(authorityGate)
            .build();
    otherInstance.startAgain(
        StartPlaybackSessionAgainCommand.builder()
            .playbackSessionId(playing.playbackSessionId())
            .identity(start.identity())
            .streamSession(
                defaultSessionBuilder().authority(start.identity().playbackAuthority()).build())
            .build());

    var resent = serviceWith(otherInstance).sharePlaybackReport(submission);

    assertThat(accepted(resent)).isEqualTo(stored);
  }

  @Test
  @DisplayName("Should store no note when the viewer sends a blank one")
  void shouldStoreNoNoteWhenTheViewerSendsABlankOne() {
    accepted(service.sharePlaybackReport(shareBuilder().note(Optional.of(" \n\0 ")).build()));

    assertThat(repository.storedReports())
        .singleElement()
        .extracting(StoredPlaybackReport::note)
        .isEqualTo(Optional.empty());
  }

  @Test
  @DisplayName("Should leave out the NUL characters when the note holds some")
  void shouldLeaveOutTheNulCharactersWhenTheNoteHoldsSome() {
    var note = "a".repeat(140) + "\0" + "b".repeat(140);

    accepted(service.sharePlaybackReport(shareBuilder().note(Optional.of(note)).build()));

    assertThat(repository.storedReports())
        .singleElement()
        .extracting(StoredPlaybackReport::note)
        .isEqualTo(Optional.of("a".repeat(140) + "b".repeat(140)));
  }

  @Test
  @DisplayName("Should accept the note when it has 280 characters outside the basic plane")
  void shouldAcceptTheNoteWhenItHas280CharactersOutsideTheBasicPlane() {
    var note = "🎬".repeat(280);

    accepted(service.sharePlaybackReport(shareBuilder().note(Optional.of(note)).build()));

    assertThat(repository.storedReports())
        .singleElement()
        .extracting(StoredPlaybackReport::note)
        .isEqualTo(Optional.of(note));
  }

  @Test
  @DisplayName("Should refuse the report when the note has more than 280 characters")
  void shouldRefuseTheReportWhenTheNoteHasMoreThan280Characters() {
    var outcome =
        service.sharePlaybackReport(shareBuilder().note(Optional.of("a".repeat(281))).build());

    assertThat(rejectionOf(outcome)).isEqualTo(new NoteTooLong(280));
    assertThat(repository.storedReports()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep the captured stream session when playback falls back before the report arrives")
  void shouldKeepTheCapturedStreamSessionWhenPlaybackFallsBackBeforeTheReportArrives() {
    var captured = playing.currentFormatAttempt().streamSessionId();
    playbackSessions.reportFormatFailure(
        ReportPlaybackFormatFailureCommand.builder()
            .playbackSessionId(playing.playbackSessionId())
            .streamSessionId(captured)
            .identity(start.identity())
            .reason(PlaybackFormatFailure.UNSUPPORTED_FORMAT)
            .build());

    accepted(service.sharePlaybackReport(shareBuilder().build()));

    assertThat(repository.storedReports())
        .singleElement()
        .satisfies(report -> {
          assertThat(report.streamSessionId()).isEqualTo(captured);
          assertThat(DecidedPlaybackCodec.decode(report.decidedPlayback()).decisions()).hasSize(2);
        });
  }

  @Test
  @DisplayName(
      "Should read the session as missing when the captured stream session is not one of its"
          + " format attempts")
  void shouldReadTheSessionAsMissingWhenTheCapturedStreamSessionIsNotOneOfItsFormatAttempts() {
    var outcome =
        service.sharePlaybackReport(shareBuilder().streamSessionId(UUID.randomUUID()).build());

    assertThat(rejectionOf(outcome)).isEqualTo(new PlaybackSessionMissing());
    assertThat(repository.storedReports()).isEmpty();
  }

  @Test
  @DisplayName("Should store nothing when the viewer may not play any more")
  void shouldStoreNothingWhenTheViewerMayNotPlayAnyMore() {
    authorityGate.deny();
    var command = shareBuilder().build();

    assertThatThrownBy(() -> service.sharePlaybackReport(command))
        .isInstanceOf(AuthenticationRequiredException.class);
    assertThat(repository.storedReports()).isEmpty();
  }

  @Test
  @DisplayName("Should require a Profile when the session selected none")
  void shouldRequireAProfileWhenTheSessionSelectedNone() {
    var command =
        shareBuilder()
            .identity(AuthenticatedIdentityFixture.accountScopedBuilder().build())
            .build();

    assertThatThrownBy(() -> service.sharePlaybackReport(command))
        .isInstanceOf(ProfileRequiredException.class);
  }

  @ParameterizedTest(name = "{argumentSetName}")
  @MethodSource("validFigures")
  @DisplayName("Should store the figures as the player sent them when it knew only some")
  void shouldStoreTheFiguresAsThePlayerSentThemWhenItKnewOnlySome(PlayerFigures figures) {
    accepted(service.sharePlaybackReport(shareBuilder().player(figures).build()));

    assertThat(repository.storedReports())
        .singleElement()
        .extracting(StoredPlaybackReport::player)
        .isEqualTo(figures);
  }

  static Stream<Arguments> validFigures() {
    return Stream.of(
        Arguments.argumentSet("no figure", unknownFiguresBuilder().build()),
        Arguments.argumentSet("a web player's figures", webFiguresBuilder().build()),
        Arguments.argumentSet(
            "a quality step without a height",
            unknownFiguresBuilder()
                .qualityStep(
                    Optional.of(
                        QualityStep.builder()
                            .number(3)
                            .count(3)
                            .height(OptionalInt.empty())
                            .bitrate(1)
                            .build()))
                .build()),
        Arguments.argumentSet(
            "audio without a channel count",
            unknownFiguresBuilder()
                .audio(
                    Optional.of(
                        audioBuilder()
                            .channels(OptionalInt.empty())
                            .channelLayout(Optional.empty())
                            .dolbyAtmos(Optional.empty())
                            .build()))
                .build()),
        Arguments.argumentSet(
            "a channel layout without a channel count",
            unknownFiguresBuilder()
                .audio(
                    Optional.of(
                        audioBuilder()
                            .channels(OptionalInt.empty())
                            .channelLayout(Optional.of(new PlayerChannelLayout(5, 1, 2)))
                            .build()))
                .build()),
        Arguments.argumentSet(
            "an unnamed HDR format while the TV switches modes",
            unknownFiguresBuilder()
                .hdrMode(Optional.of(PlayerHdrMode.HDR))
                .display(
                    Optional.of(
                        unknownDisplayBuilder().hdrMode(Optional.of(PlayerHdrMode.HDR)).build()))
                .build()),
        Arguments.argumentSet(
            "an audio output without a channel count",
            unknownFiguresBuilder()
                .audioOutput(Optional.of(new PlayerAudioOutput("AirPlay", OptionalInt.empty())))
                .build()));
  }

  @ParameterizedTest(name = "{argumentSetName}")
  @MethodSource("invalidFigures")
  @DisplayName("Should refuse the report when a player figure is out of range")
  void shouldRefuseTheReportWhenAPlayerFigureIsOutOfRange(
      PlayerFigures figures, PlayerFigure invalidFigure) {
    var outcome = service.sharePlaybackReport(shareBuilder().player(figures).build());

    assertThat(rejectionOf(outcome)).isEqualTo(new PlayerFigureInvalid(invalidFigure));
    assertThat(repository.storedReports()).isEmpty();
  }

  static Stream<Arguments> invalidFigures() {
    return Stream.of(
        invalid(
            "quality step above its count",
            tvFiguresBuilder()
                .qualityStep(
                    Optional.of(
                        QualityStep.builder()
                            .number(4)
                            .count(3)
                            .height(OptionalInt.of(2160))
                            .bitrate(1)
                            .build())),
            PlayerFigure.QUALITY_STEP),
        invalid(
            "quality step zero",
            tvFiguresBuilder()
                .qualityStep(
                    Optional.of(
                        QualityStep.builder()
                            .number(0)
                            .count(3)
                            .height(OptionalInt.of(2160))
                            .bitrate(1)
                            .build())),
            PlayerFigure.QUALITY_STEP),
        invalid(
            "quality step without a picture",
            tvFiguresBuilder()
                .qualityStep(
                    Optional.of(
                        QualityStep.builder()
                            .number(1)
                            .count(3)
                            .height(OptionalInt.of(0))
                            .bitrate(1)
                            .build())),
            PlayerFigure.QUALITY_STEP),
        invalid(
            "quality step without a bitrate",
            tvFiguresBuilder()
                .qualityStep(
                    Optional.of(
                        QualityStep.builder()
                            .number(1)
                            .count(3)
                            .height(OptionalInt.of(720))
                            .bitrate(0)
                            .build())),
            PlayerFigure.QUALITY_STEP),
        invalid(
            "negative observed bitrate",
            tvFiguresBuilder().observedBitrate(OptionalDouble.of(-1)),
            PlayerFigure.OBSERVED_BITRATE),
        invalid(
            "infinite observed bitrate",
            tvFiguresBuilder().observedBitrate(OptionalDouble.of(Double.POSITIVE_INFINITY)),
            PlayerFigure.OBSERVED_BITRATE),
        invalid(
            "negative buffer",
            tvFiguresBuilder().bufferSeconds(OptionalDouble.of(-0.5)),
            PlayerFigure.BUFFER_SECONDS),
        invalid(
            "buffer that is not a number",
            tvFiguresBuilder().bufferSeconds(OptionalDouble.of(Double.NaN)),
            PlayerFigure.BUFFER_SECONDS),
        invalid(
            "negative dropped frames",
            tvFiguresBuilder().droppedFrames(OptionalInt.of(-1)),
            PlayerFigure.DROPPED_FRAMES),
        invalid(
            "negative stalls", tvFiguresBuilder().stalls(OptionalInt.of(-1)), PlayerFigure.STALLS),
        invalid(
            "resolution without a width",
            tvFiguresBuilder().resolution(Optional.of(new PictureSize(0, 2160))),
            PlayerFigure.RESOLUTION),
        invalid(
            "resolution without a height",
            tvFiguresBuilder().resolution(Optional.of(new PictureSize(3840, 0))),
            PlayerFigure.RESOLUTION),
        invalid(
            "blank video codec",
            tvFiguresBuilder().videoCodec(Optional.of(" ")),
            PlayerFigure.VIDEO_CODEC),
        invalid(
            "video codec longer than 64 characters",
            tvFiguresBuilder().videoCodec(Optional.of("h".repeat(65))),
            PlayerFigure.VIDEO_CODEC),
        invalid(
            "audio without a codec",
            tvFiguresBuilder()
                .audio(
                    Optional.of(
                        audioBuilder()
                            .codec("")
                            .channels(OptionalInt.of(2))
                            .channelLayout(Optional.empty())
                            .build())),
            PlayerFigure.AUDIO),
        invalid(
            "video codec with a control character",
            tvFiguresBuilder().videoCodec(Optional.of("hevc\0")),
            PlayerFigure.VIDEO_CODEC),
        invalid(
            "channel layout that does not add up to the channels",
            tvFiguresBuilder().audio(Optional.of(laidOut(new PlayerChannelLayout(5, 1, 2)))),
            PlayerFigure.AUDIO),
        invalid(
            "channel layout with a negative number that adds up to the channels",
            tvFiguresBuilder().audio(Optional.of(laidOut(new PlayerChannelLayout(7, -1, 0)))),
            PlayerFigure.AUDIO),
        invalid(
            "channel layout without a channel",
            tvFiguresBuilder()
                .audio(
                    Optional.of(
                        audioBuilder()
                            .channels(OptionalInt.empty())
                            .channelLayout(Optional.of(new PlayerChannelLayout(0, 0, 0)))
                            .build())),
            PlayerFigure.AUDIO),
        invalid(
            "channel layout whose sum only fits after an overflow",
            tvFiguresBuilder()
                .audio(
                    Optional.of(
                        laidOut(new PlayerChannelLayout(Integer.MAX_VALUE, Integer.MAX_VALUE, 8)))),
            PlayerFigure.AUDIO),
        invalid(
            "audio without channels",
            tvFiguresBuilder()
                .audio(
                    Optional.of(
                        audioBuilder()
                            .codec("aac")
                            .channels(OptionalInt.of(0))
                            .channelLayout(Optional.empty())
                            .build())),
            PlayerFigure.AUDIO),
        invalid(
            "display without a refresh rate",
            tvFiguresBuilder()
                .display(Optional.of(displayBuilder().refreshRate(OptionalDouble.of(0)).build())),
            PlayerFigure.DISPLAY),
        invalid(
            "display without a width",
            tvFiguresBuilder()
                .display(Optional.of(displayBuilder().width(OptionalInt.of(0)).build())),
            PlayerFigure.DISPLAY),
        invalid(
            "display without a height",
            tvFiguresBuilder()
                .display(Optional.of(displayBuilder().height(OptionalInt.of(0)).build())),
            PlayerFigure.DISPLAY),
        invalid(
            "display with a width but no height",
            tvFiguresBuilder()
                .display(Optional.of(displayBuilder().height(OptionalInt.empty()).build())),
            PlayerFigure.DISPLAY),
        invalid(
            "display with a height but no width",
            tvFiguresBuilder()
                .display(Optional.of(displayBuilder().width(OptionalInt.empty()).build())),
            PlayerFigure.DISPLAY),
        invalid(
            "audio output without channels",
            tvFiguresBuilder()
                .audioOutput(Optional.of(new PlayerAudioOutput("HDMI", OptionalInt.of(0)))),
            PlayerFigure.AUDIO_OUTPUT),
        invalid(
            "audio output without a route",
            tvFiguresBuilder()
                .audioOutput(Optional.of(new PlayerAudioOutput("", OptionalInt.of(2)))),
            PlayerFigure.AUDIO_OUTPUT),
        invalid(
            "screen without a pixel ratio",
            webFiguresBuilder().screen(Optional.of(screenBuilder().pixelRatio(0).build())),
            PlayerFigure.SCREEN),
        invalid(
            "screen without a width",
            webFiguresBuilder().screen(Optional.of(screenBuilder().width(0).build())),
            PlayerFigure.SCREEN),
        invalid(
            "screen without a height",
            webFiguresBuilder().screen(Optional.of(screenBuilder().height(0).build())),
            PlayerFigure.SCREEN),
        invalid(
            "browser without a version",
            webFiguresBuilder().browser(Optional.of(new PlayerBrowser("Firefox", " "))),
            PlayerFigure.BROWSER),
        invalid(
            "browser without a name",
            webFiguresBuilder().browser(Optional.of(new PlayerBrowser("", "140"))),
            PlayerFigure.BROWSER));
  }

  private static Arguments invalid(
      String name, PlayerFigures.PlayerFiguresBuilder figures, PlayerFigure invalidFigure) {
    return Arguments.argumentSet(name, figures.build(), invalidFigure);
  }

  private static PlayerDisplay.PlayerDisplayBuilder displayBuilder() {
    return tvFiguresBuilder().build().display().orElseThrow().toBuilder();
  }

  private static PlayerScreen.PlayerScreenBuilder screenBuilder() {
    return webFiguresBuilder().build().screen().orElseThrow().toBuilder();
  }

  @Test
  @DisplayName("Should return every refusal together when the note and a figure are invalid")
  void shouldReturnEveryRefusalTogetherWhenTheNoteAndAFigureAreInvalid() {
    var outcome =
        service.sharePlaybackReport(
            shareBuilder()
                .streamSessionId(UUID.randomUUID())
                .note(Optional.of("a".repeat(281)))
                .player(unknownFiguresBuilder().stalls(OptionalInt.of(-1)).build())
                .build());

    List<SharePlaybackReportRejection> rejections = outcome.fold(_ -> List.of(), List::copyOf);
    assertThat(rejections)
        .containsExactly(new NoteTooLong(280), new PlayerFigureInvalid(PlayerFigure.STALLS));
  }

  @Test
  @DisplayName("Should refuse the report when the Profile shared twenty in the last 24 hours")
  void shouldRefuseTheReportWhenTheProfileSharedTwentyInTheLastTwentyFourHours() {
    shareTwentyReports();

    var outcome = service.sharePlaybackReport(shareBuilder().build());

    assertThat(rejectionOf(outcome)).isEqualTo(new PlaybackReportLimitReached());
    assertThat(repository.storedReports()).hasSize(20);
  }

  @Test
  @DisplayName("Should store a report again when the first of twenty was shared 24 hours ago")
  void shouldStoreAReportAgainWhenTheFirstOfTwentyWasSharedTwentyFourHoursAgo() {
    shareTwentyReports();
    now.set(NOW.plus(Duration.ofHours(24)).minusMillis(1));
    var tooEarly = service.sharePlaybackReport(shareBuilder().build());
    now.set(NOW.plus(Duration.ofHours(24)));

    accepted(service.sharePlaybackReport(shareBuilder().build()));

    assertThat(rejectionOf(tooEarly)).isEqualTo(new PlaybackReportLimitReached());
    assertThat(repository.storedReports()).hasSize(21);
  }

  @Test
  @DisplayName("Should return the stored report when a resend comes after the Profile's twentieth")
  void shouldReturnTheStoredReportWhenAResendComesAfterTheProfilesTwentieth() {
    var submission = shareBuilder().build();
    var stored = accepted(service.sharePlaybackReport(submission));
    IntStream.range(1, 20).forEach(_ -> accepted(service.sharePlaybackReport(newShare())));

    assertThat(accepted(service.sharePlaybackReport(submission))).isEqualTo(stored);
  }

  @Test
  @DisplayName("Should announce the report once when a viewer shares it and sends it again")
  void shouldAnnounceTheReportOnceWhenAViewerSharesItAndSendsItAgain() {
    var submission = shareBuilder().build();

    var stored = accepted(service.sharePlaybackReport(submission));
    accepted(service.sharePlaybackReport(submission));

    assertThat(events.getEventsOfType(PlaybackReportsChangedEvent.class))
        .containsExactly(new PlaybackReportsChangedEvent(List.of(stored)));
  }

  @Test
  @DisplayName("Should announce nothing and tell nobody when the report is refused")
  void shouldAnnounceNothingAndTellNobodyWhenTheReportIsRefused() {
    accounts.save(defaultAccountBuilder().serverAdmin(true).build());

    service.sharePlaybackReport(shareBuilder().note(Optional.of("a".repeat(281))).build());

    assertThat(events.getEventsOfType(Object.class)).isEmpty();
  }

  @Test
  @DisplayName("Should tell the ServerAdmins once when a viewer shares a report and sends it again")
  void shouldTellTheServerAdminsOnceWhenAViewerSharesAReportAndSendsItAgain() {
    var admin = accounts.save(defaultAccountBuilder().serverAdmin(true).build());
    accounts.save(defaultAccountBuilder().build());
    var media = new ReportedMedia("Everlight", Optional.empty());
    repository.match(start.mediaFileId(), media);
    var submission = shareBuilder().build();

    var stored = accepted(service.sharePlaybackReport(submission));
    accepted(service.sharePlaybackReport(submission));

    assertThat(events.getEventsOfType(TellNotificationEvent.class))
        .containsExactly(
            TellNotificationEvent.builder()
                .kind(PlaybackReportNotificationKinds.PLAYBACK_REPORT_SHARED)
                .subject(SubjectReference.playbackReport(stored))
                .recipients(Set.of(RecipientReference.account(admin.getId())))
                .snapshot(new PlaybackReportSharedSnapshot(PROFILE_NAME, Optional.of(media)))
                .at(NOW)
                .build());
  }

  @Test
  @DisplayName("Should store the report when only another Profile shared twenty")
  void shouldStoreTheReportWhenOnlyAnotherProfileSharedTwenty() {
    IntStream.range(0, 20).forEach(_ -> repository.save(newReportBuilder().sharedAt(NOW).build()));

    assertThat(accepted(service.sharePlaybackReport(newShare()))).isNotNull();
  }

  private PlaybackReportService serviceWith(PlaybackSessionService sessions) {
    return new PlaybackReportService(
        new FakeAuthorizationService(AuthenticatedIdentityFixture.accountScopedBuilder().build()),
        profiles,
        sessions,
        repository,
        new PlaybackReportNotifications(accounts, profiles, repository, events),
        clock,
        events);
  }

  private void shareTwentyReports() {
    IntStream.range(0, 20).forEach(_ -> accepted(service.sharePlaybackReport(newShare())));
  }

  private SharePlaybackReportCommand newShare() {
    return shareBuilder().build();
  }

  private SharePlaybackReportCommand.SharePlaybackReportCommandBuilder shareBuilder() {
    return SharePlaybackReportCommand.builder()
        .identity(start.identity())
        .playbackSessionId(playing.playbackSessionId())
        .streamSessionId(playing.currentFormatAttempt().streamSessionId())
        .submissionId(UUID.randomUUID())
        .note(Optional.empty())
        .player(unknownFiguresBuilder().build());
  }

  private static PlayerAudio.PlayerAudioBuilder audioBuilder() {
    return tvFiguresBuilder().build().audio().orElseThrow().toBuilder();
  }

  private static PlayerAudio laidOut(PlayerChannelLayout layout) {
    return audioBuilder().channelLayout(Optional.of(layout)).build();
  }
}
