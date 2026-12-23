package com.streamarr.server.services.streaming.signed;

import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.support.TokenTestSupport.tokenProperties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.config.security.TokenCryptoConfig;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.exceptions.StreamSessionStartsLaterException;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.StreamRequestUrl;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.support.BoundedTask;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Stream Session Restarts Tests")
class StreamSessionRestartsTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  private final CountDownLatch checksAuthority = new CountDownLatch(1);
  private final CountDownLatch authorityAnswers = new CountDownLatch(1);

  private FakeCreatingStreamingService streams;
  private HeldSegmentRequests heldRequests;
  private SignedDecisionsService signedDecisions;
  private StreamSessionRestarts restarts;

  @BeforeEach
  void setUp() {
    streams = new FakeCreatingStreamingService();
    var executor = new FakeTranscodeExecutor();
    heldRequests = executor.heldSegmentRequests();
    var properties = StreamingProperties.builder().build();
    signedDecisions = signedDecisionsService(properties);
    var authorityGate = new FakePlaybackAuthorityGate();
    authorityGate.onNextCheck(this::holdAuthorityCheck);
    restarts =
        new StreamSessionRestarts(
            signedDecisions,
            streams,
            playbackServiceBuilder(streams).build(),
            authorityGate,
            new FakeMediaFileRepository(),
            playbackProbeServiceBuilder(new FakeMediaFileContainerInfoRepository()).build(),
            (_, _) -> {
              throw new AssertionError("No restart reaches the subtitles");
            },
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

  private void awaitAuthorityCheck() throws InterruptedException {
    assertThat(checksAuthority.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
  }

  private static void awaitHeld(BoundedTask<?> request) {
    await().atMost(BOUND).until(request::isAwaitingALatchWithoutDeadline);
  }

  private BoundedTask<Boolean> request(StreamSession missing) {
    var url =
        new StreamRequestUrl(
            missing.getStreamSessionId(),
            signedDecisions.signedDecisionsOf(missing),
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
        .profileId(authority.profileId())
        .streamSessionId(session.getStreamSessionId())
        .build();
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
