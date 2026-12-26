package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.copySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecisionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import com.streamarr.server.services.streaming.playbacksession.NextStep.Announcement;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionEvent.NotStarted;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Playback Session Transitions Tests")
class PlaybackSessionTransitionsTest {
  private static final TrackSwitchRequest.StartAnswer MAY_START =
      new TrackSwitchRequest.StartAnswer(Optional.empty());
  private static final Instant STARTED_AT = Instant.parse("2026-12-10T08:00:00Z");
  private static final Duration RETENTION = Duration.ofMinutes(10);
  private static final NextStep NOTHING = new NextStep.DoNothing();
  private static final NextStep ANNOUNCED = new NextStep.AnnounceChange();
  private static final Duration VIEWER_POSITION = Duration.ofSeconds(95);
  private static final int ENGLISH_AUDIO = 0;
  private static final int FRENCH_AUDIO = 1;
  private static final int ENGLISH_STREAM = 1;
  private static final int FRENCH_STREAM = 2;
  private static final SubtitleRendition TEXT_TRACK =
      SubtitleRendition.builder()
          .trackNumber(0)
          .position(0)
          .name(new RenditionName("English", Set.of()))
          .languageTag(Optional.empty())
          .build();
  private static final CreateStreamSessionRejection NO_CAPACITY =
      new CreateStreamSessionRejection.TranscodeCapacityUnavailable();

  // English and French audio at indexes 1 and 2, then a text track and a PGS track.
  private static final MediaProbe PROBE =
      defaultProbeBuilder()
          .duration(Duration.ofSeconds(130))
          .streams(
              List.of(
                  audioStreamBuilder("ac3")
                      .index(ENGLISH_STREAM)
                      .language(Optional.of("eng"))
                      .build(),
                  audioStreamBuilder("ac3")
                      .index(FRENCH_STREAM)
                      .language(Optional.of("fre"))
                      .endTime(Optional.of(VIEWER_POSITION))
                      .build(),
                  subtitleStream("subrip", 3),
                  subtitleStream("hdmv_pgs_subtitle", 4)))
          .build();
  private static final List<Event> AROUND_A_SWITCH =
      List.of(
          Event.REQUEST,
          Event.SWITCH_RESULT,
          Event.REPLACED_FAILS,
          Event.SWITCH_FAILS,
          Event.FIRST_SEGMENT,
          Event.SECOND_REQUEST,
          Event.CLOSE);
  private static final MediaProbe PROBE_WITHOUT_SUBTITLE_TRACKS = defaultProbeBuilder().build();
  private static final StartPlaybackSessionCommand START =
      StartPlaybackSessionCommand.builder()
          .playbackSessionId(UUID.randomUUID())
          .mediaFileId(UUID.randomUUID())
          .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
          .capabilityDeclaration(defaultDeclarationBuilder().build())
          .options(StreamingOptions.builder().quality(VideoQuality.AUTO).build())
          .build();

  private final StreamSessionOwners owners = new StreamSessionOwners();
  private final StreamSessionRegistration firstRegistration =
      StreamSessionRegistration.forNewStreamSession();
  private final PlaybackSession playback = startOn(firstRegistration, owners);

  @BeforeEach
  void registerTheFirstStreamSession() {
    owners.add(firstRegistration, playback);
  }

  @Test
  @DisplayName("Should hold the first format attempt pending when the playback session starts")
  void shouldHoldTheFirstFormatAttemptPendingWhenThePlaybackSessionStarts() {
    var snapshot = playback.snapshot().orElseThrow();

    assertThat(snapshot.currentFormatAttempt())
        .isEqualTo(new PlaybackFormatAttempt.Pending(firstRegistration));
    assertThat(snapshot.decisions()).isEmpty();
    assertThat(playback.commandFor(firstRegistration).orElseThrow().registration())
        .isEqualTo(firstRegistration);
    assertThat(playback.commandFor(StreamSessionRegistration.forNewStreamSession())).isEmpty();
    assertThat(playback.activity().orElseThrow().decision()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should play the first stream session and offer what its source holds when it starts")
  void shouldPlayTheFirstStreamSessionAndOfferWhatItsSourceHoldsWhenItStarts() {
    var session = directPlayOf(firstRegistration);

    var step = start(session);

    var snapshot = playback.snapshot().orElseThrow();
    assertThat(step).isEqualTo(ANNOUNCED);
    assertThat(snapshot.currentFormatAttempt()).isEqualTo(new PlaybackFormatAttempt.Ready(session));
    assertThat(snapshot.offeredChoices())
        .containsExactly(
            VideoQuality.ORIGINAL,
            VideoQuality.AUTO,
            VideoQuality.FULL_HD_1080P,
            VideoQuality.HIGH_720P,
            VideoQuality.MEDIUM_480P,
            VideoQuality.LOW_360P);
    assertThat(snapshot.imageSubtitleTracks())
        .isNotEmpty()
        .isEqualTo(ImageSubtitleTrack.allOf(PROBE));
    assertThat(playback.activity().orElseThrow().decision()).isPresent();
  }

  @Test
  @DisplayName(
      "Should keep what the first stream session offered when a later stream session starts")
  void shouldKeepWhatTheFirstStreamSessionOfferedWhenALaterStreamSessionStarts() {
    start(directPlayOf(firstRegistration));
    var next = pendingAfter(formatErrorIn(firstRegistration), directPlayOf(firstRegistration));
    var withoutSubtitleTracks =
        encodeBuilder(next).mediaProbe(PROBE_WITHOUT_SUBTITLE_TRACKS).build();

    var step = start(withoutSubtitleTracks);

    assertThat(step).isEqualTo(ANNOUNCED);
    assertThat(playback.snapshot().orElseThrow().imageSubtitleTracks())
        .isEqualTo(ImageSubtitleTrack.allOf(PROBE));
  }

  @Test
  @DisplayName(
      "Should offer what the first stream session's source holds when its recovery starts before"
          + " the first stream session's creation returns")
  void shouldOfferWhatTheFirstSourceHoldsWhenItsRecoveryStartsBeforeItsCreationReturns() {
    var recovery = failTheFirstStreamSessionBeforeItsCreationReturns();

    start(recovery);
    var step = start(copyOf(firstRegistration));

    assertThat(step).isEqualTo(endingQuietly(firstRegistration));
    assertThat(playback.snapshot().orElseThrow().imageSubtitleTracks())
        .isNotEmpty()
        .isEqualTo(ImageSubtitleTrack.allOf(PROBE));
  }

  @Test
  @DisplayName(
      "Should offer what the first stream session's source holds when its recovery starts after"
          + " the first stream session's creation returns")
  void shouldOfferWhatTheFirstSourceHoldsWhenItsRecoveryStartsAfterItsCreationReturns() {
    var recovery = failTheFirstStreamSessionBeforeItsCreationReturns();

    var step = start(copyOf(firstRegistration));
    start(recovery);

    assertThat(step).isEqualTo(endingQuietly(firstRegistration));
    assertThat(playback.snapshot().orElseThrow().imageSubtitleTracks())
        .isNotEmpty()
        .isEqualTo(ImageSubtitleTrack.allOf(PROBE));
  }

  // The copy failed during the switch and then ended normally, so nothing follows its failure, and
  // the given-up switch forgets what the earlier format attempts reported.
  @Test
  @DisplayName(
      "Should keep an ended copy playing when an earlier stream session's creation returns after a"
          + " switch gave up")
  void shouldKeepAnEndedCopyPlayingWhenAnEarlierCreationReturnsAfterASwitchGaveUp() {
    var recovery =
        pendingAfter(
            Failure.COPIED_AUDIO_WITHOUT_SAMPLES.of(firstRegistration), copyOf(firstRegistration));
    var copy = copyOf(recovery);
    start(copy);
    var imageTrack = new SubtitleTrackChoice.AtPosition(1);
    var beside =
        startedBesideBy(playback.request(requestFor(imageTrack, copy.getStreamSessionId())));
    report(Failure.A_COPY_OUTPUT_MISMATCH.of(copy.getRegistration()), copy);
    copy.tryMarkShortCopy(new ShortCopy(19, Duration.ofSeconds(120), true));
    playback.apply(notStarted(beside, new NotStarted.FailedToStart()));

    var step = start(copyOf(firstRegistration));

    assertThat(step).isEqualTo(endingQuietly(firstRegistration));
    assertThat(playback.snapshot().orElseThrow().currentFormatAttempt())
        .isEqualTo(new PlaybackFormatAttempt.Ready(copy));
  }

  @Test
  @DisplayName(
      "Should end playback with the refusal when the streaming service refuses a recovery's stream"
          + " session")
  void shouldEndPlaybackWithTheRefusalWhenTheStreamingServiceRefusesARecoverysStreamSession() {
    start(directPlayOf(firstRegistration));
    var recoveryRegistration =
        pendingAfter(formatErrorIn(firstRegistration), directPlayOf(firstRegistration));

    var step = refuse(recoveryRegistration, NO_CAPACITY);

    assertThat(step)
        .isEqualTo(
            new NextStep.EndStreamSessions(
                Set.of(recoveryRegistration),
                NextStep.Announcement.BEFORE_THE_END,
                Optional.empty()));
    assertThat(playback.snapshot().orElseThrow().currentFormatAttempt())
        .isEqualTo(
            new PlaybackFormatAttempt.Failed(
                recoveryRegistration, new PlaybackSessionFailure.CreationRejected(NO_CAPACITY)));
    assertThat(owners.ownerOf(recoveryRegistration)).isEmpty();
    assertThat(start(encodeOf(recoveryRegistration)))
        .isEqualTo(endingQuietly(recoveryRegistration));
  }

  // The answer and its mark come from one critical section, so a continuation that becomes current
  // after the answer finds a switch that succeeded.
  @Test
  @DisplayName(
      "Should keep the chosen subtitle track when the software continuation that lacks it becomes"
          + " current right after the switch read its answer")
  void shouldKeepTheChosenTrackWhenAContinuationLacksItRightAfterTheSwitchReadItsAnswer() {
    start(encodeOf(firstRegistration));
    var textTrack = new SubtitleTrackChoice.AtPosition(TEXT_TRACK.position());
    var request = requestFor(textTrack, firstRegistration.streamSessionId());
    var replacement =
        encodeBuilder(successorIn(playback.request(request)).orElseThrow())
            .subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), List.of(TEXT_TRACK)))
            .build();
    start(replacement);
    var answer = playback.takeAnswerTo(request.id());

    var next =
        pendingAfter(
            Failure.A_HARDWARE_ENCODER_FAILURE.of(replacement.getRegistration()), replacement);
    var continuation = encodeFor(playback.commandFor(next).orElseThrow());
    start(continuation);

    assertThat(answer).isInstanceOf(Outcome.Accepted.class);
    var atTheStart =
        requestFor(FRENCH_AUDIO, continuation.getStreamSessionId()).toBuilder()
            .position(Duration.ZERO)
            .build();
    var afterTheAudioSwitch = successorIn(playback.request(atTheStart)).orElseThrow();
    var command = playback.commandFor(afterTheAudioSwitch).orElseThrow();
    assertThat(command.subtitleTrackChoice()).isEqualTo(textTrack);
  }

  // The client plays on with what the refusal names, so a later change must not reach it.
  @ParameterizedTest(name = "{0}")
  @MethodSource("switchesThatNameAnotherStreamSession")
  @DisplayName(
      "Should refuse a switch that names another stream session with what played at its request"
          + " when the playback session closes before the call reads the answer")
  void shouldRefuseASwitchWithWhatPlayedAtItsRequestWhenThePlaybackSessionClosesBeforeTheAnswer(
      TrackSwitchRequest request) {
    start(directPlayOf(firstRegistration));
    var played = playback.snapshot().orElseThrow();

    playback.request(request);
    playback.apply(new PlaybackSessionEvent.Closed());

    assertThat(playback.takeAnswerTo(request.id()))
        .isEqualTo(Outcome.rejected(new TrackSwitchError.StreamSessionReplaced(played)));
  }

  static Stream<Named<TrackSwitchRequest>> switchesThatNameAnotherStreamSession() {
    return Stream.of(
        Named.of("an audio track", requestFor(FRENCH_AUDIO, UUID.randomUUID())),
        Named.of(
            "a subtitle track",
            requestFor(
                new SubtitleTrackChoice.AtPosition(TEXT_TRACK.position()), UUID.randomUUID())));
  }

  // ADR 0100: only the format attempt right after a failed continuation tries a format in place of
  // that encode, so only its refusal can end playback with the continuation's failure.
  @Test
  @DisplayName(
      "Should end playback with the last refusal when another format attempt failed between it and a"
          + " refused software continuation")
  void shouldEndPlaybackWithTheLastRefusalWhenAnotherFormatAttemptFailedAfterTheContinuation() {
    var hdr = pqEncodeOf(firstRegistration);
    start(hdr);
    var continuation = pendingAfter(Failure.A_HARDWARE_ENCODER_FAILURE.of(firstRegistration), hdr);
    var afterTheContinuation = successorIn(refuse(continuation, NO_CAPACITY)).orElseThrow();
    var last =
        pendingAfter(
            Failure.COPIED_AUDIO_WITHOUT_SAMPLES.of(afterTheContinuation),
            encodeOf(afterTheContinuation));
    var noEligibleVideoFormat = new CreateStreamSessionRejection.NoEligibleVideoFormat();

    refuse(last, noEligibleVideoFormat);

    assertThat(playback.snapshot().orElseThrow().currentFormatAttempt())
        .isEqualTo(
            new PlaybackFormatAttempt.Failed(
                last, new PlaybackSessionFailure.CreationRejected(noEligibleVideoFormat)));
  }

  @Test
  @DisplayName(
      "Should name every stream session to end and change nothing later when the playback session"
          + " closes")
  void shouldNameEveryStreamSessionToEndAndChangeNothingLaterWhenThePlaybackSessionCloses() {
    start(directPlayOf(firstRegistration));
    var request = requestFor(FRENCH_AUDIO, firstRegistration.streamSessionId());
    var beside = startedBesideBy(playback.request(request));

    var step = playback.apply(new PlaybackSessionEvent.Closed());

    assertThat(step)
        .isEqualTo(
            new NextStep.EndStreamSessions(
                Set.of(firstRegistration, beside),
                NextStep.Announcement.BEFORE_THE_END,
                Optional.empty()));
    assertThat(owners.ownerOf(firstRegistration)).isEmpty();
    assertThat(owners.ownerOf(beside)).isEmpty();
    assertThat(playback.apply(new PlaybackSessionEvent.Closed())).isEqualTo(NOTHING);
    assertThat(playback.isOpen()).isFalse();
    assertThat(playback.snapshot()).isEmpty();
    assertThat(playback.activity()).isEmpty();
    assertThat(reportAFormatErrorIn(firstRegistration)).isEqualTo(NOTHING);
    assertThat(
            playback.apply(
                new PlaybackSessionEvent.AudioTrackFetched(firstRegistration, FRENCH_STREAM)))
        .isEqualTo(NOTHING);
  }

  // The service ends that stream session itself when the switch gives up.
  @Test
  @DisplayName(
      "Should not name the stream session of a switch that gave up when the playback session"
          + " closes")
  void shouldNotNameTheStreamSessionOfASwitchThatGaveUpWhenThePlaybackSessionCloses() {
    start(directPlayOf(firstRegistration));
    var request = requestFor(FRENCH_AUDIO, firstRegistration.streamSessionId());
    var beside = startedBesideBy(playback.request(request));
    playback.apply(notStarted(beside, new NotStarted.FailedToStart()));

    var toEnd = endedBy(playback.apply(new PlaybackSessionEvent.Closed()));

    assertThat(toEnd).containsExactly(firstRegistration);
  }

  // A look-up that failed here would leave the late stream session running.
  @Test
  @DisplayName(
      "Should end a late stream session without looking it up when its playback session closed")
  void shouldEndALateStreamSessionWithoutLookingItUpWhenItsPlaybackSessionClosed() {
    start(directPlayOf(firstRegistration));
    var request = requestFor(FRENCH_AUDIO, firstRegistration.streamSessionId());
    var beside = startedBesideBy(playback.request(request));
    playback.apply(new PlaybackSessionEvent.Closed());

    var step =
        playback.started(
            encodeBuilder(beside).build(),
            () -> {
              throw new IllegalStateException("The stream sessions are unavailable");
            });

    assertThat(step).isEqualTo(endingQuietly(beside));
  }

  // A worker's failure report can come before the start that it belongs to counts.
  @Test
  @DisplayName(
      "Should announce the restart and show its failure when the stream session failed as it"
          + " started again")
  void shouldAnnounceTheRestartAndShowItsFailureWhenTheStreamSessionFailedAsItStartedAgain() {
    var playing = directPlayOf(StreamSessionRegistration.forNewStreamSession());
    var startedAgain = startedAgainOn(playing);
    reportTo(
        startedAgain,
        new StreamSessionFailure.TranscodeFailedTerminally(
            playing.getRegistration(), new PlaybackSessionFailure.OutputMismatch()),
        Optional.of(playing));

    var step = startedAgain.apply(new PlaybackSessionEvent.StartedAgain());

    assertThat(step).isEqualTo(new NextStep.AnnounceChange());
    assertThat(startedAgain.activity())
        .hasValueSatisfying(shown ->
            assertThat(shown.currentFormatAttempt())
                .isInstanceOf(PlaybackFormatAttempt.Failed.class));
  }

  @Test
  @DisplayName(
      "Should stay closed and end its stream session when that starts again after the playback"
          + " session closed")
  void shouldStayClosedAndEndItsStreamSessionWhenThatStartsAgainAfterThePlaybackSessionClosed() {
    var playing = directPlayOf(StreamSessionRegistration.forNewStreamSession());
    var startedAgain = startedAgainOn(playing);
    startedAgain.apply(new PlaybackSessionEvent.Closed());

    var step = startedAgain.apply(new PlaybackSessionEvent.StartedAgain());

    assertThat(step).isEqualTo(endingQuietly(playing.getRegistration()));
    assertThat(startedAgain.isOpen()).isFalse();
    assertThat(startedAgain.observedState()).isEmpty();
    assertThat(startedAgain.activity()).isEmpty();
  }

  @Test
  @DisplayName("Should close when the ended stream session is current")
  void shouldCloseWhenTheEndedStreamSessionIsCurrent() {
    assertThat(streamsToEndAfter(StreamSessionRegistration.forNewStreamSession())).isEmpty();
    assertThat(playback.isOpen()).isTrue();

    assertThat(streamsToEndAfter(firstRegistration)).containsExactly(firstRegistration);
    assertThat(playback.isOpen()).isFalse();
  }

  @Test
  @DisplayName("Should stay open when its current stream session stays because a request used it")
  void shouldStayOpenWhenItsCurrentStreamSessionStaysBecauseARequestUsedIt() {
    var outcome = playback.closeInOneStepWith(firstRegistration, Optional::empty);

    assertThat(outcome.removed()).isEmpty();
    assertThat(outcome.nextStep()).isEqualTo(NOTHING);
    assertThat(playback.isOpen()).isTrue();
  }

  @Test
  @DisplayName(
      "Should stay open when an earlier stream session with the same ID as the playing one ends")
  void shouldStayOpenWhenAnEarlierStreamSessionWithTheSameIdAsThePlayingOneEnds() {
    var earlier = StreamSessionRegistration.forStartOf(firstRegistration.streamSessionId());
    start(copyOf(firstRegistration));

    assertThat(streamsToEndAfter(earlier)).isEmpty();
    assertThat(playback.isOpen()).isTrue();

    assertThat(streamsToEndAfter(firstRegistration)).containsExactly(firstRegistration);
    assertThat(playback.isOpen()).isFalse();
  }

  @Test
  @DisplayName("Should close only while the playback session plays one of the closed media files")
  void shouldCloseOnlyWhileThePlaybackSessionPlaysOneOfTheClosedMediaFiles() {
    assertThat(playback.closeIfItPlaysOneOf(Set.of(UUID.randomUUID()))).isEqualTo(NOTHING);
    assertThat(playback.isOpen()).isTrue();

    assertThat(endedBy(playback.closeIfItPlaysOneOf(Set.of(START.mediaFileId()))))
        .containsExactly(firstRegistration);
    assertThat(playback.isOpen()).isFalse();
  }

  @Test
  @DisplayName("Should close only once nothing accessed the playback session within the retention")
  void shouldCloseOnlyOnceNothingAccessedThePlaybackSessionWithinTheRetention() {
    assertThat(playback.closeIfInactive(STARTED_AT.plus(RETENTION), RETENTION)).isEqualTo(NOTHING);
    assertThat(playback.isOpen()).isTrue();

    var later = STARTED_AT.plus(RETENTION).plusSeconds(1);
    assertThat(endedBy(playback.closeIfInactive(later, RETENTION)))
        .containsExactly(firstRegistration);
    assertThat(playback.isOpen()).isFalse();
  }

  @Test
  @DisplayName("Should change no decision when the client fetches audio of an unknown stream")
  void shouldChangeNoDecisionWhenTheClientFetchesAudioOfAnUnknownStream() {
    start(directPlayOf(firstRegistration));

    var step =
        playback.apply(
            new PlaybackSessionEvent.AudioTrackFetched(
                StreamSessionRegistration.forNewStreamSession(), FRENCH_STREAM));

    assertThat(step).isEqualTo(NOTHING);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Failure.class)
  @DisplayName(
      "Should retire the failed stream session and make the work's next format attempt current"
          + " when a failure ends it")
  void shouldRetireTheFailedStreamSessionAndMakeTheWorksNextFormatAttemptCurrentWhenAFailureEndsIt(
      Failure failure) {
    var failed = failure.output().of(playback.commandFor(firstRegistration).orElseThrow());
    start(failed);
    var before = playback.snapshot().orElseThrow();

    var step = report(failure.of(firstRegistration), failed);

    var after = playback.snapshot().orElseThrow();
    var expected =
        failure
            .endsPlaybackWith()
            .<PlaybackFormatAttempt>map(
                reason -> new PlaybackFormatAttempt.Failed(firstRegistration, reason))
            .orElseGet(() -> new PlaybackFormatAttempt.Pending(successorIn(step).orElseThrow()));
    assertThat(step)
        .isEqualTo(
            new NextStep.EndStreamSessions(
                Set.of(),
                NextStep.Announcement.BEFORE_THE_END,
                Optional.of(
                    new NextStep.Retirement(
                        firstRegistration, successorIn(step), NextStep.Place.ON_THE_EXECUTOR))));
    assertThat(after.currentFormatAttempt()).isEqualTo(expected);
    assertThat(owners.ownerOf(firstRegistration)).isEmpty();
    successorIn(step).ifPresent(next -> assertThat(owners.ownerOf(next)).contains(playback));
    assertKeptEveryFailedFormatAttempt(before, after, failure.name());
  }

  @Test
  @DisplayName(
      "Should keep what every failed format attempt taught in each later command when failures"
          + " follow each other")
  void shouldKeepWhatEveryFailedFormatAttemptTaughtInEachLaterCommandWhenFailuresFollowEachOther() {
    start(copyOf(firstRegistration));

    var afterTheCopy =
        failAndStart(
            new StreamSessionFailure.CopiedStreamsWithoutSamples(
                firstRegistration, Set.of(ENGLISH_STREAM), false),
            copyOf(firstRegistration),
            PlaybackSessionTransitionsTest::encodeOf);
    var afterTheH264Encode =
        failAndStart(
            formatErrorIn(afterTheCopy.getRegistration()),
            afterTheCopy,
            id -> encodeBuilder(id).transcodeDecision(fullTranscodeDecision("hevc")).build());
    var command =
        playback
            .commandFor(
                pendingAfter(
                    new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(
                        afterTheH264Encode.getRegistration()),
                    afterTheH264Encode))
            .orElseThrow();

    assertThat(command.streamsEndingEarly()).containsExactly(ENGLISH_STREAM);
    assertThat(command.excludedEncodeCodecFamilies()).containsExactly("h264");
    assertThat(command.excludedHardwareEncodeCodecFamilies()).containsExactly("hevc");
    assertThat(command.softwareContinuation().map(SoftwareContinuation::codecFamily))
        .contains("hevc");
  }

  @Test
  @DisplayName(
      "Should change nothing when a stream session that is not current fails or reports a format"
          + " error")
  void shouldChangeNothingWhenAStreamSessionThatIsNotCurrentFailsOrReportsAFormatError() {
    var session = copyOf(firstRegistration);
    start(session);
    var other = copyOf(StreamSessionRegistration.forNewStreamSession());

    assertThat(reportAFormatErrorIn(other.getRegistration())).isEqualTo(NOTHING);
    assertThat(report(Failure.A_COPY_OUTPUT_MISMATCH.of(other.getRegistration()), other))
        .isEqualTo(NOTHING);
    assertThat(playback.snapshot().orElseThrow().currentFormatAttempt())
        .isEqualTo(new PlaybackFormatAttempt.Ready(session));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("aroundOneTrackSwitch")
  @DisplayName(
      "Should keep one current format attempt, every failed format attempt and every stream session"
          + " named when the events around one track switch arrive in any order")
  void shouldKeepOneCurrentFormatAttemptWhenTheEventsAroundASwitchArriveInAnyOrder(
      Scenario scenario) {
    var orders = runEveryOrder(scenario, AROUND_A_SWITCH);

    assertThat(orders).isEqualTo(1008 + 144);
  }

  // The service ends the replaced encode without the playback session's lock, so every event can
  // arrive before the switch's stream session starts.
  @ParameterizedTest(name = "{0}")
  @MethodSource("aroundOneTrackSwitchFromAnEncode")
  @DisplayName(
      "Should keep one current format attempt, every failed format attempt and every stream session"
          + " named when an event arrives while a switch's replaced encode ends")
  void shouldKeepOneCurrentFormatAttemptWhenAnEventArrivesWhileTheReplacedEncodeEnds(
      Scenario scenario) {
    var orders = runEveryOrder(scenario, and(Event.ENCODE_ENDED, AROUND_A_SWITCH));

    assertThat(orders).isEqualTo(2240 + 280);
  }

  // The service looks up where the copied audio of the switch ends without the lock too.
  @ParameterizedTest(name = "{0}")
  @MethodSource("aroundOneTrackSwitchFromHls")
  @DisplayName(
      "Should keep one current format attempt, every failed format attempt and every stream session"
          + " named when an event arrives while the server looks up where the switch's audio ends")
  void shouldKeepOneCurrentFormatAttemptWhenAnEventArrivesDuringTheLookUp(Scenario scenario) {
    var orders = runEveryOrder(scenario, and(Event.LOOKED_UP, AROUND_A_SWITCH));

    assertThat(orders).isEqualTo(1680 + 210);
  }

  // The streaming service creates a recovery's stream session without the lock too.
  @ParameterizedTest(name = "{0}")
  @MethodSource("aroundOneTrackSwitchWithSlowRecoveries")
  @DisplayName(
      "Should keep one current format attempt, every failed format attempt and every stream session"
          + " named when an event arrives while a recovery's stream session starts")
  void shouldKeepOneCurrentFormatAttemptWhenAnEventArrivesWhileARecoveryStarts(Scenario scenario) {
    var orders = runEveryOrder(scenario, AROUND_A_SWITCH);

    assertThat(orders).isEqualTo(1008 + 144);
  }

  // The service ends a stream session after the switch's result and before the call answers.
  @ParameterizedTest(name = "{0}")
  @MethodSource("aroundOneTrackSwitch")
  @DisplayName(
      "Should answer with what plays, or with why the track does not, when an event arrives between"
          + " a switch's result and its answer")
  void shouldAnswerWithWhatPlaysWhenAnEventArrivesBetweenASwitchsResultAndItsAnswer(
      Scenario scenario) {
    var orders = runEveryOrder(scenario, and(Event.ANSWER, AROUND_A_SWITCH));

    assertThat(orders).isEqualTo(3360 + 420);
  }

  private static int runEveryOrder(Scenario scenario, List<Event> events) {
    var orders =
        Stream.of(ordersOf(events), ordersOf(without(events, Event.CLOSE)))
            .flatMap(List::stream)
            .toList();

    var completedSwitches = 0;
    for (var order : orders) {
      var run = new Run(scenario, order);
      order.forEach(run::apply);
      run.assertEveryCreatedStreamSessionIsCurrentOrNamedToEndOnceTheRecoveriesRan();
      if (run.completedTheSwitch()) {
        completedSwitches++;
      }
    }

    // Without a completed switch, the orders test nothing that follows one.
    if (scenario.switchEnd().result() == SwitchResult.STARTS) {
      assertThat(completedSwitches).as("orders that complete the switch").isPositive();
    }

    return orders.size();
  }

  private static Stream<Scenario> aroundOneTrackSwitchFromAnEncode() {
    return aroundOneTrackSwitch()
        .filter(scenario -> scenario.replacedFailure().output() == Output.ENCODE);
  }

  // Only HLS chooses an end, so a switch from direct play looks nothing up.
  private static Stream<Scenario> aroundOneTrackSwitchFromHls() {
    return aroundOneTrackSwitch()
        .filter(scenario -> scenario.replacedFailure().output() != Output.DIRECT_PLAY);
  }

  private static Stream<Scenario> aroundOneTrackSwitchWithSlowRecoveries() {
    return aroundOneTrackSwitch()
        .map(scenario ->
            scenario.toBuilder().recoveryStart(RecoveryStart.AROUND_THE_NEXT_EVENT).build());
  }

  // Every failure of the replaced stream session meets every end of the switch's stream session,
  // and each recovery start meets every value of both without running all three combined.
  private static Stream<Scenario> aroundOneTrackSwitch() {
    var replacedFailures = List.of(Failure.values());
    var switchEnds = switchEnds();
    var recoveryStarts =
        List.of(
            RecoveryStart.AFTER_THE_EVENT_THAT_RESERVED_IT,
            RecoveryStart.AFTER_THE_NEXT_EVENT,
            RecoveryStart.AFTER_THE_LAST_EVENT);
    return IntStream.range(0, replacedFailures.size())
        .boxed()
        .flatMap(replaced ->
            IntStream.range(0, switchEnds.size())
                .mapToObj(end ->
                    Scenario.builder()
                        .replacedFailure(replacedFailures.get(replaced))
                        .switchEnd(switchEnds.get(end))
                        .recoveryStart(recoveryStarts.get((replaced + end) % recoveryStarts.size()))
                        .build()));
  }

  // A switch's stream session that never starts cannot fail, and one that starts plays HLS.
  private static List<SwitchEnd> switchEnds() {
    var failures =
        Stream.of(Failure.values())
            .filter(failure -> failure.output() != Output.DIRECT_PLAY)
            .map(failure -> new SwitchEnd(SwitchResult.STARTS, Optional.of(failure)));
    var neverStarts =
        Stream.of(SwitchResult.FAILS_TO_START, SwitchResult.IS_REFUSED)
            .map(result -> new SwitchEnd(result, Optional.empty()));
    return Stream.concat(failures, neverStarts).toList();
  }

  // The switch's result, failure and first segment follow the request, the second request follows
  // the first, and the answer follows the result. A stream session starts after the encode that it
  // replaces ended, but the client can report it failed before that.
  private static List<List<Event>> ordersOf(List<Event> events) {
    if (events.isEmpty()) {
      return List.of(List.of());
    }

    return events.stream()
        .filter(event -> !event.followsTheRequest() || !events.contains(Event.REQUEST))
        .filter(event -> !event.followsTheLookUp() || !events.contains(Event.LOOKED_UP))
        .filter(event -> !event.followsTheEncodesEnd() || !events.contains(Event.ENCODE_ENDED))
        .filter(event -> event != Event.ANSWER || !events.contains(Event.SWITCH_RESULT))
        .flatMap(event -> ordersOf(without(events, event)).stream().map(later -> and(event, later)))
        .toList();
  }

  private static List<Event> without(List<Event> events, Event event) {
    return events.stream().filter(other -> other != event).toList();
  }

  private static List<Event> and(Event event, List<Event> events) {
    return Stream.concat(Stream.of(event), events.stream()).toList();
  }

  private StreamSession failTheFirstStreamSessionBeforeItsCreationReturns() {
    var recovery =
        pendingAfter(
            Failure.A_COPY_OUTPUT_MISMATCH.of(firstRegistration), copyOf(firstRegistration));
    return encodeBuilder(recovery).mediaProbe(PROBE_WITHOUT_SUBTITLE_TRACKS).build();
  }

  private StreamSession failAndStart(
      StreamSessionFailure failure,
      StreamSession failed,
      Function<StreamSessionRegistration, StreamSession> nextOutput) {
    var command = playback.commandFor(pendingAfter(failure, failed)).orElseThrow();
    var started = nextOutput.apply(command.registration());
    assertThat(start(started)).isEqualTo(ANNOUNCED);
    return started;
  }

  private NextStep start(StreamSession session) {
    return startIn(playback, session);
  }

  private static NextStep startIn(PlaybackSession playback, StreamSession session) {
    return playback.started(session, () -> true);
  }

  private NextStep refuse(
      StreamSessionRegistration registration, CreateStreamSessionRejection rejection) {
    return playback.apply(notStarted(registration, new NotStarted.Refused(rejection)));
  }

  private static PlaybackSessionEvent notStarted(
      StreamSessionRegistration registration, NotStarted cause) {
    return new PlaybackSessionEvent.StreamSessionNotStarted(
        registration, cause, StreamSessionRegistration.forNewStreamSession());
  }

  private static NextStep endingQuietly(StreamSessionRegistration registration) {
    return new NextStep.EndStreamSessions(
        Set.of(registration), NextStep.Announcement.NONE, Optional.empty());
  }

  private StreamSessionRegistration pendingAfter(
      StreamSessionFailure failure, StreamSession failed) {
    return successorIn(report(failure, failed)).orElseThrow();
  }

  private static StreamSessionRegistration startedBesideBy(NextStep step) {
    if (step instanceof NextStep.StartStreamSession(var beside)) {
      return beside;
    }

    throw new AssertionError("The switch starts beside what plays: " + step);
  }

  private static TrackSwitchRequest.Subtitle requestFor(
      SubtitleTrackChoice choice, UUID playingStreamSessionId) {
    return TrackSwitchRequest.Subtitle.builder()
        .id(TrackSwitchId.random())
        .streamSessionId(playingStreamSessionId)
        .track(new ChosenTrack.Subtitle(choice, VIEWER_POSITION))
        .next(StreamSessionRegistration.forNewStreamSession())
        .startAnswer(Optional.of(MAY_START))
        .build();
  }

  private static TrackSwitchRequest.Audio requestFor(
      int audioTrackPosition, UUID playingStreamSessionId) {
    return TrackSwitchRequest.Audio.builder()
        .id(TrackSwitchId.random())
        .streamSessionId(playingStreamSessionId)
        .selection(new SwitchPlaybackAudioTrackCommand.AtPosition(audioTrackPosition))
        .position(VIEWER_POSITION)
        .lookedUp(List.of())
        .next(StreamSessionRegistration.forNewStreamSession())
        .startAnswer(Optional.of(MAY_START))
        .build();
  }

  private NextStep reportAFormatErrorIn(StreamSessionRegistration registration) {
    return reportTo(playback, formatErrorIn(registration), Optional.empty());
  }

  private NextStep report(StreamSessionFailure failure, StreamSession session) {
    return reportTo(playback, failure, Optional.of(session));
  }

  private static NextStep reportTo(
      PlaybackSession playback, StreamSessionFailure failure, Optional<StreamSession> session) {
    var next = StreamSessionRegistration.forNewStreamSession();
    if (failure instanceof StreamSessionFailure.ClientReportedFormatError formatError) {
      return playback.apply(
          new PlaybackSessionEvent.FormatErrorReported(
              formatError.registration().streamSessionId(), formatError.reason(), next));
    }

    var reported =
        ReportedStreamSession.builder()
            .streamSession(session.map(StreamSession::facts))
            .endedNormally(false)
            .build();
    return playback.apply(new PlaybackSessionEvent.WorkerReportedFailure(failure, reported, next));
  }

  private static void assertKeptEveryFailedFormatAttempt(
      PlaybackSessionSnapshot before, PlaybackSessionSnapshot after, String moment) {
    var earlier = before.decisions();
    assertThat(after.formatAttemptCount())
        .as(moment)
        .isGreaterThanOrEqualTo(before.formatAttemptCount());
    assertThat(after.decisions()).as(moment).hasSizeGreaterThanOrEqualTo(earlier.size());
    assertThat(after.decisions().subList(0, earlier.size())).as(moment).isEqualTo(earlier);
  }

  private static PlaybackSession startOn(
      StreamSessionRegistration first, StreamSessionOwners owners) {
    return PlaybackSession.builder()
        .command(START)
        .requestedChoice(VideoQuality.AUTO)
        .viewerChoices(
            ViewerChoices.startingOn(
                new SubtitleTrackChoice.LanguagePreferences(), Optional.empty()))
        .first(FormatAttemptPlanner.planTheFirstFormatAttempt(first, VideoQuality.AUTO))
        .clock(Clock.fixed(STARTED_AT, ZoneOffset.UTC))
        .recoveryPolicy(new FormatRecoveryPolicy(3))
        .streamOwners(owners)
        .build();
  }

  private static PlaybackSession startedAgainOn(StreamSession playing) {
    return PlaybackSession.startedAgainBuilder()
        .id(START.playbackSessionId())
        .identity(START.identity())
        .playing(playing)
        .clock(Clock.fixed(STARTED_AT, ZoneOffset.UTC))
        .recoveryPolicy(new FormatRecoveryPolicy(3))
        .streamOwners(new StreamSessionOwners())
        .build();
  }

  private static StreamSessionFailure.ClientReportedFormatError formatErrorIn(
      StreamSessionRegistration registration) {
    return new StreamSessionFailure.ClientReportedFormatError(
        registration, PlaybackFormatFailure.UNSUPPORTED_FORMAT);
  }

  private static StreamSession directPlayOf(StreamSessionRegistration registration) {
    return directPlaySessionBuilder()
        .registration(registration)
        .mediaProbe(PROBE)
        .directPlayAudioTrackPosition(OptionalInt.of(ENGLISH_AUDIO))
        .build();
  }

  private Set<StreamSessionRegistration> streamsToEndAfter(StreamSessionRegistration ended) {
    return endedBy(playback.closeInOneStepWith(ended, () -> Optional.of(copyOf(ended))).nextStep());
  }

  private static Set<StreamSessionRegistration> endedBy(NextStep step) {
    return step instanceof NextStep.EndStreamSessions(var registrations, _, _)
        ? registrations
        : Set.of();
  }

  private static Optional<StreamSessionRegistration> successorIn(NextStep step) {
    return step instanceof NextStep.EndStreamSessions(_, _, var retirement)
        ? retirement.flatMap(NextStep.Retirement::successor)
        : Optional.empty();
  }

  private static StreamSession copyOf(StreamSessionRegistration registration) {
    return copySessionBuilder(PROBE).registration(registration).build();
  }

  private static StreamSession encodeOf(StreamSessionRegistration registration) {
    return encodeBuilder(registration).build();
  }

  private static StreamSession pqEncodeOf(StreamSessionRegistration registration) {
    return encodeBuilder(registration)
        .transcodeDecision(
            fullTranscodeDecisionBuilder("hevc")
                .videoEncodeFormat(EncodeFormat.hdr(VideoRange.PQ))
                .build())
        .build();
  }

  private static StreamSession.StreamSessionBuilder encodeBuilder(
      StreamSessionRegistration registration) {
    return defaultSessionBuilder()
        .registration(registration)
        .mediaProbe(PROBE)
        .transcodeDecision(fullTranscodeDecision("h264"));
  }

  // An h264 encode of the command's audio track as its rendition, with the other track as a
  // replacement audio track that a switch starts a stream session for.
  private static StreamSession encodeFor(CreateStreamSessionCommand command) {
    return encodeBuilder(command.registration())
        .transcodeDecision(
            fullTranscodeDecision("h264").toBuilder().audioDelivery(renditionsFor(command)).build())
        .build();
  }

  private static StreamSession copyFor(CreateStreamSessionCommand command) {
    var remux = copyOf(command.registration()).getTranscodeDecision();
    return copySessionBuilder(PROBE)
        .registration(command.registration())
        .playbackSessionId(command.playbackSessionId())
        .transcodeDecision(remux.toBuilder().audioDelivery(renditionsFor(command)).build())
        .build();
  }

  private static SessionAudioDelivery.Renditions renditionsFor(CreateStreamSessionCommand command) {
    var playing = command.audioTrackPosition().orElse(ENGLISH_AUDIO);
    var playingStream = playing == ENGLISH_AUDIO ? ENGLISH_STREAM : FRENCH_STREAM;
    var otherStream = playing == ENGLISH_AUDIO ? FRENCH_STREAM : ENGLISH_STREAM;
    return SessionAudioDelivery.Renditions.builder()
        .defaultTrackStreamIndex(playingStream)
        .renditions(List.of(new AudioRendition(playingStream, AudioDecision.stereoAac())))
        .replacementAudioTrackStreamIndexes(List.of(otherStream))
        .build();
  }

  private static StreamInfo subtitleStream(String codec, int index) {
    return StreamInfo.builder()
        .index(index)
        .codecType("subtitle")
        .codec(Optional.of(codec))
        .language(Optional.of("eng"))
        .build();
  }

  /** What a stream session plays. A switch replaces direct play and a copy beside them. */
  enum Output {
    DIRECT_PLAY,
    COPY,
    ENCODE;

    StreamSession of(CreateStreamSessionCommand command) {
      return switch (this) {
        case DIRECT_PLAY -> directPlayOf(command.registration());
        case COPY -> copyFor(command);
        case ENCODE -> encodeFor(command);
      };
    }
  }

  enum Failure {
    THE_CLIENTS_FORMAT_ERROR_IN_A_DIRECT_PLAY(Output.DIRECT_PLAY),
    THE_CLIENTS_FORMAT_ERROR_IN_A_COPY(Output.COPY),
    A_COPY_OUTPUT_MISMATCH(Output.COPY),
    COPIED_AUDIO_WITHOUT_SAMPLES(Output.COPY),
    THE_CLIENTS_FORMAT_ERROR_IN_AN_ENCODE(Output.ENCODE),
    A_HARDWARE_ENCODER_FAILURE(Output.ENCODE),
    AN_INVALID_SPECIFICATION(Output.ENCODE);

    private final Output output;

    Failure(Output output) {
      this.output = output;
    }

    Output output() {
      return output;
    }

    StreamSessionFailure of(StreamSessionRegistration registration) {
      return switch (this) {
        case THE_CLIENTS_FORMAT_ERROR_IN_A_DIRECT_PLAY,
            THE_CLIENTS_FORMAT_ERROR_IN_A_COPY,
            THE_CLIENTS_FORMAT_ERROR_IN_AN_ENCODE ->
            formatErrorIn(registration);
        case A_COPY_OUTPUT_MISMATCH ->
            new StreamSessionFailure.CopyFailed(
                registration, new PlaybackSessionFailure.OutputMismatch());
        case COPIED_AUDIO_WITHOUT_SAMPLES ->
            new StreamSessionFailure.CopiedStreamsWithoutSamples(
                registration, Set.of(ENGLISH_STREAM), false);
        case A_HARDWARE_ENCODER_FAILURE ->
            new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(registration);
        case AN_INVALID_SPECIFICATION ->
            new StreamSessionFailure.TranscodeFailedTerminally(
                registration, new PlaybackSessionFailure.InvalidSpecification());
      };
    }

    boolean isTheClientsReport() {
      return this == THE_CLIENTS_FORMAT_ERROR_IN_A_DIRECT_PLAY
          || this == THE_CLIENTS_FORMAT_ERROR_IN_A_COPY
          || this == THE_CLIENTS_FORMAT_ERROR_IN_AN_ENCODE;
    }

    // The first format attempt leaves budget for a recovery, so only a terminal failure ends it.
    Optional<PlaybackSessionFailure> endsPlaybackWith() {
      return switch (this) {
        case AN_INVALID_SPECIFICATION ->
            Optional.of(new PlaybackSessionFailure.InvalidSpecification());
        case THE_CLIENTS_FORMAT_ERROR_IN_A_DIRECT_PLAY,
            THE_CLIENTS_FORMAT_ERROR_IN_A_COPY,
            A_COPY_OUTPUT_MISMATCH,
            COPIED_AUDIO_WITHOUT_SAMPLES,
            THE_CLIENTS_FORMAT_ERROR_IN_AN_ENCODE,
            A_HARDWARE_ENCODER_FAILURE ->
            Optional.empty();
      };
    }
  }

  enum SwitchResult {
    STARTS,
    FAILS_TO_START,
    IS_REFUSED
  }

  /** When the executor starts a recovery that a failure reserved. */
  enum RecoveryStart {
    AFTER_THE_EVENT_THAT_RESERVED_IT,
    AFTER_THE_NEXT_EVENT,
    AFTER_THE_LAST_EVENT,
    /** It gets its command at once, and its stream session has started after the next event. */
    AROUND_THE_NEXT_EVENT
  }

  enum Event {
    REQUEST,
    LOOKED_UP,
    ENCODE_ENDED,
    SWITCH_RESULT,
    ANSWER,
    REPLACED_FAILS,
    SWITCH_FAILS,
    FIRST_SEGMENT,
    SECOND_REQUEST,
    CLOSE;

    boolean followsTheRequest() {
      return this == LOOKED_UP
          || this == ENCODE_ENDED
          || this == SWITCH_RESULT
          || this == ANSWER
          || this == SWITCH_FAILS
          || this == FIRST_SEGMENT
          || this == SECOND_REQUEST;
    }

    // The switch has a stream session only after the look-up.
    boolean followsTheLookUp() {
      return this == SWITCH_RESULT || this == SWITCH_FAILS || this == FIRST_SEGMENT;
    }

    boolean followsTheEncodesEnd() {
      return this == SWITCH_RESULT || this == FIRST_SEGMENT;
    }
  }

  record SwitchEnd(@NonNull SwitchResult result, @NonNull Optional<Failure> failure) {
    Output output() {
      return failure.map(Failure::output).orElse(Output.ENCODE);
    }
  }

  @Builder(toBuilder = true)
  record Scenario(
      @NonNull Failure replacedFailure,
      @NonNull SwitchEnd switchEnd,
      @NonNull RecoveryStart recoveryStart) {}

  /**
   * One order of events around a switch to French audio. It does with each piece of work what the
   * service does, and checks the playback session after every event.
   */
  private static final class Run {
    private final StreamSessionOwners runOwners = new StreamSessionOwners();
    private final StreamSessionRegistration firstStream =
        StreamSessionRegistration.forNewStreamSession();
    private final PlaybackSession session = startOn(firstStream, runOwners);
    private final Map<StreamSessionRegistration, StreamSession> created = new HashMap<>();
    private final Set<StreamSessionRegistration> planned = new HashSet<>();
    private final Set<StreamSessionRegistration> namedToEnd = new HashSet<>();
    private final Deque<NextStep.Retirement> queuedRecoveries = new ArrayDeque<>();
    private final Deque<CreateStreamSessionCommand> startingRecoveries = new ArrayDeque<>();
    private final Scenario scenario;
    private final List<Event> order;
    private final ExpectedPlayback expected;
    private Optional<TrackSwitchRequest.Audio> requestLookedUp = Optional.empty();
    private Optional<TrackSwitchId> switchBeside = Optional.empty();
    private Optional<TrackSwitchId> switchWhileTheEncodeEnds = Optional.empty();
    private Optional<TrackSwitchId> switchAfterTheEncode = Optional.empty();
    private Optional<StreamSessionRegistration> switchStream = Optional.empty();
    private Optional<TrackSwitchId> switchToAnswer = Optional.empty();
    private Optional<Set<StreamSessionRegistration>> closedWith = Optional.empty();
    private Optional<CreateStreamSessionCommand> lastCommand = Optional.empty();
    private VideoFormatConstraint narrowestConstraint =
        VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE;
    private PlaybackSessionSnapshot last;
    private Optional<PlaybackFormatAttempt> lastAnnounced;
    private boolean completedBeside;
    private boolean playedAfterTheEncode;

    private Run(Scenario scenario, List<Event> order) {
      this.scenario = scenario;
      this.order = order;
      expected = new ExpectedPlayback(scenario);
      runOwners.add(firstStream, session);
      planned.add(firstStream);
      var first = scenario.replacedFailure().output().of(commandFor(firstStream).orElseThrow());
      created.put(firstStream, first);
      assertThat(startIn(session, first)).isEqualTo(ANNOUNCED);
      last = session.snapshot().orElseThrow();
      lastAnnounced = Optional.of(last.currentFormatAttempt());
    }

    private void apply(Event event) {
      var reservedBefore = queuedRecoveries.size();
      var startingBefore = startingRecoveries.size();
      switch (event) {
        case REQUEST -> requestTheSwitch(request(FRENCH_AUDIO));
        case LOOKED_UP -> tellWhatTheServerLookedUp();
        case ENCODE_ENDED -> switchWhileTheEncodeEnds.ifPresent(this::startAfterTheEncode);
        case SWITCH_RESULT -> endTheSwitch();
        case ANSWER -> answerTheSwitch();
        case REPLACED_FAILS -> {
          expected.replacedFails();
          fail(scenario.replacedFailure().of(firstStream));
        }
        case SWITCH_FAILS -> switchStream.ifPresent(this::failTheSwitch);
        case FIRST_SEGMENT ->
            switchStream.ifPresent(id -> {
              expected.switchStoresItsFirstSegment();
              session.apply(new PlaybackSessionEvent.MediaSegmentStored(id));
            });
        case SECOND_REQUEST -> requestASecondSwitch();
        case CLOSE -> close();
      }

      finishStartingRecoveries(startingBefore);
      var due =
          switch (scenario.recoveryStart()) {
            case AFTER_THE_EVENT_THAT_RESERVED_IT, AROUND_THE_NEXT_EVENT -> Integer.MAX_VALUE;
            case AFTER_THE_NEXT_EVENT -> reservedBefore;
            case AFTER_THE_LAST_EVENT -> 0;
          };
      startQueuedRecoveries(due);

      assertOneCurrentFormatAttemptAndEveryFailure(event);
    }

    private void requestTheSwitch(TrackSwitchRequest.Audio request) {
      switch (announced(session.request(request))) {
        case NextStep.DoNothing(), NextStep.AnnounceChange() ->
            assertThatNothingStarted(request, "the request");
        case NextStep.LookUpCopiedAudioEnd(var asking, var query) ->
            lookUp(asking.with(new CopiedAudioEnd(query, Optional.empty())).with(MAY_START));
        case NextStep.AskWhetherItMayStart _ ->
            throw new AssertionError(described("the request brings that answer"));
        case NextStep.StartStreamSession(var beside) -> openBeside(request.id(), beside);
        case NextStep.EndStreamSessions(_, _, var encode) ->
            openAfterTheEncode(request.id(), encode.orElseThrow());
      }
    }

    // The service asks without the lock. An order without that event answers at once.
    private void lookUp(TrackSwitchRequest.Audio answered) {
      assertThat(answered.lookedUp()).as(described("the look-ups of one request")).hasSize(1);
      requestLookedUp = Optional.of(answered);
      if (!order.contains(Event.LOOKED_UP)) {
        requestTheSwitchAgain();
      }
    }

    // A request that comes after another event can find nothing that plays.
    private void tellWhatTheServerLookedUp() {
      if (order.getFirst() == Event.REQUEST) {
        assertThat(requestLookedUp).as(described("the look-up of the request")).isPresent();
      }

      requestTheSwitchAgain();
    }

    private void requestTheSwitchAgain() {
      var answered = requestLookedUp;
      requestLookedUp = Optional.empty();
      answered.ifPresent(this::requestTheSwitch);
    }

    private void requestASecondSwitch() {
      var request = request(ENGLISH_AUDIO);
      switch (announced(session.request(request))) {
        case NextStep.DoNothing(), NextStep.AnnounceChange() ->
            assertThatNothingStarted(request, "the second request");
        case NextStep.LookUpCopiedAudioEnd _ ->
            throw new AssertionError(described("the source gives English no end"));
        case NextStep.AskWhetherItMayStart _ ->
            throw new AssertionError(described("the request brings that answer"));
        case NextStep.StartStreamSession(var beside) -> {
          expected.secondSwitchStarts();
          create(beside, Output.ENCODE);
          carryOut(startIn(session, returned(created.get(beside))));
          assertTheSecondSwitchTook(request.id());
        }
        case NextStep.EndStreamSessions(_, _, var encode) -> {
          expected.secondSwitchStarts();
          retire(encode.orElseThrow());
          assertTheSecondSwitchTook(request.id());
        }
      }
    }

    private TrackSwitchRequest.Audio request(int audioTrackPosition) {
      return requestFor(audioTrackPosition, last.currentFormatAttempt().streamSessionId());
    }

    // A request that starts no stream session leaves the current format attempt as it is. What
    // plays is its answer, unless playback ended or left the stream session that it names.
    private void assertThatNothingStarted(TrackSwitchRequest.Audio named, String request) {
      var id = named.id();
      var snapshot = session.snapshot();
      var expected =
          whatEndedPlayback(snapshot)
              .or(() -> whatReplaced(named.streamSessionId(), snapshot.orElseThrow()))
              .<Outcome<PlaybackSessionSnapshot, TrackSwitchError>>map(Outcome::rejected)
              .orElseGet(() -> Outcome.accepted(snapshot.orElseThrow()));
      assertThat(session.takeAnswerTo(id)).as(described(request)).isEqualTo(expected);
      session.apply(new PlaybackSessionEvent.TrackSwitchAnswered(id));
      snapshot.ifPresent(now ->
          assertThat(now.currentFormatAttempt())
              .as(described(request))
              .isEqualTo(last.currentFormatAttempt()));
    }

    private static Optional<TrackSwitchError> whatReplaced(
        UUID named, PlaybackSessionSnapshot now) {
      return now.currentFormatAttempt().streamSessionId().equals(named)
          ? Optional.empty()
          : Optional.of(new TrackSwitchError.StreamSessionReplaced(now));
    }

    private static Optional<TrackSwitchError> whatEndedPlayback(
        Optional<PlaybackSessionSnapshot> snapshot) {
      if (snapshot.isEmpty()) {
        return Optional.of(new TrackSwitchError.PlaybackSessionClosed());
      }

      return snapshot.get().currentFormatAttempt()
              instanceof PlaybackFormatAttempt.Failed(_, var reason)
          ? Optional.of(new TrackSwitchError.PlaybackSessionFailed(reason))
          : Optional.empty();
    }

    // A stream session that starts exists before the switch hears of it, so its failure and its
    // first segment can reach the playback session first.
    private void openBeside(TrackSwitchId id, StreamSessionRegistration beside) {
      assertThat(closedWith).as(described("a start after the close")).isEmpty();
      expected.switchStartsBeside();
      create(beside, scenario.switchEnd().output());
      switchBeside = Optional.of(id);
      switchStream = Optional.of(beside);
      if (scenario.switchEnd().result() != SwitchResult.STARTS) {
        created.remove(beside);
      }
    }

    // The encode ends before the switch's stream session starts. An order without that event ends
    // it at once.
    private void openAfterTheEncode(TrackSwitchId id, NextStep.Retirement encode) {
      assertThat(closedWith).as(described("work after the close")).isEmpty();
      expected.switchBecomesCurrent();
      name(encode.retired());
      var next = encode.successor().orElseThrow();
      planned.add(next);
      switchStream = Optional.of(next);
      switchWhileTheEncodeEnds = Optional.of(id);
      if (!order.contains(Event.ENCODE_ENDED)) {
        startAfterTheEncode(id);
      }
    }

    // As the service does, a switch that lost its place while the encode ended starts nothing. The
    // streaming service creates its stream session while other events reach the playback session.
    private void startAfterTheEncode(TrackSwitchId id) {
      switchWhileTheEncodeEnds = Optional.empty();
      var command = commandFor(switchStream.orElseThrow());
      if (command.isEmpty()) {
        nameTheResult(id);
        return;
      }

      switchAfterTheEncode = Optional.of(id);
      if (scenario.switchEnd().result() == SwitchResult.STARTS) {
        created.put(command.get().registration(), scenario.switchEnd().output().of(command.get()));
      }
    }

    private void endTheSwitch() {
      if (switchBeside.isPresent() || switchAfterTheEncode.isPresent()) {
        expected.switchEnds();
      }

      switchBeside.ifPresent(this::endTheSwitchBeside);
      switchAfterTheEncode.ifPresent(this::endTheSwitchAfterTheEncode);
    }

    private void endTheSwitchBeside(TrackSwitchId id) {
      var beside = switchStream.orElseThrow();
      carryOut(resultOf(beside));
      completedBeside = plays(beside);
      switchBeside = Optional.empty();
      nameTheResult(id);
    }

    private void endTheSwitchAfterTheEncode(TrackSwitchId id) {
      var nextRegistration = switchStream.orElseThrow();
      carryOut(resultOf(nextRegistration));
      playedAfterTheEncode = plays(nextRegistration);
      switchAfterTheEncode = Optional.empty();
      nameTheResult(id);
    }

    private NextStep resultOf(StreamSessionRegistration registration) {
      return switch (scenario.switchEnd().result()) {
        case STARTS -> startIn(session, returned(created.get(registration)));
        case FAILS_TO_START ->
            session.apply(notStarted(registration, new NotStarted.FailedToStart()));
        case IS_REFUSED ->
            session.apply(notStarted(registration, new NotStarted.Refused(NO_CAPACITY)));
      };
    }

    private boolean plays(StreamSessionRegistration registration) {
      return session
          .snapshot()
          .map(PlaybackSessionSnapshot::currentFormatAttempt)
          .filter(PlaybackFormatAttempt.Ready.class::isInstance)
          .filter(playing -> playing.registration().equals(registration))
          .isPresent();
    }

    // A stream session runs once its creation returns, also when it was named to end before that.
    // One that nothing waits for any more therefore has to be named again.
    private StreamSession returned(StreamSession started) {
      namedToEnd.remove(started.getRegistration());
      return started;
    }

    // A switch replaces direct play and a copy beside them, and an encode only after it ended.
    private boolean completedTheSwitch() {
      return scenario.replacedFailure().output() == Output.ENCODE
          ? playedAfterTheEncode
          : completedBeside;
    }

    // The second switch's stream session starts within its call, so nothing can fail it first.
    private void assertTheSecondSwitchTook(TrackSwitchId id) {
      var now = session.snapshot().orElseThrow();
      assertThat(session.takeAnswerTo(id))
          .as(described("the second answer"))
          .isEqualTo(Outcome.accepted(now));
      session.apply(new PlaybackSessionEvent.TrackSwitchAnswered(id));
      assertThat(now.chosenAudioTrackPosition())
          .as(described("the second"))
          .hasValue(ENGLISH_AUDIO);
    }

    // An order without the answer's event answers at once.
    private void nameTheResult(TrackSwitchId id) {
      switchToAnswer = Optional.of(id);
      if (!order.contains(Event.ANSWER)) {
        answerTheSwitch();
      }
    }

    private void answerTheSwitch() {
      if (switchToAnswer.isEmpty()) {
        return;
      }

      var id = switchToAnswer.get();
      var answer =
          expected
              .whyTheSwitchFails()
              .<Outcome<PlaybackSessionSnapshot, TrackSwitchError>>map(Outcome::rejected)
              .orElseGet(() -> Outcome.accepted(session.snapshot().orElseThrow()));
      assertThat(session.takeAnswerTo(id)).as(described("the answer")).isEqualTo(answer);
      session.apply(new PlaybackSessionEvent.TrackSwitchAnswered(id));
      switchToAnswer = Optional.empty();
    }

    // Only the client can report a stream session failed before it was created, because the change
    // that the service announced already names it.
    private void failTheSwitch(StreamSessionRegistration id) {
      scenario
          .switchEnd()
          .failure()
          .filter(failure -> failure.isTheClientsReport() || created.containsKey(id))
          .ifPresent(failure -> {
            expected.switchFails(failure);
            fail(failure.of(id));
          });
    }

    private void fail(StreamSessionFailure failure) {
      var failed = Optional.ofNullable(created.get(failure.registration()));
      carryOut(reportTo(session, failure, failed));
    }

    // Does what the service does with a step, except that the scenario times the recoveries.
    private void carryOut(NextStep step) {
      switch (announced(step)) {
        case NextStep.DoNothing(), NextStep.AnnounceChange() -> {
          // No stream session starts or ends.
        }
        case NextStep.LookUpCopiedAudioEnd _,
            NextStep.AskWhetherItMayStart _,
            NextStep.StartStreamSession _ ->
            throw new AssertionError(described("only a request leads to " + step));
        case NextStep.EndStreamSessions(var registrations, _, var retirement) -> {
          registrations.forEach(this::name);
          retirement.ifPresent(this::retire);
        }
      }
    }

    // A client reads what plays again only after an announcement, so each step that changed the
    // current format attempt or closed the playback session has to make one.
    private NextStep announced(NextStep step) {
      var current = session.snapshot().map(PlaybackSessionSnapshot::currentFormatAttempt);
      if (!current.equals(lastAnnounced)) {
        assertThat(announces(step)).as(described("the announcement of " + current)).isTrue();
      }

      lastAnnounced = current;
      return step;
    }

    private static boolean announces(NextStep step) {
      return switch (step) {
        case NextStep.AnnounceChange() -> true;
        case NextStep.EndStreamSessions(_, var announcement, _) ->
            announcement != Announcement.NONE;
        case NextStep.DoNothing(),
            NextStep.LookUpCopiedAudioEnd _,
            NextStep.AskWhetherItMayStart _,
            NextStep.StartStreamSession _ ->
            false;
      };
    }

    // Work that a transition returns after the close would start what the close ended.
    private void retire(NextStep.Retirement retirement) {
      assertThat(closedWith).as(described("work after the close")).isEmpty();
      retirement.successor().ifPresent(planned::add);
      switch (retirement.place()) {
        case IN_THE_CALL -> commandAfterTheEndOf(retirement).ifPresent(this::finishTheStart);
        case ON_THE_EXECUTOR -> queuedRecoveries.add(retirement);
      }
    }

    // The oldest first, and also the work that a started recovery queues while the count lasts.
    private void startQueuedRecoveries(int count) {
      for (var started = 0; started < count && !queuedRecoveries.isEmpty(); started++) {
        var start = commandAfterTheEndOf(queuedRecoveries.poll());
        if (scenario.recoveryStart() == RecoveryStart.AROUND_THE_NEXT_EVENT) {
          start.ifPresent(startingRecoveries::add);
        } else {
          start.ifPresent(this::finishTheStart);
        }
      }
    }

    private void finishStartingRecoveries(int count) {
      for (var finished = 0; finished < count; finished++) {
        finishTheStart(startingRecoveries.poll());
      }
    }

    // As the service does, a recovery starts nothing once the playback session closed, and a
    // stream session whose format attempt another one replaced meanwhile is never created.
    private Optional<CreateStreamSessionCommand> commandAfterTheEndOf(
        NextStep.Retirement retirement) {
      if (!session.isOpen()) {
        return Optional.empty();
      }

      name(retirement.retired());
      return retirement.successor().flatMap(this::commandFor);
    }

    private void finishTheStart(CreateStreamSessionCommand command) {
      var started = Output.ENCODE.of(command);
      created.put(command.registration(), started);
      carryOut(startIn(session, returned(started)));
    }

    private Optional<CreateStreamSessionCommand> commandFor(StreamSessionRegistration next) {
      var command = session.commandFor(next).map(this::remember);
      command.ifPresent(this::assertTheVideoFormatNeverWidens);
      return command;
    }

    private void create(StreamSessionRegistration beside, Output output) {
      planned.add(beside);
      created.put(beside, output.of(commandFor(beside).orElseThrow()));
    }

    // What a failure ruled out for the video stays ruled out. An encode that continues in software
    // only encodes, so its command does not tell what the failures left open.
    private void assertTheVideoFormatNeverWidens(CreateStreamSessionCommand command) {
      var constraint = command.videoFormatConstraint();
      assertThat(constraint)
          .as(described("the command of " + command.registration()))
          .isGreaterThanOrEqualTo(narrowestConstraint);
      if (constraint != VideoFormatConstraint.ENCODE_ONLY
          || command.softwareContinuation().isEmpty()) {
        narrowestConstraint = constraint;
      }
    }

    // Every failed format attempt stays in the history, so no later command forgets what an
    // earlier command excluded or ended early.
    private CreateStreamSessionCommand remember(CreateStreamSessionCommand command) {
      lastCommand.ifPresent(earlier -> {
        assertThat(command.excludedEncodeCodecFamilies())
            .as(described("the command of " + command.registration()))
            .containsAll(earlier.excludedEncodeCodecFamilies());
        assertThat(command.excludedEncodeFormats())
            .as(described("the command of " + command.registration()))
            .containsAll(earlier.excludedEncodeFormats());
        assertThat(command.excludedHardwareEncodeCodecFamilies())
            .as(described("the command of " + command.registration()))
            .containsAll(earlier.excludedHardwareEncodeCodecFamilies());
        assertThat(command.streamsEndingEarly())
            .as(described("the command of " + command.registration()))
            .containsAll(earlier.streamsEndingEarly());
      });
      lastCommand = Optional.of(command);
      assertThat(command.audioTrackPosition().orElse(ENGLISH_AUDIO))
          .as(described("the track in the command of " + command.registration()))
          .isEqualTo(expected.nextAudioTrack());
      return command;
    }

    private void close() {
      expected.closes();
      var toEnd = endedBy(announced(session.apply(new PlaybackSessionEvent.Closed())));
      if (closedWith.isPresent()) {
        assertThat(toEnd).as(described("a second close")).isEmpty();
        return;
      }

      assertThat(planned).as(described("the close")).containsAll(toEnd);
      assertThat(toEnd).as(described("the close")).containsAll(live());
      namedToEnd.addAll(toEnd);
      closedWith = Optional.of(Set.copyOf(namedToEnd));
    }

    private void name(StreamSessionRegistration registration) {
      assertThat(planned).as(described("work naming " + registration)).contains(registration);
      namedToEnd.add(registration);
    }

    private void assertOneCurrentFormatAttemptAndEveryFailure(Event event) {
      var snapshot = session.snapshot();
      var first = created.get(firstStream);
      var original = new PlaybackFormatAttempt.Ready(first);
      if (snapshot.isEmpty() || !snapshot.get().currentFormatAttempt().equals(original)) {
        assertThat(session.chosenAudioFor(first)).as(described(event)).isEmpty();
      }

      if (closedWith.isPresent()) {
        assertThat(snapshot).as(described(event)).isEmpty();
        assertThat(namedToEnd).as(described(event)).isEqualTo(closedWith.get());
        assertThat(planned)
            .as(described(event))
            .allMatch(id -> runOwners.ownerOfAFailedStreamSession(id).isEmpty());
        return;
      }

      var now = snapshot.orElseThrow();
      assertThat(live()).as(described(event)).isSubsetOf(mayLive(now));
      assertKeptEveryFailedFormatAttempt(last, now, described(event));
      assertPlaysWhatIsExpected(now);
      last = now;
    }

    private void assertPlaysWhatIsExpected(PlaybackSessionSnapshot now) {
      var ended =
          now.currentFormatAttempt() instanceof PlaybackFormatAttempt.Failed(_, var reason)
              ? Optional.of(reason)
              : Optional.<PlaybackSessionFailure>empty();
      assertThat(ended).as(described("what ended playback")).isEqualTo(expected.endOfPlayback);
      if (now.currentFormatAttempt() instanceof PlaybackFormatAttempt.Ready) {
        assertThat(now.chosenAudioTrackPosition().orElse(ENGLISH_AUDIO))
            .as(described("the playing track"))
            .isEqualTo(expected.audioTrack);
      }
    }

    // The current format attempt's stream session lives, and so does a stream session that a
    // switch or a queued recovery has not ended yet.
    private Set<StreamSessionRegistration> mayLive(PlaybackSessionSnapshot now) {
      var mayLive = new HashSet<StreamSessionRegistration>();
      mayLive.add(now.currentFormatAttempt().registration());
      switchBeside.flatMap(_ -> switchStream).ifPresent(mayLive::add);
      switchAfterTheEncode.flatMap(_ -> switchStream).ifPresent(mayLive::add);
      queuedRecoveries.forEach(retirement -> mayLive.add(retirement.retired()));
      return mayLive;
    }

    private void assertEveryCreatedStreamSessionIsCurrentOrNamedToEndOnceTheRecoveriesRan() {
      switchWhileTheEncodeEnds.ifPresent(this::startAfterTheEncode);
      while (!startingRecoveries.isEmpty() || !queuedRecoveries.isEmpty()) {
        finishStartingRecoveries(startingRecoveries.size());
        startQueuedRecoveries(Integer.MAX_VALUE);
      }

      if (closedWith.isPresent()) {
        assertThat(live()).as(described("the end")).isEmpty();
        return;
      }

      assertThat(live())
          .as(described("the end"))
          .isEqualTo(livesAtTheEnd(session.snapshot().orElseThrow().currentFormatAttempt()));
    }

    // A playback session that failed ends every stream session.
    private static Set<StreamSessionRegistration> livesAtTheEnd(PlaybackFormatAttempt current) {
      return switch (current) {
        case PlaybackFormatAttempt.Failed _ -> Set.of();
        case PlaybackFormatAttempt.Ready _, PlaybackFormatAttempt.Pending _ ->
            Set.of(current.registration());
      };
    }

    private Set<StreamSessionRegistration> live() {
      var live = new HashSet<>(created.keySet());
      live.removeAll(namedToEnd);
      return live;
    }

    private String described(Object moment) {
      return "%s after %s in %s".formatted(moment, order, scenario);
    }
  }

  /**
   * What the viewer hears and what the switch answers in one order of events. It is told of the
   * events and never asks the playback session, so the two can disagree.
   */
  @RequiredArgsConstructor
  private static final class ExpectedPlayback {
    private final Scenario scenario;
    private int audioTrack = ENGLISH_AUDIO;
    private boolean replacedIsCurrent = true;
    private boolean switchIsCurrent;
    private boolean switchStartsBeside;
    private boolean switchStarted;
    private boolean switchStoredASegment;
    private boolean switchFailedBeside;
    private boolean recoveryWaitsForTheSwitch;
    private boolean closed;
    private Optional<PlaybackSessionFailure> endOfPlayback = Optional.empty();
    private Optional<TrackSwitchError> switchFailure = Optional.empty();

    // What ended playback comes first, and only then why the switch's own stream session does not
    // play (ADR 0106).
    private Optional<TrackSwitchError> whyTheSwitchFails() {
      if (closed) {
        return switchFailure.or(() -> Optional.of(new TrackSwitchError.PlaybackSessionClosed()));
      }

      return endOfPlayback
          .<TrackSwitchError>map(TrackSwitchError.PlaybackSessionFailed::new)
          .or(() -> switchFailure);
    }

    // The earlier track plays on while the switch's own starts beside it.
    private int nextAudioTrack() {
      return switchStartsBeside ? FRENCH_AUDIO : audioTrack;
    }

    private void switchStartsBeside() {
      switchStartsBeside = true;
    }

    private void switchStoresItsFirstSegment() {
      switchStoredASegment = true;
    }

    private void switchBecomesCurrent() {
      replacedIsCurrent = false;
      switchIsCurrent = true;
      audioTrack = FRENCH_AUDIO;
    }

    private void secondSwitchStarts() {
      switchIsCurrent = false;
      audioTrack = ENGLISH_AUDIO;
    }

    private void closes() {
      closed = true;
      replacedIsCurrent = false;
      switchIsCurrent = false;
    }

    private void replacedFails() {
      recoveryWaitsForTheSwitch = replacedIsCurrent && switchStartsBeside;
      if (replacedIsCurrent && !switchStartsBeside) {
        recoverFrom(scenario.replacedFailure());
      }
    }

    // The client reports what it plays, or a start that can still return to English. Audio without
    // samples ends early (ADR 0094) and software takes over from a hardware encoder (ADR 0100), so
    // neither gives up the track.
    private void switchFails(Failure failure) {
      var continuesInSoftware = failure == Failure.A_HARDWARE_ENCODER_FAILURE;
      if (switchStartsBeside) {
        switchFailedBeside = !failure.isTheClientsReport() && !continuesInSoftware;
        return;
      }

      var isTooEarly = failure.isTheClientsReport() && switchStoredASegment && !switchStarted;
      if (!switchIsCurrent || isTooEarly) {
        return;
      }

      if (switchStoredASegment
          || continuesInSoftware
          || failure == Failure.COPIED_AUDIO_WITHOUT_SAMPLES) {
        recoverFrom(failure);
      } else {
        returnToEnglish(new TrackSwitchError.StreamSessionFailed());
      }
    }

    private void switchEnds() {
      var result = scenario.switchEnd().result();
      switchStarted = result == SwitchResult.STARTS;
      if (switchStartsBeside) {
        endBeside(failureOf(result));
      } else if (result == SwitchResult.IS_REFUSED) {
        returnToEnglish(failureOf(result));
      } else if (switchIsCurrent && !switchStarted && switchStoredASegment) {
        endOfPlayback = Optional.of(new PlaybackSessionFailure.StartupFailed());
      } else if (switchIsCurrent && !switchStarted) {
        returnToEnglish(failureOf(result));
      }
    }

    // Beside what plays, a switch that never started names its own failure even after the close.
    // That is today's answer and no rule of an ADR.
    private void endBeside(TrackSwitchError failure) {
      switchStartsBeside = false;
      if (closed) {
        switchFailure = Optional.of(failure).filter(_ -> !switchStarted);
        return;
      }

      // Playing the output that just failed would fail again.
      var repeatsTheFailedOutput =
          recoveryWaitsForTheSwitch
              && scenario.switchEnd().output() == scenario.replacedFailure().output();
      if (switchStarted && !switchFailedBeside && !repeatsTheFailedOutput) {
        switchBecomesCurrent();
        return;
      }

      if (recoveryWaitsForTheSwitch) {
        audioTrack = FRENCH_AUDIO;
        recoverFrom(scenario.replacedFailure());
        return;
      }

      switchFailure = Optional.of(failure);
    }

    private void recoverFrom(Failure failure) {
      replacedIsCurrent = false;
      switchIsCurrent = false;
      endOfPlayback = failure.endsPlaybackWith();
    }

    private void returnToEnglish(TrackSwitchError failure) {
      switchIsCurrent = false;
      audioTrack = ENGLISH_AUDIO;
      switchFailure = Optional.of(failure);
    }

    private static TrackSwitchError failureOf(SwitchResult result) {
      return switch (result) {
        case IS_REFUSED -> new TrackSwitchError.StreamSessionRefused(NO_CAPACITY);
        case STARTS, FAILS_TO_START -> new TrackSwitchError.StreamSessionFailed();
      };
    }
  }
}
