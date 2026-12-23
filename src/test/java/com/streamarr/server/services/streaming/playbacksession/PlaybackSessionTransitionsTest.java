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
import com.streamarr.server.fakes.FakeStreamingService;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Playback Session Transitions Tests")
class PlaybackSessionTransitionsTest {
  private static final Instant STARTED_AT = Instant.parse("2026-12-10T08:00:00Z");
  private static final Duration RETENTION = Duration.ofMinutes(10);
  private static final PlaybackSession.Settled ADOPTED =
      new PlaybackSession.Settled(true, Optional.empty());
  private static final PlaybackSession.Settled NOT_ADOPTED =
      new PlaybackSession.Settled(false, Optional.empty());
  private static final NextStep NOTHING = new NextStep.DoNothing();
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
  private final PlaybackSession playback =
      startOn(firstRegistration, owners, new FakeStreamingService());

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

    var settled = playback.streamSessionStarted(session);

    var snapshot = playback.snapshot().orElseThrow();
    assertThat(settled).isEqualTo(ADOPTED);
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
    playback.streamSessionStarted(directPlayOf(firstRegistration));
    var next = pendingAfter(formatErrorIn(firstRegistration), directPlayOf(firstRegistration));
    var withoutSubtitleTracks =
        encodeBuilder(next).mediaProbe(PROBE_WITHOUT_SUBTITLE_TRACKS).build();

    var settled = playback.streamSessionStarted(withoutSubtitleTracks);

    assertThat(settled).isEqualTo(ADOPTED);
    assertThat(playback.snapshot().orElseThrow().imageSubtitleTracks())
        .isEqualTo(ImageSubtitleTrack.allOf(PROBE));
  }

  @Test
  @DisplayName(
      "Should offer what the first stream session's source holds when its recovery starts before"
          + " the first stream session's creation returns")
  void shouldOfferWhatTheFirstSourceHoldsWhenItsRecoveryStartsBeforeItsCreationReturns() {
    var recovery = failTheFirstStreamSessionBeforeItsCreationReturns();

    playback.streamSessionStarted(recovery);
    var settled = playback.streamSessionStarted(copyOf(firstRegistration));

    assertThat(settled).isEqualTo(NOT_ADOPTED);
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

    var settled = playback.streamSessionStarted(copyOf(firstRegistration));
    playback.streamSessionStarted(recovery);

    assertThat(settled).isEqualTo(NOT_ADOPTED);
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
    playback.streamSessionStarted(copy);
    var trackSwitch = switchToTheImageTrackFrom(copy);
    report(Failure.A_COPY_OUTPUT_MISMATCH.of(copy.getRegistration()), copy);
    copy.tryMarkShortCopy(new ShortCopy(19, Duration.ofSeconds(120), true));
    playback.replacementFailed(trackSwitch, new ReplacementFailure.StreamSessionFailed());

    var settled = playback.streamSessionStarted(copyOf(firstRegistration));

    assertThat(settled).isEqualTo(NOT_ADOPTED);
    assertThat(playback.snapshot().orElseThrow().currentFormatAttempt())
        .isEqualTo(new PlaybackFormatAttempt.Ready(copy));
  }

  @Test
  @DisplayName(
      "Should end playback with the refusal when the streaming service refuses a recovery's stream"
          + " session")
  void shouldEndPlaybackWithTheRefusalWhenTheStreamingServiceRefusesARecoverysStreamSession() {
    playback.streamSessionStarted(directPlayOf(firstRegistration));
    var recoveryRegistration =
        pendingAfter(formatErrorIn(firstRegistration), directPlayOf(firstRegistration));

    var failed = playback.streamSessionRefused(recoveryRegistration, NO_CAPACITY);

    assertThat(failed).isTrue();
    assertThat(playback.snapshot().orElseThrow().currentFormatAttempt())
        .isEqualTo(
            new PlaybackFormatAttempt.Failed(
                recoveryRegistration, new PlaybackSessionFailure.CreationRejected(NO_CAPACITY)));
    assertThat(owners.ownerOf(recoveryRegistration)).isEmpty();
    assertThat(playback.streamSessionStarted(encodeOf(recoveryRegistration)))
        .isEqualTo(NOT_ADOPTED);
  }

  // The answer and its mark come from one critical section, so a continuation that becomes current
  // after the answer finds a switch that succeeded.
  @Test
  @DisplayName(
      "Should keep the chosen subtitle track when the software continuation that lacks it becomes"
          + " current right after the switch read its answer")
  void shouldKeepTheChosenTrackWhenAContinuationLacksItRightAfterTheSwitchReadItsAnswer() {
    playback.streamSessionStarted(encodeOf(firstRegistration));
    var textTrack = new SubtitleTrackChoice.AtPosition(TEXT_TRACK.position());
    var trackSwitch =
        startingAfterTheEncode(
            playback.switchSubtitleTrack(
                firstRegistration.streamSessionId(),
                new ChosenTrack.Subtitle(textTrack, Duration.ZERO)));
    var replacement =
        encodeBuilder(nextOf(trackSwitch))
            .subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), List.of(TEXT_TRACK)))
            .build();
    playback.streamSessionStarted(replacement);
    var answer = playback.answerOf(trackSwitch);

    var next =
        pendingAfter(
            Failure.A_HARDWARE_ENCODER_FAILURE.of(replacement.getRegistration()), replacement);
    var continuation = encodeFor(playback.commandFor(next).orElseThrow());
    playback.streamSessionStarted(continuation);

    assertThat(answer).isInstanceOf(Outcome.Accepted.class);
    var audioSwitch =
        startingAfterTheEncode(
            playback.switchAudioTrack(
                continuation.getSessionId(),
                new SwitchPlaybackAudioTrackCommand.AtPosition(FRENCH_AUDIO),
                Duration.ZERO));
    var command = playback.commandFor(nextOf(audioSwitch)).orElseThrow();
    assertThat(command.subtitleTrackChoice()).isEqualTo(textTrack);
  }

  // ADR 0100: only the format attempt right after a failed continuation tries a format in place of
  // that encode, so only its refusal can end playback with the continuation's failure.
  @Test
  @DisplayName(
      "Should end playback with the last refusal when another format attempt failed between it and a"
          + " refused software continuation")
  void shouldEndPlaybackWithTheLastRefusalWhenAnotherFormatAttemptFailedAfterTheContinuation() {
    var hdr = pqEncodeOf(firstRegistration);
    playback.streamSessionStarted(hdr);
    var continuation = pendingAfter(Failure.A_HARDWARE_ENCODER_FAILURE.of(firstRegistration), hdr);
    var afterTheContinuation =
        playback
            .softwareContinuationRefused(continuation, NO_CAPACITY)
            .flatMap(FormatAttemptReservation::next)
            .orElseThrow();
    var last =
        pendingAfter(
            Failure.COPIED_AUDIO_WITHOUT_SAMPLES.of(afterTheContinuation),
            encodeOf(afterTheContinuation));
    var noEligibleVideoFormat = new CreateStreamSessionRejection.NoEligibleVideoFormat();

    playback.streamSessionRefused(last, noEligibleVideoFormat);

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
    playback.streamSessionStarted(directPlayOf(firstRegistration));
    var beside = streamSessionBeside(switchTo(FRENCH_AUDIO));

    var step = playback.apply(new PlaybackSessionEvent.Closed());

    assertThat(step)
        .isEqualTo(
            new NextStep.StopStreamSessions(
                Set.of(firstRegistration, beside),
                NextStep.Announcement.BEFORE_THE_STOPS,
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
    playback.streamSessionStarted(directPlayOf(firstRegistration));
    var trackSwitch = switchTo(FRENCH_AUDIO);
    playback.replacementFailed(trackSwitch, new ReplacementFailure.StreamSessionFailed());

    var toEnd = stoppedBy(playback.apply(new PlaybackSessionEvent.Closed()));

    assertThat(toEnd).containsExactly(firstRegistration);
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

    assertThat(step)
        .isEqualTo(
            new NextStep.StopStreamSessions(
                Set.of(playing.getRegistration()), NextStep.Announcement.NONE, Optional.empty()));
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
    playback.streamSessionStarted(copyOf(firstRegistration));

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

    assertThat(stoppedBy(playback.closeIfItPlaysOneOf(Set.of(START.mediaFileId()))))
        .containsExactly(firstRegistration);
    assertThat(playback.isOpen()).isFalse();
  }

  @Test
  @DisplayName("Should close only once nothing accessed the playback session within the retention")
  void shouldCloseOnlyOnceNothingAccessedThePlaybackSessionWithinTheRetention() {
    assertThat(playback.closeIfInactive(STARTED_AT.plus(RETENTION), RETENTION)).isEqualTo(NOTHING);
    assertThat(playback.isOpen()).isTrue();

    var later = STARTED_AT.plus(RETENTION).plusSeconds(1);
    assertThat(stoppedBy(playback.closeIfInactive(later, RETENTION)))
        .containsExactly(firstRegistration);
    assertThat(playback.isOpen()).isFalse();
  }

  @Test
  @DisplayName("Should change no decision when the client fetches audio of an unknown stream")
  void shouldChangeNoDecisionWhenTheClientFetchesAudioOfAnUnknownStream() {
    playback.streamSessionStarted(directPlayOf(firstRegistration));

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
    playback.streamSessionStarted(failed);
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
            new NextStep.StopStreamSessions(
                Set.of(),
                NextStep.Announcement.BEFORE_THE_STOPS,
                Optional.of(new NextStep.Retirement(firstRegistration, successorIn(step)))));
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
    playback.streamSessionStarted(copyOf(firstRegistration));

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
    playback.streamSessionStarted(session);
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
    assertThat(playback.streamSessionStarted(started)).isEqualTo(ADOPTED);
    return started;
  }

  private StreamSessionRegistration pendingAfter(
      StreamSessionFailure failure, StreamSession failed) {
    return successorIn(report(failure, failed)).orElseThrow();
  }

  private TrackSwitchId switchTo(int audioTrackPosition) {
    return startingBeside(
        playback.switchAudioTrack(
            firstRegistration.streamSessionId(),
            new SwitchPlaybackAudioTrackCommand.AtPosition(audioTrackPosition),
            VIEWER_POSITION));
  }

  private TrackSwitchId switchToTheImageTrackFrom(StreamSession playing) {
    return startingBeside(
        playback.switchSubtitleTrack(
            playing.getRegistration().streamSessionId(),
            new ChosenTrack.Subtitle(new SubtitleTrackChoice.AtPosition(1), VIEWER_POSITION)));
  }

  private static <R> TrackSwitchId startingBeside(Outcome<TrackSwitch, R> outcome) {
    if (outcome instanceof Outcome.Accepted(TrackSwitch.StartsBeside(var id))) {
      return id;
    }

    throw new AssertionError("The switch starts beside what plays: " + outcome);
  }

  private static <R> TrackSwitchId startingAfterTheEncode(Outcome<TrackSwitch, R> outcome) {
    if (outcome instanceof Outcome.Accepted(TrackSwitch.StartsAfter(var id))) {
      return id;
    }

    throw new AssertionError("The switch starts after the encode: " + outcome);
  }

  private StreamSessionRegistration nextOf(TrackSwitchId id) {
    return playback.formatAttemptOf(id).next().orElseThrow();
  }

  private StreamSessionRegistration streamSessionBeside(TrackSwitchId id) {
    return playback.commandBeside(id).registration();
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
      StreamSessionRegistration first, StreamSessionOwners owners, FakeStreamingService streams) {
    return PlaybackSession.builder()
        .command(START)
        .requestedChoice(VideoQuality.AUTO)
        .viewerChoices(
            ViewerChoices.startingOn(
                new SubtitleTrackChoice.LanguagePreferences(), Optional.empty()))
        .first(FormatAttemptPlanner.planTheFirstFormatAttempt(first, VideoQuality.AUTO))
        .clock(Clock.fixed(STARTED_AT, ZoneOffset.UTC))
        .recoveryPolicy(new FormatRecoveryPolicy(3))
        .streamingService(streams)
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
        .streamingService(new FakeStreamingService())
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
    return stoppedBy(
        playback.closeInOneStepWith(ended, () -> Optional.of(copyOf(ended))).nextStep());
  }

  private static Set<StreamSessionRegistration> stoppedBy(NextStep step) {
    return step instanceof NextStep.StopStreamSessions(var registrations, _, _)
        ? registrations
        : Set.of();
  }

  private static Optional<StreamSessionRegistration> successorIn(NextStep step) {
    return step instanceof NextStep.StopStreamSessions(_, _, var retirement)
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
    ENCODE_ENDED,
    SWITCH_RESULT,
    ANSWER,
    REPLACED_FAILS,
    SWITCH_FAILS,
    FIRST_SEGMENT,
    SECOND_REQUEST,
    CLOSE;

    boolean followsTheRequest() {
      return this == ENCODE_ENDED
          || this == SWITCH_RESULT
          || this == ANSWER
          || this == SWITCH_FAILS
          || this == FIRST_SEGMENT
          || this == SECOND_REQUEST;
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
    private final FakeStreamingService streams = new FakeStreamingService();
    private final PlaybackSession session = startOn(firstStream, runOwners, streams);
    private final Map<StreamSessionRegistration, StreamSession> created = new HashMap<>();
    private final Set<StreamSessionRegistration> planned = new HashSet<>();
    private final Set<StreamSessionRegistration> namedToEnd = new HashSet<>();
    private final Deque<NextStep.Retirement> queuedRecoveries = new ArrayDeque<>();
    private final Deque<CreateStreamSessionCommand> startingRecoveries = new ArrayDeque<>();
    private final Scenario scenario;
    private final List<Event> order;
    private final ExpectedPlayback expected;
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
      assertThat(session.streamSessionStarted(first)).isEqualTo(ADOPTED);
      last = session.snapshot().orElseThrow();
    }

    private void apply(Event event) {
      var reservedBefore = queuedRecoveries.size();
      var startingBefore = startingRecoveries.size();
      switch (event) {
        case REQUEST -> requestTheSwitch();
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
              session.apply(new PlaybackSessionEvent.FirstMediaSegmentStored(id));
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

    private void requestTheSwitch() {
      switch (request(FRENCH_AUDIO)) {
        case TrackSwitch.Unchanged(),
            TrackSwitch.AudioSelectionChanged(),
            TrackSwitch.NewPlaybackSessionNeeded() ->
            assertTheFormatAttemptStays("the request");
        case TrackSwitch.StartsBeside(var id) -> openBeside(id);
        case TrackSwitch.StartsAfter(var id) -> openAfterTheEncode(id);
      }
    }

    private void requestASecondSwitch() {
      switch (request(ENGLISH_AUDIO)) {
        case TrackSwitch.Unchanged(),
            TrackSwitch.AudioSelectionChanged(),
            TrackSwitch.NewPlaybackSessionNeeded() ->
            assertTheFormatAttemptStays("the second request");
        case TrackSwitch.StartsBeside(var id) -> {
          expected.secondSwitchStarts();
          var beside = commandBeside(id, Output.ENCODE).registration();
          end(session.replacementStarted(id, returned(created.get(beside))));
          assertTheSecondSwitchTook(session.answerOf(id));
          session.answered(id);
        }
        case TrackSwitch.StartsAfter(var id) -> {
          expected.secondSwitchStarts();
          startAtOnce(session.formatAttemptOf(id));
          assertTheSecondSwitchTook(session.answerOf(id));
          session.answered(id);
        }
      }
    }

    private TrackSwitch request(int audioTrackPosition) {
      var playing = last.currentFormatAttempt().streamSessionId();
      var outcome =
          session.switchAudioTrack(
              playing,
              new SwitchPlaybackAudioTrackCommand.AtPosition(audioTrackPosition),
              VIEWER_POSITION);
      if (!(outcome instanceof Outcome.Accepted(var trackSwitch))) {
        throw new AssertionError(described("the request was rejected: " + outcome));
      }

      if (closedWith.isPresent()) {
        assertThat(trackSwitch)
            .as(described("a request after the close"))
            .isEqualTo(new TrackSwitch.Unchanged());
      }

      return trackSwitch;
    }

    // A request that starts no stream session leaves the current format attempt playing.
    private void assertTheFormatAttemptStays(String request) {
      if (closedWith.isPresent()) {
        return;
      }

      assertThat(session.snapshot().orElseThrow().currentFormatAttempt())
          .as(described(request))
          .isEqualTo(last.currentFormatAttempt());
    }

    // A stream session that starts exists before the switch hears of it, so its failure and its
    // first segment can reach the playback session first.
    private void openBeside(TrackSwitchId id) {
      expected.switchStartsBeside();
      var beside = commandBeside(id, scenario.switchEnd().output()).registration();
      switchBeside = Optional.of(id);
      switchStream = Optional.of(beside);
      if (scenario.switchEnd().result() != SwitchResult.STARTS) {
        created.remove(beside);
      }
    }

    // The encode ends before the switch's stream session starts. An order without that event ends
    // it at once.
    private void openAfterTheEncode(TrackSwitchId id) {
      expected.switchBecomesCurrent();
      var work = session.formatAttemptOf(id);
      assertThat(work.trackSwitch()).as(described("the switch")).contains(id);
      name(work.retired());
      var next = work.next().orElseThrow();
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
      switch (scenario.switchEnd().result()) {
        case STARTS -> end(session.replacementStarted(id, returned(created.get(beside))));
        case FAILS_TO_START ->
            end(session.replacementFailed(id, new ReplacementFailure.StreamSessionFailed()));
        case IS_REFUSED ->
            end(
                session.replacementFailed(
                    id, new ReplacementFailure.StreamSessionRefused(NO_CAPACITY)));
      }

      switchBeside = Optional.empty();
      nameTheResult(id);
    }

    private void endTheSwitchAfterTheEncode(TrackSwitchId id) {
      var nextRegistration = switchStream.orElseThrow();
      switch (scenario.switchEnd().result()) {
        case STARTS -> adoptOrName(created.get(nextRegistration));
        case IS_REFUSED -> {
          session.trackSwitchRefused(id, NO_CAPACITY).ifPresent(this::startAtOnce);
          name(nextRegistration);
        }
        case FAILS_TO_START -> failToStartAfterTheEncode(nextRegistration);
      }

      switchAfterTheEncode = Optional.empty();
      nameTheResult(id);
    }

    // As the service does, a failed start returns the earlier choices or fails the format attempt.
    private void failToStartAfterTheEncode(StreamSessionRegistration nextRegistration) {
      var returned = session.trackSwitchFailedToStart(nextRegistration);
      returned.ifPresent(this::startAtOnce);
      if (returned.isPresent()) {
        return;
      }

      session.streamSessionFailedToStart(nextRegistration);
      name(nextRegistration);
    }

    // As the service does, a stream session that no format attempt waits for ends, and one whose
    // hardware encoder failed as it started continues in software once adopted.
    private void adoptOrName(StreamSession started) {
      var settled = session.streamSessionStarted(returned(started));
      if (!settled.adopted()) {
        name(started.getRegistration());
        return;
      }

      if (switchStream.filter(started.getRegistration()::equals).isPresent()) {
        playedAfterTheEncode = true;
      }

      settled.continuation().ifPresent(this::queue);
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
    private void assertTheSecondSwitchTook(
        Outcome<PlaybackSessionSnapshot, ReplacementFailure> answer) {
      var now = session.snapshot().orElseThrow();
      assertThat(answer).as(described("the second answer")).isEqualTo(Outcome.accepted(now));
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
              .<Outcome<PlaybackSessionSnapshot, ReplacementFailure>>map(Outcome::rejected)
              .orElseGet(() -> Outcome.accepted(session.snapshot().orElseThrow()));
      assertThat(session.answerOf(id)).as(described("the answer")).isEqualTo(answer);
      session.answered(id);
      switchToAnswer = Optional.empty();
    }

    private void end(EndedReplacement ended) {
      switch (ended) {
        case EndedReplacement.Completed(var replaced, var continuation) -> {
          completedBeside = true;
          name(replaced);
          continuation.ifPresent(this::queue);
        }
        case EndedReplacement.Abandoned(var registration, var recovery) -> {
          name(registration);
          recovery.ifPresent(this::queue);
        }
      }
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

    // The service hands what retires to its executor.
    private void carryOut(NextStep step) {
      switch (step) {
        case NextStep.DoNothing(), NextStep.AnnounceChange() -> {
          // No stream session starts or ends.
        }
        case NextStep.StopStreamSessions(var registrations, _, var retirement) -> {
          registrations.forEach(this::name);
          retirement.ifPresent(this::queue);
        }
      }
    }

    private void queue(FormatAttemptReservation work) {
      assertThat(work.playback()).isSameAs(session);
      queue(new NextStep.Retirement(work.retired(), work.next()));
    }

    private void queue(NextStep.Retirement retirement) {
      assertThat(closedWith).as(described("work after the close")).isEmpty();
      retirement.successor().ifPresent(planned::add);
      queuedRecoveries.add(retirement);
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

    // Work that a transition returns after the close would start what the close ended.
    private void startAtOnce(FormatAttemptReservation work) {
      assertThat(closedWith).as(described("work after the close")).isEmpty();
      assertThat(work.playback()).isSameAs(session);
      work.next().ifPresent(planned::add);
      commandAfterTheEndOf(new NextStep.Retirement(work.retired(), work.next()))
          .ifPresent(this::finishTheStart);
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
      adoptOrName(started);
    }

    private Optional<CreateStreamSessionCommand> commandFor(StreamSessionRegistration next) {
      var command = session.commandFor(next).map(this::remember);
      command.ifPresent(this::assertTheVideoFormatNeverWidens);
      return command;
    }

    private CreateStreamSessionCommand commandBeside(TrackSwitchId id, Output output) {
      var command = remember(session.commandBeside(id));
      planned.add(command.registration());
      var started = output.of(command);
      created.put(command.registration(), started);
      streams.addSession(started);
      return command;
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
      var toEnd = stoppedBy(session.apply(new PlaybackSessionEvent.Closed()));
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
    private Optional<ReplacementFailure> switchFailure = Optional.empty();

    // What ended playback comes first, and only then why the switch's own stream session does not
    // play (ADR 0106).
    private Optional<ReplacementFailure> whyTheSwitchFails() {
      if (closed) {
        return switchFailure.or(() -> Optional.of(new ReplacementFailure.PlaybackSessionClosed()));
      }

      return endOfPlayback
          .<ReplacementFailure>map(ReplacementFailure.PlaybackSessionFailed::new)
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
        returnToEnglish(new ReplacementFailure.StreamSessionFailed());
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
    private void endBeside(ReplacementFailure failure) {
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

    private void returnToEnglish(ReplacementFailure failure) {
      switchIsCurrent = false;
      audioTrack = ENGLISH_AUDIO;
      switchFailure = Optional.of(failure);
    }

    private static ReplacementFailure failureOf(SwitchResult result) {
      return switch (result) {
        case IS_REFUSED -> new ReplacementFailure.StreamSessionRefused(NO_CAPACITY);
        case STARTS, FAILS_TO_START -> new ReplacementFailure.StreamSessionFailed();
      };
    }
  }
}
