package com.streamarr.server.services.streaming.signed;

import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.endBySweep;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecisionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecisionBuilder;
import static com.streamarr.server.support.TokenTestSupport.tokenProperties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.config.security.TokenCryptoConfig;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.exceptions.StreamSessionStartsLaterException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.StreamRequestUrl;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatChange;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionRequest;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.playbacksession.SignedChoice;
import com.streamarr.server.services.streaming.probe.PlaybackProbeService;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.HangingCleanup;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Stream Session Restarts Tests")
class StreamSessionRestartsTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  // The stored probe lists its audio stream after its video stream.
  private static final OptionalInt AUDIO_STREAM = OptionalInt.of(1);

  // The map returns these IDs in this order, so a shutdown closes the first one first.
  private static final UUID FIRST_ID = new UUID(0, 0);
  private static final UUID SECOND_ID = new UUID(0, 1);

  private final CountDownLatch checksAuthority = new CountDownLatch(1);
  private final CountDownLatch authorityAnswers = new CountDownLatch(1);

  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final FakeMediaFileContainerInfoRepository probeResults =
      new FakeMediaFileContainerInfoRepository();
  private final PlaybackProbeService probes = playbackProbeServiceBuilder(probeResults).build();

  @TempDir private Path directory;

  private final FakeRuntimeStreamSessionRegistry registry = new FakeRuntimeStreamSessionRegistry();
  private FakeCreatingStreamingService streams;
  private PlaybackSessionService playbackSessions;
  private HeldSegmentRequests heldRequests;
  private SignedDecisionsService signedDecisions;
  private StreamSessionRestarts restarts;

  @BeforeEach
  void setUp() {
    streams = new FakeCreatingStreamingService(registry);
    var executor = new FakeTranscodeExecutor();
    heldRequests = executor.heldSegmentRequests();
    var properties = StreamingProperties.builder().build();
    signedDecisions = signedDecisionsService(properties);
    var authorityGate = new FakePlaybackAuthorityGate();
    authorityGate.onNextCheck(this::holdAuthorityCheck);
    playbackSessions = playbackServiceBuilder(streams).eventPublisher(events).build();
    restarts =
        new StreamSessionRestarts(
            signedDecisions,
            streams,
            playbackSessions,
            authorityGate,
            mediaFiles,
            probes,
            (_, _) -> StreamSessionSubtitles.none(),
            executor,
            heldRequests,
            properties,
            Clock.systemUTC());
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should end a request that waits for another request's restart when the server shuts down")
  void shouldEndARequestThatWaitsForAnotherRequestsRestartWhenTheServerShutsDown(
      StreamDelivery delivery) throws Exception {
    var missing = missingSessionThatDelivers(delivery);

    try (var restarting = request(missing)) {
      awaitAuthorityCheck();

      try (var waiting = request(missing)) {
        awaitHeld(waiting);
        heldRequests.wakeEveryRequestForShutdown();

        assertThatThrownBy(() -> waiting.await(BOUND))
            .isInstanceOf(StreamSessionStartsLaterException.class);
      }

      assertThat(restarting.isDone()).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should end a request at once when another request's restart runs and the server already"
          + " shuts down")
  void shouldEndARequestAtOnceWhenAnotherRequestsRestartRunsAndTheServerAlreadyShutsDown()
      throws Exception {
    var missing = missingSessionThatDelivers(StreamDelivery.HLS);

    try (var restarting = request(missing)) {
      awaitAuthorityCheck();
      heldRequests.wakeEveryRequestForShutdown();

      try (var late = request(missing)) {
        assertThatThrownBy(() -> late.await(BOUND))
            .isInstanceOf(StreamSessionStartsLaterException.class);
      }

      assertThat(restarting.isDone()).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should end a waiting request when the server shuts down just before the other request ends"
          + " without a stream session")
  void shouldEndAWaitingRequestWhenTheServerShutsDownJustBeforeTheOtherRequestEndsWithoutASession()
      throws Exception {
    var missing = missingSessionThatDelivers(StreamDelivery.HLS);

    try (var restarting = request(missing)) {
      awaitAuthorityCheck();

      try (var waiting = request(missing)) {
        awaitHeld(waiting);
        // Only a request that looks for the stream session again after its wake runs this.
        streams.afterNextSnapshot(() -> letItEnd(restarting));

        heldRequests.wakeEveryRequestForShutdown();

        assertThatThrownBy(() -> waiting.await(BOUND))
            .isInstanceOf(StreamSessionStartsLaterException.class);
      }
    }
  }

  @Test
  @DisplayName(
      "Should wake a waiting request when the other request's restart ends without a stream session")
  void shouldWakeAWaitingRequestWhenTheOtherRequestsRestartEndsWithoutAStreamSession()
      throws Exception {
    var missing = missingSessionThatDelivers(StreamDelivery.HLS);

    try (var restarting = request(missing)) {
      awaitAuthorityCheck();

      try (var waiting = request(missing)) {
        awaitHeld(waiting);

        letItEnd(restarting);

        assertThat(waiting.await(BOUND)).isFalse();
      }
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(RestartMoment.class)
  @DisplayName(
      "Should let the request retry and leave nothing behind when the server shuts down during its"
          + " restart")
  void shouldLetTheRequestRetryAndLeaveNothingBehindWhenTheServerShutsDownDuringItsRestart(
      RestartMoment moment) throws Exception {
    var missing = missingSessionWithAStoredSource().build();
    atThe(moment, playbackSessions::close);

    try (var restarting = request(missing)) {
      authorityAnswers.countDown();

      assertThatThrownBy(() -> restarting.await(BOUND))
          .isInstanceOf(StreamSessionStartsLaterException.class);
    }

    assertThatItStartedAndLeftNothingBehind(missing);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(RestartMoment.class)
  @DisplayName(
      "Should refuse the request and leave nothing behind when the client stops the playback"
          + " session during its restart")
  void shouldRefuseTheRequestAndLeaveNothingBehindWhenTheClientStopsPlaybackDuringItsRestart(
      RestartMoment moment) throws Exception {
    var missing = missingSessionWithAStoredSource().build();
    var stopped =
        new PlaybackSessionRequest(
            missing.getPlaybackSessionId(), identityFor(missing.getAuthority()));
    atThe(moment, () -> playbackSessions.close(stopped));

    try (var restarting = request(missing)) {
      authorityAnswers.countDown();

      assertThat(restarting.await(BOUND)).isFalse();
    }

    assertThatItStartedAndLeftNothingBehind(missing);
  }

  // The shutdown marks the service as closed, and then waits for the first playback session.
  @Test
  @DisplayName(
      "Should let the request retry when the shutdown has yet to close the playback session that"
          + " replaced the stream session")
  void shouldLetTheRequestRetryWhenTheShutdownHasYetToCloseThePlaybackSessionThatReplacedIt()
      throws Exception {
    playUnder(FIRST_ID);
    var closedFirst = streams.getAllSessions().iterator().next();
    playUnder(SECOND_ID);
    var replaced = missingSessionWithAStoredSource().playbackSessionId(SECOND_ID).build();
    authorityAnswers.countDown();

    try (var end =
            HangingCleanup.of(
                registry::afterNextConditionalRemoval,
                () -> endBySweep(streams, playbackSessions, closedFirst));
        var shutdown = BoundedTask.start(() -> playbackSessions.close())) {
      await().atMost(BOUND).until(shutdown::isWaiting);
      assertThat(playbackSessions.activity(SECOND_ID)).isPresent();

      try (var request = request(replaced)) {
        assertThatThrownBy(() -> request.await(BOUND))
            .isInstanceOf(StreamSessionStartsLaterException.class);
      }

      end.finish();
      shutdown.await(BOUND);
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("movesOfOriginalAndAuto")
  @DisplayName(
      "Should keep the requested choice and the format change with its cause when another server"
          + " instance starts Original or Auto again")
  void shouldKeepTheRequestedChoiceAndTheFormatChangeWhenAnotherInstanceStartsOriginalOrAutoAgain(
      Move move) throws Exception {
    var signed = move.signed();

    var startedAgain = startAgainOnAnotherInstance(move.playing(), signed);

    assertThat(startedAgain.requestedChoice()).isEqualTo(signed.requestedChoice());
    assertThat(startedAgain.playbackChoice()).isEqualTo(move.plays());
    assertThat(startedAgain.formatChange()).isEqualTo(signed.formatChange());
    assertThat(startedAgain.formatChangeCause()).isEqualTo(signed.formatChangeCause());
    assertThat(startedAgain.offeredChoices())
        .containsExactly(VideoQuality.ORIGINAL, VideoQuality.AUTO);
  }

  static Stream<Move> movesOfOriginalAndAuto() {
    var encodesInAuto =
        Stream.of(
                PlaybackFormatChange.COPY_FAILED,
                PlaybackFormatChange.DIRECT_PLAY_FAILED,
                PlaybackFormatChange.STARTED_WITH_ENCODE,
                PlaybackFormatChange.SUBTITLE_TRACK_SWITCHED,
                PlaybackFormatChange.AUDIO_TRACK_SWITCHED)
            .map(change ->
                encodeOf(changed(VideoQuality.ORIGINAL, change)).plays(VideoQuality.AUTO).build());
    var others =
        Stream.of(
            encodeOf(changed(VideoQuality.ORIGINAL, PlaybackFormatChange.AUDIO_TRACK_SWITCHED))
                .playing(Playing.COPY)
                .plays(VideoQuality.AUTO)
                .build(),
            encodeOf(changed(VideoQuality.ORIGINAL, PlaybackFormatChange.DOLBY_VISION_STRIPPED))
                .playing(Playing.COPY)
                .build(),
            encodeOf(hdrNotKeptOver11MegabitsPerSecond(VideoQuality.AUTO)).build(),
            encodeOf(changed(VideoQuality.AUTO, PlaybackFormatChange.HDR_NOT_KEPT)).build(),
            encodeOf(SignedChoice.of(VideoQuality.ORIGINAL)).playing(Playing.DIRECT_PLAY).build(),
            encodeOf(SignedChoice.of(VideoQuality.ORIGINAL)).playing(Playing.COPY).build(),
            encodeOf(SignedChoice.of(VideoQuality.AUTO)).playing(Playing.COPY).build(),
            encodeOf(SignedChoice.of(VideoQuality.AUTO)).build());
    return Stream.concat(encodesInAuto, others);
  }

  // The capability declaration that a fixed quality needs isn't signed, so Auto takes its place.
  @ParameterizedTest(name = "{0}")
  @MethodSource("causesOfHdrNotKept")
  @DisplayName(
      "Should play Auto and keep HDR_NOT_KEPT with its cause when another server instance starts a"
          + " fixed quality again")
  void shouldPlayAutoAndKeepHdrNotKeptWithItsCauseWhenAnotherInstanceStartsAFixedQualityAgain(
      Optional<UploadBudgetCause> cause) throws Exception {
    var hdrNotKept = Optional.of(PlaybackFormatChange.HDR_NOT_KEPT);

    var startedAgain =
        startAgainOnAnotherInstance(
            Playing.ENCODE, new SignedChoice(VideoQuality.FULL_HD_1080P, hdrNotKept, cause));

    assertThatItPlaysAuto(startedAgain);
    assertThat(startedAgain.formatChange()).isEqualTo(hdrNotKept);
    assertThat(startedAgain.formatChangeCause()).isEqualTo(cause);
  }

  static Stream<Optional<UploadBudgetCause>> causesOfHdrNotKept() {
    return Stream.of(Optional.of(new UploadBudgetCause(11)), Optional.empty());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("movesOfAFixedQualityWithoutHdrNotKept")
  @DisplayName(
      "Should play Auto without a format change when another server instance starts a fixed quality"
          + " again that names no HDR_NOT_KEPT")
  void shouldPlayAutoWithoutAFormatChangeWhenAnotherInstanceStartsAFixedQualityWithoutHdrNotKept(
      Move move) throws Exception {
    var startedAgain = startAgainOnAnotherInstance(move.playing(), move.signed());

    assertThatItPlaysAuto(startedAgain);
    assertThat(startedAgain.formatChange()).isEmpty();
    assertThat(startedAgain.formatChangeCause()).isEmpty();
  }

  static Stream<Move> movesOfAFixedQualityWithoutHdrNotKept() {
    var fixed = VideoQuality.FULL_HD_1080P;
    return Stream.of(
        encodeOf(changed(fixed, PlaybackFormatChange.COPY_FAILED)).build(),
        encodeOf(changed(fixed, PlaybackFormatChange.DOLBY_VISION_STRIPPED))
            .playing(Playing.COPY)
            .build(),
        encodeOf(SignedChoice.of(fixed)).playing(Playing.COPY).build(),
        encodeOf(SignedChoice.of(fixed)).build());
  }

  private enum Playing {
    ENCODE,
    COPY,
    DIRECT_PLAY
  }

  // What one server instance plays and signs, and the choice that the next one plays.
  @Builder
  private record Move(Playing playing, SignedChoice signed, VideoQuality plays) {}

  // An encode that plays its requested choice.
  private static Move.MoveBuilder encodeOf(SignedChoice signed) {
    return Move.builder().playing(Playing.ENCODE).signed(signed).plays(signed.requestedChoice());
  }

  private static SignedChoice changed(VideoQuality requested, PlaybackFormatChange change) {
    return new SignedChoice(requested, Optional.of(change), Optional.empty());
  }

  private static SignedChoice hdrNotKeptOver11MegabitsPerSecond(VideoQuality requested) {
    return new SignedChoice(
        requested,
        Optional.of(PlaybackFormatChange.HDR_NOT_KEPT),
        Optional.of(new UploadBudgetCause(11)));
  }

  private static void assertThatItPlaysAuto(PlaybackSessionSnapshot startedAgain) {
    assertThat(startedAgain.requestedChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(startedAgain.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(startedAgain.offeredChoices())
        .containsExactly(VideoQuality.ORIGINAL, VideoQuality.AUTO);
  }

  // Returns what a query and a subscription of the playback session both read.
  private PlaybackSessionSnapshot startAgainOnAnotherInstance(Playing playing, SignedChoice signed)
      throws Exception {
    var missing = missingSessionWithAStoredSource(playing).build();
    authorityAnswers.countDown();

    try (var request = request(missing, signed)) {
      assertThat(request.await(BOUND)).isTrue();
    }

    var viewer =
        new PlaybackSessionRequest(
            missing.getPlaybackSessionId(), identityFor(missing.getAuthority()));
    var queried = playbackSessions.access(viewer).orElseThrow();
    assertThat(playbackSessions.observe(viewer)).contains(queried);
    return queried;
  }

  private void playUnder(UUID playbackSessionId) {
    playbackSessions.start(startPlaybackBuilder().playbackSessionId(playbackSessionId).build());
  }

  private enum RestartMoment {
    BEFORE_THE_STREAM_SESSION_REGISTERS,
    WHEN_THE_RESTART_IS_ANNOUNCED
  }

  private void atThe(RestartMoment moment, Runnable action) {
    switch (moment) {
      case BEFORE_THE_STREAM_SESSION_REGISTERS -> streams.whileStartingAgain(action);
      case WHEN_THE_RESTART_IS_ANNOUNCED -> events.whilePublishing(_ -> action.run());
    }
  }

  // Only a playback session that the restart held announces a change.
  private void assertThatItStartedAndLeftNothingBehind(StreamSession missing) {
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class))
        .isNotEmpty()
        .containsOnly(new PlaybackSessionChangedEvent(missing.getPlaybackSessionId()));
    assertThat(playbackSessions.holds(missing.getPlaybackSessionId())).isFalse();
    assertThat(playbackSessions.activity()).isEmpty();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  private void awaitAuthorityCheck() throws InterruptedException {
    assertThat(checksAuthority.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
  }

  private static void awaitHeld(BoundedTask<?> request) {
    await().atMost(BOUND).until(request::isAwaitingALatchWithoutDeadline);
  }

  private BoundedTask<Boolean> request(StreamSession missing) {
    return request(missing, SignedChoice.of(VideoQuality.AUTO));
  }

  private BoundedTask<Boolean> request(StreamSession missing, SignedChoice signed) {
    var url =
        new StreamRequestUrl(
            missing.getStreamSessionId(),
            signedDecisions.signedDecisionsOf(missing, signed),
            Optional.of(missing.getPlaybackSessionId().toString()));
    return BoundedTask.start(() ->
        restarts.ensureStreamSessionPresent(
            missing.getStreamSessionId(), () -> url, playbackIdentityFor(missing)));
  }

  private void holdAuthorityCheck() {
    checksAuthority.countDown();
    try {
      authorityAnswers.await();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  // No media file is stored, so the request ends without a stream session.
  private void letItEnd(BoundedTask<?> restarting) {
    authorityAnswers.countDown();
    try {
      restarting.await(BOUND);
    } catch (Exception failure) {
      throw new AssertionError(failure);
    }
  }

  // The identity of the playback token that the server issued for the stream session.
  private static AuthenticatedIdentity playbackIdentityFor(StreamSession session) {
    var authority = session.getAuthority();
    return AuthenticatedIdentityFixture.defaultIdentityBuilder()
        .accountId(authority.accountId())
        .authSessionId(authority.authSessionId())
        .householdId(authority.householdId())
        .contextHouseholdId(authority.householdId())
        .profileId(authority.profileId())
        .streamSessionId(session.getStreamSessionId())
        .build();
  }

  private StreamSession.StreamSessionBuilder missingSessionWithAStoredSource() throws IOException {
    return missingSessionWithAStoredSource(Playing.DIRECT_PLAY);
  }

  // Its signed decisions name the source file as it is stored, so it can start again.
  private StreamSession.StreamSessionBuilder missingSessionWithAStoredSource(Playing playing)
      throws IOException {
    var source = Files.write(directory.resolve("movie.mkv"), new byte[] {1, 2, 3, 4});
    var mediaFile =
        mediaFiles.save(MediaFile.builder().filepathUri(FilepathCodec.encode(source)).build());
    var probe = defaultProbeBuilder().containerFormat(Optional.of("matroska,webm")).build();
    probeResults.publish(
        ProbePublication.builder()
            .mediaFileId(mediaFile.getId())
            .snapshot(
                SourceFileSnapshot.of(Files.readAttributes(source, BasicFileAttributes.class)))
            .probeVersion(ProbeVersion.CURRENT)
            .outcome(ProbeFixture.completeProbe(probe))
            .build());
    if (!(probes.read(mediaFile.getId()) instanceof Outcome.Accepted(var stored))) {
      throw new AssertionError("The stored probe does not play");
    }

    var session =
        switch (playing) {
          case ENCODE ->
              defaultLadderSessionBuilder()
                  .transcodeDecision(
                      fullTranscodeDecisionBuilder("h264").audioStreamIndex(AUDIO_STREAM).build());
          case COPY ->
              defaultSessionBuilder()
                  .transcodeDecision(remuxDecisionBuilder().audioStreamIndex(AUDIO_STREAM).build());
          case DIRECT_PLAY -> directPlaySessionBuilder().sourceContainer(SourceContainer.MATROSKA);
        };
    return session.mediaFileId(mediaFile.getId()).sourcePath(source).mediaProbe(stored);
  }

  private static StreamSession missingSessionThatDelivers(StreamDelivery delivery) {
    return switch (delivery) {
      case HLS -> defaultSessionBuilder().build();
      case DIRECT_PLAY -> directPlaySessionBuilder().build();
    };
  }

  private static SignedDecisionsService signedDecisionsService(StreamingProperties properties) {
    var crypto = new TokenCryptoConfig();
    var keys = crypto.tokenSigningKeys(tokenProperties());
    return new SignedDecisionsService(crypto.jwtEncoder(keys), keys, properties);
  }
}
