package com.streamarr.server.services.streaming.delivery;

import static com.streamarr.server.fixtures.Registrations.reg;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Held Segment Requests Tests")
class HeldSegmentRequestsTest {

  private static final Duration NO_WAIT = Duration.ZERO;
  private static final Duration BOUNDED_WAIT = Duration.ofSeconds(5);
  private static final int RACE_ROUNDS = 500;

  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final HeldSegmentRequests heldRequests = new HeldSegmentRequests(meterRegistry);
  private final StreamSessionRegistration registration = reg(UUID.randomUUID());

  @Test
  @DisplayName("Should reject a missing meter registry when held requests are created")
  void shouldRejectMissingMeterRegistryWhenHeldRequestsAreCreated() {
    assertThatThrownBy(() -> new HeldSegmentRequests(null))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  @DisplayName("Should fire a taken wake when its variant wakes after the wake was taken")
  void shouldFireTakenWakeWhenItsVariantWakesAfterTheWakeWasTaken() throws Exception {
    var wake = heldRequests.nextWake(registration, "720p");

    heldRequests.wakeVariant(registration, "720p");

    assertThat(wake.await(BOUNDED_WAIT)).isTrue();
  }

  @Test
  @DisplayName("Should share one wake between every request held on the same variant")
  void shouldShareOneWakeBetweenEveryRequestHeldOnTheSameVariant() throws Exception {
    var first = heldRequests.nextWake(registration, "720p");
    var second = heldRequests.nextWake(registration, "720p");

    heldRequests.wakeVariant(registration, "720p");

    assertThat(first.await(BOUNDED_WAIT)).isTrue();
    assertThat(second.await(BOUNDED_WAIT)).isTrue();
  }

  @Test
  @DisplayName(
      "Should fire an audio rendition's held wake when its rendition, any variant of its stream"
          + " session or the stream session wakes")
  void shouldFireAnAudioRenditionsHeldWakeWhenItsRenditionAnyVariantOrItsStreamSessionWakes()
      throws Exception {
    var byItsRendition = heldRequests.nextAudioRenditionWake(registration, 2);
    heldRequests.wakeAudioRendition(registration, 2);
    var byAVariant = heldRequests.nextAudioRenditionWake(registration, 2);
    heldRequests.wakeVariant(registration, "720p");
    var byTheStreamSession = heldRequests.nextAudioRenditionWake(registration, 2);
    heldRequests.wakeSession(registration);

    assertThat(byItsRendition.await(BOUNDED_WAIT)).isTrue();
    assertThat(byAVariant.await(BOUNDED_WAIT)).isTrue();
    assertThat(byTheStreamSession.await(BOUNDED_WAIT)).isTrue();
  }

  @Test
  @DisplayName(
      "Should leave an audio rendition's held wake unfired when another rendition or another stream"
          + " session wakes")
  void shouldLeaveAnAudioRenditionsHeldWakeUnfiredWhenAnotherRenditionOrStreamSessionWakes()
      throws Exception {
    var held = heldRequests.nextAudioRenditionWake(registration, 2);
    var other = reg(UUID.randomUUID());

    heldRequests.wakeAudioRendition(registration, 1);
    heldRequests.wakeAudioRendition(other, 2);
    heldRequests.wakeVariant(other, "720p");
    heldRequests.wakeSession(other);

    assertThat(held.await(NO_WAIT)).isFalse();
  }

  @Test
  @DisplayName(
      "Should leave the held wakes of a stream session unfired when an earlier start of it wakes")
  void shouldLeaveTheHeldWakesOfAStreamSessionUnfiredWhenAnEarlierStartOfItWakes()
      throws Exception {
    var earlier = StreamSessionRegistration.forStartOf(registration.streamSessionId());
    var video = heldRequests.nextWake(registration, "720p");
    var rendition = heldRequests.nextAudioRenditionWake(registration, 2);

    heldRequests.wakeVariant(earlier, "720p");
    heldRequests.wakeAudioRendition(earlier, 2);
    heldRequests.wakeAudioRenditions(earlier);
    heldRequests.wakeSession(earlier);

    assertThat(video.await(NO_WAIT)).isFalse();
    assertThat(rendition.await(NO_WAIT)).isFalse();
  }

  @Test
  @DisplayName("Should fire the wake of a request that waits for a restart when that restart ends")
  void shouldFireTheWakeOfARequestThatWaitsForARestartWhenThatRestartEnds() throws Exception {
    var streamSessionId = registration.streamSessionId();
    var waiting = heldRequests.nextRestartWake(streamSessionId);
    var waitingForAnother = heldRequests.nextRestartWake(UUID.randomUUID());

    heldRequests.wakeRestart(streamSessionId);

    assertThat(waiting.await(BOUNDED_WAIT)).isTrue();
    assertThat(waitingForAnother.await(NO_WAIT)).isFalse();
  }

  @Test
  @DisplayName("Should count a request that waits for a restart until it closes its wake")
  void shouldCountARequestThatWaitsForARestartUntilItClosesItsWake() {
    var closed = heldRequests.nextRestartWake(registration.streamSessionId());
    heldRequests.nextRestartWake(registration.streamSessionId());

    closed.close();

    assertThat(heldRequestCount()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should leave a variant's held wake unfired when an audio rendition of its stream session"
          + " wakes")
  void shouldLeaveAVariantsHeldWakeUnfiredWhenAnAudioRenditionOfItsStreamSessionWakes()
      throws Exception {
    var held = heldRequests.nextWake(registration, "720p");

    heldRequests.wakeAudioRendition(registration, 2);

    assertThat(held.await(NO_WAIT)).isFalse();
  }

  @Test
  @DisplayName(
      "Should count three held requests when one of four audio rendition and variant holders closes"
          + " its wake")
  void shouldCountThreeHeldRequestsWhenOneOfFourRenditionAndVariantHoldersClosesItsWake() {
    var closed = heldRequests.nextAudioRenditionWake(registration, 2);
    heldRequests.nextAudioRenditionWake(registration, 2);
    heldRequests.nextAudioRenditionWake(registration, 1);
    heldRequests.nextWake(registration, "720p");

    closed.close();

    assertThat(heldRequestCount()).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "Should reject a missing stream session when a request waits on or wakes an audio rendition")
  void shouldRejectAMissingStreamSessionWhenARequestWaitsOnOrWakesAnAudioRendition() {
    assertThatThrownBy(() -> heldRequests.nextAudioRenditionWake(null, 2))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("registration");
    assertThatThrownBy(() -> heldRequests.wakeAudioRendition(null, 2))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("registration");
  }

  @Test
  @DisplayName(
      "Should fire a taken audio rendition's wake on the rendition's next wake when a variant of"
          + " its stream session wakes while the wake is taken")
  void shouldFireATakenAudioRenditionWakeWhenAVariantOfItsStreamSessionWakesWhileItIsTaken()
      throws Exception {
    for (var round = 0; round < RACE_ROUNDS; round++) {
      var racing = reg(UUID.randomUUID());
      var stop = new AtomicBoolean();
      var spinning = new CountDownLatch(1);
      var waking =
          Thread.ofVirtual()
              .start(() -> {
                while (!stop.get()) {
                  heldRequests.wakeVariant(racing, "720p");
                  spinning.countDown();
                }
              });
      assertThat(spinning.await(BOUNDED_WAIT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();

      try (var wake = heldRequests.nextAudioRenditionWake(racing, 2)) {
        stop.set(true);
        waking.join();
        heldRequests.wakeAudioRendition(racing, 2);

        assertThat(wake.await(NO_WAIT)).isTrue();
      }
    }
  }

  @Test
  @DisplayName(
      "Should keep an audio rendition request's demand on a variant when another request's demand"
          + " on the variant ends while it is counted")
  void shouldKeepAnAudioRenditionsDemandOnAVariantWhenAnotherDemandOnItEndsWhileItIsCounted()
      throws Exception {
    for (var round = 0; round < RACE_ROUNDS; round++) {
      var racing = reg(UUID.randomUUID());
      var stop = new AtomicBoolean();
      var spinning = new CountDownLatch(1);
      var other =
          Thread.ofVirtual()
              .start(() -> {
                while (!stop.get()) {
                  heldRequests.holdRenditionDemand(racing, "720p");
                  spinning.countDown();
                  heldRequests.releaseRenditionDemand(racing, "720p");
                }
              });
      assertThat(spinning.await(BOUNDED_WAIT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();

      heldRequests.holdRenditionDemand(racing, "720p");
      stop.set(true);
      other.join();

      assertThat(heldRequests.holdsRequestsOn(racing, "720p")).isTrue();
      heldRequests.releaseRenditionDemand(racing, "720p");
      assertThat(heldRequests.holdsRequestsOn(racing, "720p")).isFalse();
    }
  }

  @Test
  @DisplayName("Should count every request that holds a wake until the request closes it")
  void shouldCountEveryRequestThatHoldsWakeUntilTheRequestClosesIt() {
    var first = heldRequests.nextWake(registration, "720p");
    heldRequests.nextWake(registration, "720p");
    heldRequests.nextWake(registration, "1080p");

    first.close();

    assertThat(heldRequestCount()).isEqualTo(2);
  }

  @Test
  @DisplayName("Should fire a held wake when another request on its variant closed its own wake")
  void shouldFireHeldWakeWhenAnotherRequestOnItsVariantClosedItsOwnWake() throws Exception {
    var closed = heldRequests.nextWake(registration, "720p");
    var held = heldRequests.nextWake(registration, "720p");
    closed.close();

    heldRequests.wakeVariant(registration, "720p");

    assertThat(held.await(BOUNDED_WAIT)).isTrue();
  }

  @Test
  @DisplayName("Should keep the next wake held when a request closes a wake that already fired")
  void shouldKeepNextWakeHeldWhenARequestClosesAWakeThatAlreadyFired() throws Exception {
    var fired = heldRequests.nextWake(registration, "720p");
    heldRequests.wakeVariant(registration, "720p");
    var next = heldRequests.nextWake(registration, "720p");

    fired.close();
    heldRequests.wakeVariant(registration, "720p");

    assertThat(next.await(BOUNDED_WAIT)).isTrue();
    assertThat(heldRequestCount()).isZero();
  }

  @Test
  @DisplayName("Should count no request when every wake has fired")
  void shouldCountNoRequestWhenEveryWakeHasFired() {
    heldRequests.nextWake(registration, "720p");
    heldRequests.nextWake(registration, "1080p");

    heldRequests.wakeSession(registration);

    assertThat(heldRequestCount()).isZero();
  }

  private double heldRequestCount() {
    return meterRegistry.get("streamarr.streaming.held_segment_requests").gauge().value();
  }

  @Test
  @DisplayName("Should leave a wake unfired when another variant of the session wakes")
  void shouldLeaveWakeUnfiredWhenAnotherVariantOfTheSessionWakes() throws Exception {
    var wake = heldRequests.nextWake(registration, "720p");

    heldRequests.wakeVariant(registration, "1080p");
    heldRequests.wakeVariant(reg(UUID.randomUUID()), "720p");

    assertThat(wake.await(NO_WAIT)).isFalse();
  }

  @Test
  @DisplayName("Should hand out an unfired wake when it is taken after its variant woke")
  void shouldHandOutUnfiredWakeWhenItIsTakenAfterItsVariantWoke() throws Exception {
    heldRequests.nextWake(registration, "720p");
    heldRequests.wakeVariant(registration, "720p");

    var wake = heldRequests.nextWake(registration, "720p");

    assertThat(wake.await(NO_WAIT)).isFalse();
  }

  @Test
  @DisplayName("Should fire the wake of every variant of a session when the session wakes")
  void shouldFireWakeOfEveryVariantOfSessionWhenTheSessionWakes() throws Exception {
    var standard = heldRequests.nextWake(registration, "720p");
    var high = heldRequests.nextWake(registration, "1080p");
    var otherSession = heldRequests.nextWake(reg(UUID.randomUUID()), "720p");

    heldRequests.wakeSession(registration);

    assertThat(standard.await(BOUNDED_WAIT)).isTrue();
    assertThat(high.await(BOUNDED_WAIT)).isTrue();
    assertThat(otherSession.await(NO_WAIT)).isFalse();
  }

  @Test
  @DisplayName("Should fire the wake of every session when the server shuts down")
  void shouldFireWakeOfEverySessionWhenTheServerShutsDown() throws Exception {
    var held = heldRequests.nextWake(registration, "720p");
    var otherSession = heldRequests.nextWake(reg(UUID.randomUUID()), "1080p");

    heldRequests.wakeEveryRequestForShutdown();

    assertThat(held.await(BOUNDED_WAIT)).isTrue();
    assertThat(otherSession.await(BOUNDED_WAIT)).isTrue();
    assertThat(heldRequests.isShuttingDown()).isTrue();
  }

  @Test
  @DisplayName("Should fire the wake of every audio rendition when the server shuts down")
  void shouldFireWakeOfEveryAudioRenditionWhenTheServerShutsDown() throws Exception {
    var rendition = heldRequests.nextAudioRenditionWake(registration, 2);
    var otherSession = heldRequests.nextAudioRenditionWake(reg(UUID.randomUUID()), 1);

    heldRequests.wakeEveryRequestForShutdown();

    assertThat(rendition.await(BOUNDED_WAIT)).isTrue();
    assertThat(otherSession.await(BOUNDED_WAIT)).isTrue();
  }
}
