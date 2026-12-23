package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.Registrations.reg;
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
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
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
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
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
  private static final Duration VIEWER_POSITION = Duration.ofSeconds(95);
  private static final int ENGLISH_AUDIO = 0;
  private static final int FRENCH_AUDIO = 1;
  private static final int ENGLISH_STREAM = 1;
  private static final int FRENCH_STREAM = 2;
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
  private final UUID firstId = UUID.randomUUID();
  private final PlannedStreamSession first =
      FormatAttemptPlanner.planTheFirstFormatAttempt(reg(firstId), VideoQuality.AUTO);
  private final PlaybackSession playback = startOn(first, owners);

  @BeforeEach
  void registerTheFirstStreamSession() {
    owners.add(firstId, playback);
  }

  @Test
  @DisplayName("Should hold the first format attempt pending when the playback session starts")
  void shouldHoldTheFirstFormatAttemptPendingWhenThePlaybackSessionStarts() {
    var snapshot = playback.snapshot().orElseThrow();

    assertThat(snapshot.currentFormatAttempt())
        .isEqualTo(new PlaybackFormatAttempt.Pending(firstId));
    assertThat(snapshot.decisions()).isEmpty();
    assertThat(playback.isPending(firstId)).isTrue();
    assertThat(playback.commandFor(first).registration().streamSessionId()).isEqualTo(firstId);
    assertThat(playback.activity().orElseThrow().decision()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should play the first stream session and offer what its source holds when it starts")
  void shouldPlayTheFirstStreamSessionAndOfferWhatItsSourceHoldsWhenItStarts() {
    var session = directPlayOf(firstId);

    var settled = playback.streamSessionStarted(session, first.playsWhenEncoding());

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
    playback.streamSessionStarted(directPlayOf(firstId), first.playsWhenEncoding());
    var next =
        playback
            .clientReportedAFormatError(formatErrorIn(firstId))
            .flatMap(FormatAttemptReservation::next)
            .orElseThrow();
    var withoutSubtitleTracks =
        encodeBuilder(next.streamSessionId()).mediaProbe(PROBE_WITHOUT_SUBTITLE_TRACKS).build();

    var settled = playback.streamSessionStarted(withoutSubtitleTracks, next.playsWhenEncoding());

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

    playback.streamSessionStarted(recovery, first.playsWhenEncoding());
    var settled = playback.streamSessionStarted(copyOf(firstId), first.playsWhenEncoding());

    assertThat(settled).isEqualTo(PlaybackSession.Settled.REFUSED);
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

    var settled = playback.streamSessionStarted(copyOf(firstId), first.playsWhenEncoding());
    playback.streamSessionStarted(recovery, first.playsWhenEncoding());

    assertThat(settled).isEqualTo(PlaybackSession.Settled.REFUSED);
    assertThat(playback.snapshot().orElseThrow().imageSubtitleTracks())
        .isNotEmpty()
        .isEqualTo(ImageSubtitleTrack.allOf(PROBE));
  }

  @Test
  @DisplayName(
      "Should end playback with the refusal when the streaming service refuses a recovery's stream"
          + " session")
  void shouldEndPlaybackWithTheRefusalWhenTheStreamingServiceRefusesARecoverysStreamSession() {
    playback.streamSessionStarted(directPlayOf(firstId), first.playsWhenEncoding());
    var recovery =
        reservationAfter(formatErrorIn(firstId), directPlayOf(firstId)).next().orElseThrow();
    var recoveryId = recovery.streamSessionId();

    var failed = playback.streamSessionRefused(recoveryId, NO_CAPACITY);

    assertThat(failed).isTrue();
    assertThat(playback.snapshot().orElseThrow().currentFormatAttempt())
        .isEqualTo(
            new PlaybackFormatAttempt.Failed(
                recoveryId, new PlaybackSessionFailure.CreationRejected(NO_CAPACITY)));
    assertThat(owners.ownerOf(recoveryId)).isEmpty();
    assertThat(playback.streamSessionStarted(encodeOf(recoveryId), recovery.playsWhenEncoding()))
        .isEqualTo(PlaybackSession.Settled.REFUSED);
  }

  // ADR 0100: only the format attempt right after a failed continuation tries a format in place of
  // that encode, so only its refusal can end playback with the continuation's failure.
  @Test
  @DisplayName(
      "Should end playback with the last refusal when another format attempt failed between it and a"
          + " refused software continuation")
  void shouldEndPlaybackWithTheLastRefusalWhenAnotherFormatAttemptFailedAfterTheContinuation() {
    var hdr = pqEncodeOf(firstId);
    playback.streamSessionStarted(hdr, first.playsWhenEncoding());
    var continuationId = pendingAfter(Failure.A_HARDWARE_ENCODER_FAILURE.of(firstId), hdr);
    var afterTheContinuationId =
        playback
            .softwareContinuationRefused(continuationId, NO_CAPACITY)
            .flatMap(FormatAttemptReservation::next)
            .orElseThrow()
            .streamSessionId();
    var lastId =
        pendingAfter(
            Failure.COPIED_AUDIO_WITHOUT_SAMPLES.of(afterTheContinuationId),
            encodeOf(afterTheContinuationId));
    var noEligibleVideoFormat = new CreateStreamSessionRejection.NoEligibleVideoFormat();

    playback.streamSessionRefused(lastId, noEligibleVideoFormat);

    assertThat(playback.snapshot().orElseThrow().currentFormatAttempt())
        .isEqualTo(
            new PlaybackFormatAttempt.Failed(
                lastId, new PlaybackSessionFailure.CreationRejected(noEligibleVideoFormat)));
  }

  @Test
  @DisplayName(
      "Should name every stream session to end and change nothing later when the playback session"
          + " closes")
  void shouldNameEveryStreamSessionToEndAndChangeNothingLaterWhenThePlaybackSessionCloses() {
    playback.streamSessionStarted(directPlayOf(firstId), first.playsWhenEncoding());
    var besideId = streamSessionBeside(switchTo(FRENCH_AUDIO));

    var toEnd = playback.close();

    assertThat(toEnd).containsExactlyInAnyOrder(firstId, besideId);
    assertThat(owners.ownerOf(firstId)).isEmpty();
    assertThat(owners.ownerOf(besideId)).isEmpty();
    assertThat(playback.close()).isEmpty();
    assertThat(playback.isOpen()).isFalse();
    assertThat(playback.snapshot()).isEmpty();
    assertThat(playback.activity()).isEmpty();
    assertThat(playback.clientReportedAFormatError(formatErrorIn(firstId))).isEmpty();
    assertThat(playback.fetchedAudioTrackChanged(firstId, FRENCH_STREAM)).isFalse();
  }

  @Test
  @DisplayName(
      "Should stay closed when its stream session starts again after the playback session closed")
  void shouldStayClosedWhenItsStreamSessionStartsAgainAfterThePlaybackSessionClosed() {
    var playing = directPlayOf(UUID.randomUUID());
    var startedAgain = startedAgainOn(playing);
    assertThat(startedAgain.close()).containsExactly(playing.getSessionId());

    startedAgain.streamSessionStartedAgain();

    assertThat(startedAgain.isOpen()).isFalse();
    assertThat(startedAgain.observedState()).isEmpty();
    assertThat(startedAgain.activity()).isEmpty();
  }

  @Test
  @DisplayName("Should close when the ended stream session is current")
  void shouldCloseWhenTheEndedStreamSessionIsCurrent() {
    assertThat(playback.closeIfCurrent(copyOf(UUID.randomUUID()))).isEmpty();
    assertThat(playback.isOpen()).isTrue();

    assertThat(playback.closeIfCurrent(copyOf(firstId))).containsExactly(firstId);
    assertThat(playback.isOpen()).isFalse();
  }

  @Test
  @DisplayName(
      "Should stay open when an earlier stream session with the same ID as the playing one ends")
  void shouldStayOpenWhenAnEarlierStreamSessionWithTheSameIdAsThePlayingOneEnds() {
    var playing = copyOf(firstId);
    playback.streamSessionStarted(playing, first.playsWhenEncoding());

    assertThat(playback.closeIfCurrent(copyOf(firstId))).isEmpty();
    assertThat(playback.isOpen()).isTrue();

    assertThat(playback.closeIfCurrent(playing)).containsExactly(firstId);
    assertThat(playback.isOpen()).isFalse();
  }

  @Test
  @DisplayName("Should close only while the playback session plays one of the closed media files")
  void shouldCloseOnlyWhileThePlaybackSessionPlaysOneOfTheClosedMediaFiles() {
    assertThat(playback.closeIfItPlaysOneOf(Set.of(UUID.randomUUID()))).isEmpty();
    assertThat(playback.isOpen()).isTrue();

    assertThat(playback.closeIfItPlaysOneOf(Set.of(START.mediaFileId()))).containsExactly(firstId);
    assertThat(playback.isOpen()).isFalse();
  }

  @Test
  @DisplayName("Should close only once nothing accessed the playback session within the retention")
  void shouldCloseOnlyOnceNothingAccessedThePlaybackSessionWithinTheRetention() {
    assertThat(playback.closeIfInactive(STARTED_AT.plus(RETENTION), RETENTION)).isEmpty();
    assertThat(playback.isOpen()).isTrue();

    assertThat(playback.closeIfInactive(STARTED_AT.plus(RETENTION).plusSeconds(1), RETENTION))
        .containsExactly(firstId);
    assertThat(playback.isOpen()).isFalse();
  }

  @Test
  @DisplayName("Should change no decision when the client fetches audio of an unknown stream")
  void shouldChangeNoDecisionWhenTheClientFetchesAudioOfAnUnknownStream() {
    playback.streamSessionStarted(directPlayOf(firstId), first.playsWhenEncoding());

    assertThat(playback.fetchedAudioTrackChanged(UUID.randomUUID(), FRENCH_STREAM)).isFalse();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Failure.class)
  @DisplayName(
      "Should retire the failed stream session and make the work's next format attempt current"
          + " when a failure ends it")
  void shouldRetireTheFailedStreamSessionAndMakeTheWorksNextFormatAttemptCurrentWhenAFailureEndsIt(
      Failure failure) {
    var failed = failure.output().of(playback.commandFor(first));
    playback.streamSessionStarted(failed, first.playsWhenEncoding());
    var before = playback.snapshot().orElseThrow();

    var work = report(failure.of(firstId), failed).orElseThrow();

    var after = playback.snapshot().orElseThrow();
    var expected =
        failure
            .endsPlaybackWith()
            .<PlaybackFormatAttempt>map(reason -> new PlaybackFormatAttempt.Failed(firstId, reason))
            .orElseGet(() ->
                new PlaybackFormatAttempt.Pending(work.next().orElseThrow().streamSessionId()));
    assertThat(work.playback()).isSameAs(playback);
    assertThat(work.retiredStreamId()).isEqualTo(firstId);
    assertThat(work.trackSwitch()).isEmpty();
    assertThat(after.currentFormatAttempt()).isEqualTo(expected);
    assertThat(owners.ownerOf(firstId)).isEmpty();
    work.next()
        .ifPresent(next -> assertThat(owners.ownerOf(next.streamSessionId())).contains(playback));
    assertKeptEveryFailedFormatAttempt(before, after, failure.name());
  }

  @Test
  @DisplayName(
      "Should keep what every failed format attempt taught in each later command when failures"
          + " follow each other")
  void shouldKeepWhatEveryFailedFormatAttemptTaughtInEachLaterCommandWhenFailuresFollowEachOther() {
    playback.streamSessionStarted(copyOf(firstId), first.playsWhenEncoding());

    var afterTheCopy =
        failAndStart(
            new StreamSessionFailure.CopiedStreamsWithoutSamples(
                firstId, Set.of(ENGLISH_STREAM), false),
            copyOf(firstId),
            PlaybackSessionTransitionsTest::encodeOf);
    var afterTheH264Encode =
        failAndStart(
            formatErrorIn(afterTheCopy.getSessionId()),
            afterTheCopy,
            id -> encodeBuilder(id).transcodeDecision(fullTranscodeDecision("hevc")).build());
    var command =
        playback.commandFor(
            reservationAfter(
                    new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(
                        afterTheH264Encode.getSessionId()),
                    afterTheH264Encode)
                .next()
                .orElseThrow());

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
    var session = copyOf(firstId);
    playback.streamSessionStarted(session, first.playsWhenEncoding());
    var other = copyOf(UUID.randomUUID());

    assertThat(playback.clientReportedAFormatError(formatErrorIn(other.getSessionId()))).isEmpty();
    assertThat(report(Failure.A_COPY_OUTPUT_MISMATCH.of(other.getSessionId()), other)).isEmpty();
    assertThat(playback.snapshot().orElseThrow().currentFormatAttempt())
        .isEqualTo(new PlaybackFormatAttempt.Ready(session));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("aroundOneTrackSwitch")
  @DisplayName(
      "Should keep one current format attempt, every failed format attempt and every stream session"
          + " named in every order of the events around one track switch")
  void shouldKeepOneCurrentFormatAttemptEveryFailureAndEveryStreamSessionNamedInEveryEventOrder(
      Scenario scenario) {
    var everyEvent = List.of(Event.values());
    var orders =
        Stream.of(ordersOf(everyEvent), ordersOf(without(everyEvent, Event.CLOSE)))
            .flatMap(List::stream)
            .toList();

    for (var order : orders) {
      var run = new Run(scenario, order);
      order.forEach(run::apply);
      run.assertEveryCreatedStreamSessionIsCurrentOrNamedToEndOnceTheRecoveriesRan();
    }

    assertThat(orders).hasSize(1008 + 144);
  }

  // Every failure of the replaced stream session meets every end of the switch's stream session,
  // and each recovery start meets every value of both without running all three combined.
  private static Stream<Scenario> aroundOneTrackSwitch() {
    var replacedFailures = List.of(Failure.values());
    var switchEnds = switchEnds();
    var recoveryStarts = List.of(RecoveryStart.values());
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

  // The result, the failure and the first segment of the switch's stream session follow the
  // request, and the second request follows the first.
  private static List<List<Event>> ordersOf(List<Event> events) {
    if (events.isEmpty()) {
      return List.of(List.of());
    }

    return events.stream()
        .filter(event -> !event.followsTheRequest() || !events.contains(Event.REQUEST))
        .flatMap(
            event -> ordersOf(without(events, event)).stream().map(later -> with(event, later)))
        .toList();
  }

  private static List<Event> without(List<Event> events, Event event) {
    return events.stream().filter(other -> other != event).toList();
  }

  private static List<Event> with(Event event, List<Event> later) {
    var order = new ArrayList<Event>();
    order.add(event);
    order.addAll(later);
    return order;
  }

  private StreamSession failTheFirstStreamSessionBeforeItsCreationReturns() {
    var recovery =
        report(Failure.A_COPY_OUTPUT_MISMATCH.of(firstId), copyOf(firstId))
            .flatMap(FormatAttemptReservation::next)
            .orElseThrow();
    return encodeBuilder(recovery.streamSessionId())
        .mediaProbe(PROBE_WITHOUT_SUBTITLE_TRACKS)
        .build();
  }

  private StreamSession failAndStart(
      StreamSessionFailure failure,
      StreamSession failed,
      Function<UUID, StreamSession> nextOutput) {
    var next = reservationAfter(failure, failed).next().orElseThrow();
    var command = playback.commandFor(next);
    var started = nextOutput.apply(command.registration().streamSessionId());
    assertThat(playback.streamSessionStarted(started, next.playsWhenEncoding())).isEqualTo(ADOPTED);
    return started;
  }

  private UUID pendingAfter(StreamSessionFailure failure, StreamSession failed) {
    return reservationAfter(failure, failed).next().orElseThrow().streamSessionId();
  }

  private FormatAttemptReservation reservationAfter(
      StreamSessionFailure failure, StreamSession failed) {
    return report(failure, failed).orElseThrow();
  }

  private TrackSwitchId switchTo(int audioTrackPosition) {
    var outcome =
        playback.switchAudioTrack(
            firstId,
            new SwitchPlaybackAudioTrackCommand.AtPosition(audioTrackPosition),
            VIEWER_POSITION);
    if (outcome instanceof Outcome.Accepted(TrackSwitch.StartsBeside(var id))) {
      return id;
    }

    throw new AssertionError("The switch from direct play starts beside it: " + outcome);
  }

  private UUID streamSessionBeside(TrackSwitchId id) {
    return playback.commandBeside(id).registration().streamSessionId();
  }

  private Optional<FormatAttemptReservation> report(
      StreamSessionFailure failure, StreamSession session) {
    return reportTo(playback, failure, session);
  }

  private static Optional<FormatAttemptReservation> reportTo(
      PlaybackSession playback, StreamSessionFailure failure, StreamSession session) {
    if (failure instanceof StreamSessionFailure.ClientReportedFormatError formatError) {
      return playback.clientReportedAFormatError(formatError);
    }

    return playback.workerReportedAFailure(
        failure,
        ReportedStreamSession.builder().session(Optional.of(session)).endedNormally(false).build());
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

  private static PlaybackSession startOn(PlannedStreamSession first, StreamSessionOwners owners) {
    return PlaybackSession.builder()
        .command(START)
        .requestedChoice(VideoQuality.AUTO)
        .viewerChoices(
            ViewerChoices.startingOn(
                new SubtitleTrackChoice.LanguagePreferences(), Optional.empty()))
        .first(first)
        .clock(Clock.fixed(STARTED_AT, ZoneOffset.UTC))
        .recoveryPolicy(new FormatRecoveryPolicy(3))
        .streamingService(new FakeStreamingService())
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

  private static StreamSessionFailure.ClientReportedFormatError formatErrorIn(UUID streamId) {
    return new StreamSessionFailure.ClientReportedFormatError(
        streamId, PlaybackFormatFailure.UNSUPPORTED_FORMAT);
  }

  private static StreamSession directPlayOf(UUID id) {
    return directPlaySessionBuilder().registration(reg(id)).mediaProbe(PROBE).build();
  }

  private static StreamSession copyOf(UUID id) {
    return copySessionBuilder(PROBE).registration(reg(id)).build();
  }

  private static StreamSession encodeOf(UUID id) {
    return encodeBuilder(id).build();
  }

  private static StreamSession pqEncodeOf(UUID id) {
    return encodeBuilder(id)
        .transcodeDecision(
            fullTranscodeDecisionBuilder("hevc")
                .videoEncodeFormat(EncodeFormat.hdr(VideoRange.PQ))
                .build())
        .build();
  }

  private static StreamSession.StreamSessionBuilder encodeBuilder(UUID id) {
    return defaultSessionBuilder()
        .registration(reg(id))
        .mediaProbe(PROBE)
        .transcodeDecision(fullTranscodeDecision("h264"));
  }

  // An h264 encode of the command's audio track as its rendition, with the other track as a
  // replacement audio track that a switch starts a stream session for.
  private static StreamSession encodeFor(CreateStreamSessionCommand command) {
    return encodeBuilder(command.registration().streamSessionId())
        .transcodeDecision(
            fullTranscodeDecision("h264").toBuilder().audioDelivery(renditionsFor(command)).build())
        .build();
  }

  private static StreamSession copyFor(CreateStreamSessionCommand command) {
    var remux = copyOf(command.registration().streamSessionId()).getTranscodeDecision();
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
        case DIRECT_PLAY -> directPlayOf(command.registration().streamSessionId());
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

    StreamSessionFailure of(UUID streamId) {
      return switch (this) {
        case THE_CLIENTS_FORMAT_ERROR_IN_A_DIRECT_PLAY,
            THE_CLIENTS_FORMAT_ERROR_IN_A_COPY,
            THE_CLIENTS_FORMAT_ERROR_IN_AN_ENCODE ->
            formatErrorIn(streamId);
        case A_COPY_OUTPUT_MISMATCH ->
            new StreamSessionFailure.CopyFailed(
                streamId, new PlaybackSessionFailure.OutputMismatch());
        case COPIED_AUDIO_WITHOUT_SAMPLES ->
            new StreamSessionFailure.CopiedStreamsWithoutSamples(
                streamId, Set.of(ENGLISH_STREAM), false);
        case A_HARDWARE_ENCODER_FAILURE ->
            new StreamSessionFailure.RequestedVariantHardwareEncoderFailed(streamId);
        case AN_INVALID_SPECIFICATION ->
            new StreamSessionFailure.TranscodeFailedTerminally(
                streamId, new PlaybackSessionFailure.InvalidSpecification());
      };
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
    AFTER_THE_LAST_EVENT
  }

  enum Event {
    REQUEST,
    SWITCH_RESULT,
    REPLACED_FAILS,
    SWITCH_FAILS,
    FIRST_SEGMENT,
    SECOND_REQUEST,
    CLOSE;

    boolean followsTheRequest() {
      return this == SWITCH_RESULT
          || this == SWITCH_FAILS
          || this == FIRST_SEGMENT
          || this == SECOND_REQUEST;
    }
  }

  record SwitchEnd(@NonNull SwitchResult result, @NonNull Optional<Failure> failure) {}

  @Builder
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
    private final UUID firstStreamId = UUID.randomUUID();
    private final PlannedStreamSession firstAttempt =
        FormatAttemptPlanner.planTheFirstFormatAttempt(reg(firstStreamId), VideoQuality.AUTO);
    private final PlaybackSession session = startOn(firstAttempt, runOwners);
    private final Map<UUID, StreamSession> created = new HashMap<>();
    private final Set<UUID> planned = new HashSet<>();
    private final Set<UUID> namedToEnd = new HashSet<>();
    private final Deque<FormatAttemptReservation> queuedRecoveries = new ArrayDeque<>();
    private final Scenario scenario;
    private final List<Event> order;
    private Optional<TrackSwitchId> switchBeside = Optional.empty();
    private Optional<TrackSwitchId> switchAfterTheEncode = Optional.empty();
    private Optional<PlannedStreamSession> nextAfterTheEncode = Optional.empty();
    private Optional<UUID> switchStreamId = Optional.empty();
    private Optional<Set<UUID>> closedWith = Optional.empty();
    private Optional<CreateStreamSessionCommand> lastCommand = Optional.empty();
    private final Map<VideoFormatConstraint, VideoFormatConstraint> constraintByWidest =
        new EnumMap<>(VideoFormatConstraint.class);
    private PlaybackSessionSnapshot last;

    private Run(Scenario scenario, List<Event> order) {
      this.scenario = scenario;
      this.order = order;
      runOwners.add(firstStreamId, session);
      planned.add(firstStreamId);
      var first = scenario.replacedFailure().output().of(commandFor(firstAttempt));
      created.put(firstStreamId, first);
      assertThat(session.streamSessionStarted(first, firstAttempt.playsWhenEncoding()))
          .isEqualTo(ADOPTED);
      last = session.snapshot().orElseThrow();
    }

    private void apply(Event event) {
      var reservedBefore = queuedRecoveries.size();
      switch (event) {
        case REQUEST -> requestTheSwitch();
        case SWITCH_RESULT -> endTheSwitch();
        case REPLACED_FAILS -> fail(scenario.replacedFailure().of(firstStreamId));
        case SWITCH_FAILS ->
            switchStreamId
                .flatMap(id -> scenario.switchEnd().failure().map(failure -> failure.of(id)))
                .ifPresent(this::fail);
        case FIRST_SEGMENT -> switchStreamId.ifPresent(session::firstMediaSegmentStored);
        case SECOND_REQUEST -> requestASecondSwitch();
        case CLOSE -> close();
      }

      var due =
          switch (scenario.recoveryStart()) {
            case AFTER_THE_EVENT_THAT_RESERVED_IT -> Integer.MAX_VALUE;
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
          var besideId = commandBeside(id, Output.ENCODE).registration().streamSessionId();
          end(session.replacementStarted(id, created.get(besideId)));
          answer(id);
        }
        case TrackSwitch.StartsAfter(var id) -> {
          startAtOnce(session.formatAttemptOf(id));
          session.answerAfterTheEncode(id);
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
      assertThat(outcome)
          .isNotEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.AudioTrackEnded()));
      if (!(outcome instanceof Outcome.Accepted(var trackSwitch))) {
        return new TrackSwitch.Unchanged();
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
      var besideId = commandBeside(id, switchOutput()).registration().streamSessionId();
      switchBeside = Optional.of(id);
      switchStreamId = Optional.of(besideId);
      if (scenario.switchEnd().result() != SwitchResult.STARTS) {
        created.remove(besideId);
      }
    }

    // The encode ends before the switch's stream session starts, and the streaming service
    // creates that stream session while other events reach the playback session.
    private void openAfterTheEncode(TrackSwitchId id) {
      var work = session.formatAttemptOf(id);
      assertThat(work.trackSwitch()).as(described("the switch")).contains(id);
      name(work.retiredStreamId());
      var next = work.next().orElseThrow();
      planned.add(next.streamSessionId());
      switchStreamId = Optional.of(next.streamSessionId());
      if (!session.isPending(next.streamSessionId())) {
        return;
      }

      var command = commandFor(next);
      switchAfterTheEncode = Optional.of(id);
      nextAfterTheEncode = Optional.of(next);
      if (scenario.switchEnd().result() == SwitchResult.STARTS) {
        created.put(next.streamSessionId(), switchOutput().of(command));
      }
    }

    private Output switchOutput() {
      return scenario.switchEnd().failure().map(Failure::output).orElse(Output.ENCODE);
    }

    private void endTheSwitch() {
      switchBeside.ifPresent(this::endTheSwitchBeside);
      switchAfterTheEncode.ifPresent(this::endTheSwitchAfterTheEncode);
    }

    private void endTheSwitchBeside(TrackSwitchId id) {
      var besideId = switchStreamId.orElseThrow();
      switch (scenario.switchEnd().result()) {
        case STARTS -> end(session.replacementStarted(id, created.get(besideId)));
        case FAILS_TO_START ->
            end(session.replacementFailed(id, new ReplacementFailure.StreamSessionFailed()));
        case IS_REFUSED ->
            end(
                session.replacementFailed(
                    id, new ReplacementFailure.StreamSessionRefused(NO_CAPACITY)));
      }

      answer(id);
      switchBeside = Optional.empty();
    }

    private void endTheSwitchAfterTheEncode(TrackSwitchId id) {
      var nextId = switchStreamId.orElseThrow();
      switch (scenario.switchEnd().result()) {
        case STARTS -> adoptOrName(created.get(nextId), nextAfterTheEncode.orElseThrow());
        case IS_REFUSED -> {
          session.trackSwitchRefused(id, NO_CAPACITY).ifPresent(this::startAtOnce);
          name(nextId);
        }
        case FAILS_TO_START -> failToStartAfterTheEncode(nextId);
      }

      session.answerAfterTheEncode(id);
      session.answered(id);
      switchAfterTheEncode = Optional.empty();
      nextAfterTheEncode = Optional.empty();
    }

    // As the service does, a failed start returns the earlier choices or fails the format attempt.
    private void failToStartAfterTheEncode(UUID nextId) {
      var returned = session.trackSwitchFailedToStart(nextId);
      returned.ifPresent(this::startAtOnce);
      if (returned.isPresent()) {
        return;
      }

      session.streamSessionFailedToStart(nextId);
      name(nextId);
    }

    // As the service does, a stream session that no format attempt waits for ends, and one whose
    // hardware encoder failed as it started continues in software once adopted.
    private void adoptOrName(StreamSession started, PlannedStreamSession next) {
      var settled = session.streamSessionStarted(started, next.playsWhenEncoding());
      if (!settled.adopted()) {
        name(started.getSessionId());
        return;
      }

      settled.continuation().ifPresent(this::queue);
    }

    private void answer(TrackSwitchId id) {
      session.answerOf(id);
      session.answered(id);
    }

    private void end(EndedReplacement ended) {
      switch (ended) {
        case EndedReplacement.Completed(var replacedId, var continuation) -> {
          name(replacedId);
          continuation.ifPresent(this::queue);
        }
        case EndedReplacement.Abandoned(var streamId, var recovery) -> {
          name(streamId);
          recovery.ifPresent(this::queue);
        }
      }
    }

    private void fail(StreamSessionFailure failure) {
      var failed = created.get(failure.streamSessionId());
      if (failed == null) {
        return;
      }

      reportTo(session, failure, failed).ifPresent(this::queue);
    }

    private void queue(FormatAttemptReservation work) {
      assertThat(closedWith).as(described("work after the close")).isEmpty();
      assertThat(work.playback()).isSameAs(session);
      work.next().map(PlannedStreamSession::streamSessionId).ifPresent(planned::add);
      queuedRecoveries.add(work);
    }

    // The oldest first, and also the work that a started recovery queues while the count lasts.
    private void startQueuedRecoveries(int count) {
      for (var started = 0; started < count && !queuedRecoveries.isEmpty(); started++) {
        startNow(queuedRecoveries.poll());
      }
    }

    // Work that a transition returns after the close would start what the close ended.
    private void startAtOnce(FormatAttemptReservation work) {
      assertThat(closedWith).as(described("work after the close")).isEmpty();
      assertThat(work.playback()).isSameAs(session);
      startNow(work);
    }

    // As the service does, a recovery starts nothing once the playback session closed, and a
    // stream session whose format attempt another one replaced meanwhile is never created.
    private void startNow(FormatAttemptReservation work) {
      if (!session.isOpen()) {
        return;
      }

      name(work.retiredStreamId());
      work.next().ifPresent(this::startStreamSession);
    }

    private void startStreamSession(PlannedStreamSession next) {
      planned.add(next.streamSessionId());
      if (!session.isPending(next.streamSessionId())) {
        return;
      }

      var started = Output.ENCODE.of(commandFor(next));
      created.put(next.streamSessionId(), started);
      adoptOrName(started, next);
    }

    private CreateStreamSessionCommand commandFor(PlannedStreamSession next) {
      var command = remember(session.commandFor(next));
      assertTheVideoFormatNeverWidens(next, command.videoFormatConstraint());
      return command;
    }

    private CreateStreamSessionCommand commandBeside(TrackSwitchId id, Output output) {
      var command = remember(session.commandBeside(id));
      planned.add(command.registration().streamSessionId());
      created.put(command.registration().streamSessionId(), output.of(command));
      return command;
    }

    // A plan's widest constraint narrows by the history, which never widens, so a later plan with
    // the same widest constraint is never wider.
    private void assertTheVideoFormatNeverWidens(
        PlannedStreamSession next, VideoFormatConstraint constraint) {
      var widest = next.widestVideoFormatConstraint();
      assertThat(constraint)
          .as(described("the command of " + next.streamSessionId()))
          .isGreaterThanOrEqualTo(constraintByWidest.getOrDefault(widest, widest));
      constraintByWidest.put(widest, constraint);
    }

    // Every failed format attempt stays in the history, so no later command forgets what an
    // earlier command excluded or ended early.
    private CreateStreamSessionCommand remember(CreateStreamSessionCommand command) {
      lastCommand.ifPresent(earlier -> {
        assertThat(command.excludedEncodeCodecFamilies())
            .as(described("the command of " + command.registration().streamSessionId()))
            .containsAll(earlier.excludedEncodeCodecFamilies());
        assertThat(command.excludedEncodeFormats())
            .as(described("the command of " + command.registration().streamSessionId()))
            .containsAll(earlier.excludedEncodeFormats());
        assertThat(command.excludedHardwareEncodeCodecFamilies())
            .as(described("the command of " + command.registration().streamSessionId()))
            .containsAll(earlier.excludedHardwareEncodeCodecFamilies());
        assertThat(command.streamsEndingEarly())
            .as(described("the command of " + command.registration().streamSessionId()))
            .containsAll(earlier.streamsEndingEarly());
      });
      lastCommand = Optional.of(command);
      return command;
    }

    private void close() {
      var toEnd = session.close();
      if (closedWith.isPresent()) {
        assertThat(toEnd).as(described("a second close")).isEmpty();
        return;
      }

      assertThat(planned).as(described("the close")).containsAll(toEnd);
      assertThat(toEnd).as(described("the close")).containsAll(live());
      namedToEnd.addAll(toEnd);
      closedWith = Optional.of(Set.copyOf(namedToEnd));
    }

    private void name(UUID streamId) {
      assertThat(planned).as(described("work naming " + streamId)).contains(streamId);
      namedToEnd.add(streamId);
    }

    private void assertOneCurrentFormatAttemptAndEveryFailure(Event event) {
      var snapshot = session.snapshot();
      var first = created.get(firstStreamId);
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
      last = now;
    }

    // The current format attempt's stream session lives, and so does a stream session that a
    // switch or a queued recovery has not ended yet.
    private Set<UUID> mayLive(PlaybackSessionSnapshot now) {
      var mayLive = new HashSet<UUID>();
      mayLive.add(now.currentFormatAttempt().streamSessionId());
      switchBeside.flatMap(_ -> switchStreamId).ifPresent(mayLive::add);
      switchAfterTheEncode.flatMap(_ -> switchStreamId).ifPresent(mayLive::add);
      queuedRecoveries.forEach(work -> mayLive.add(work.retiredStreamId()));
      return mayLive;
    }

    private void assertEveryCreatedStreamSessionIsCurrentOrNamedToEndOnceTheRecoveriesRan() {
      startQueuedRecoveries(Integer.MAX_VALUE);
      if (closedWith.isPresent()) {
        assertThat(live()).as(described("the end")).isEmpty();
        return;
      }

      assertThat(live())
          .as(described("the end"))
          .isEqualTo(livesAtTheEnd(session.snapshot().orElseThrow().currentFormatAttempt()));
    }

    // A playback session that failed ends every stream session.
    private static Set<UUID> livesAtTheEnd(PlaybackFormatAttempt current) {
      return switch (current) {
        case PlaybackFormatAttempt.Failed _ -> Set.of();
        case PlaybackFormatAttempt.Ready _, PlaybackFormatAttempt.Pending _ ->
            Set.of(current.streamSessionId());
      };
    }

    private Set<UUID> live() {
      var live = new HashSet<>(created.keySet());
      live.removeAll(namedToEnd);
      return live;
    }

    private String described(Object moment) {
      return "%s after %s in %s".formatted(moment, order, scenario);
    }
  }
}
