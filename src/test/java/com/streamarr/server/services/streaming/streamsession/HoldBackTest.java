package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.Registrations.reg;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.FakeTranscodeExecutor.HeldBack;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.properties.StreamingProperties;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The default marks: held above 60 s of own media ahead of the viewer, released at 30 s. */
@Tag("UnitTest")
@DisplayName("Hold-Back Tests")
class HoldBackTest {

  private static final ExecutionTargetId WORKER = new ExecutionTargetId("worker");
  private static final ExecutionTargetId OTHER_WORKER = new ExecutionTargetId("other-worker");

  private final FakeTranscodeExecutor executor = new FakeTranscodeExecutor();
  private final MutableClock clock = new MutableClock();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final HoldBack holdBack =
      new HoldBack(executor, StreamingProperties.builder().build(), clock, meters);
  private final StreamSessionRegistration registration = reg(UUID.randomUUID());
  private final UUID attemptId = UUID.randomUUID();

  @Test
  @DisplayName(
      "Should hold back a job attempt only once its lead exceeds the high-water mark, until its"
          + " viewer reaches the low-water mark")
  void shouldHoldBackAJobAttemptOnlyOnceItsLeadExceedsTheHighWaterMark() {
    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 60)));
    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 61)));

    assertThat(executor.holdBacks())
        .containsExactly(new HeldBack(WORKER, Map.of(attemptId, Duration.ofSeconds(31))));
  }

  @Test
  @DisplayName(
      "Should record how long the server took to send a hold-back when it holds back a job attempt")
  void shouldRecordHowLongTheServerTookToSendAHoldBackWhenItHoldsBackAJobAttempt() {
    var time = new MockClock();
    var timedMeters = new SimpleMeterRegistry(SimpleConfig.DEFAULT, time);
    var slowExecutor =
        new FakeTranscodeExecutor() {
          @Override
          public void holdBack(ExecutionTargetId target, Map<UUID, Duration> releaseAfter) {
            time.add(Duration.ofSeconds(2));
          }
        };
    var timedHoldBack =
        new HoldBack(slowExecutor, StreamingProperties.builder().build(), clock, timedMeters);

    timedHoldBack.reconsider(registration, List.of(lead(WORKER, attemptId, 61)));

    var sends =
        timedMeters
            .get("streamarr.streaming.pause_command_send")
            .tag("command", "hold_back")
            .timer();
    assertThat(sends.count()).isOne();
    assertThat(sends.totalTime(TimeUnit.SECONDS)).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "Should keep a held job attempt's release without another command while its viewer plays at"
          + " real time")
  void shouldKeepAHeldJobAttemptsReleaseWithoutAnotherCommandWhileItsViewerPlaysAtRealTime() {
    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 66)));

    clock.advance(Duration.ofSeconds(6));
    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 60)));
    clock.advance(Duration.ofSeconds(6));
    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 54)));

    assertThat(executor.holdBacks()).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should send an earlier release when the viewer moves ahead faster than real time while the"
          + " job attempt stays above the low-water mark")
  void shouldSendAnEarlierReleaseWhenTheViewerMovesAheadFasterThanRealTime() {
    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 66)));

    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 40)));

    assertThat(executor.holdBacks().getLast())
        .isEqualTo(new HeldBack(WORKER, Map.of(attemptId, Duration.ofSeconds(10))));
  }

  @Test
  @DisplayName("Should release a held job attempt once its lead falls to the low-water mark")
  void shouldReleaseAHeldJobAttemptOnceItsLeadFallsToTheLowWaterMark() {
    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 66)));

    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 30)));

    assertThat(executor.holdBacks().getLast()).isEqualTo(new HeldBack(WORKER, Map.of()));
  }

  @Test
  @DisplayName(
      "Should hold back again only above the high-water mark once the worker released a job"
          + " attempt at its release time")
  void shouldHoldBackAgainOnlyAboveTheHighWaterMarkOnceTheWorkerReleasedAJobAttempt() {
    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 66)));
    clock.advance(Duration.ofSeconds(37));

    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 50)));
    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 61)));

    assertThat(executor.holdBacks())
        .containsExactly(
            new HeldBack(WORKER, Map.of(attemptId, Duration.ofSeconds(36))),
            new HeldBack(WORKER, Map.of()),
            new HeldBack(WORKER, Map.of(attemptId, Duration.ofSeconds(31))));
  }

  @Test
  @DisplayName(
      "Should send a command without a job attempt before a new hold of it once the release time"
          + " that the server counted has passed")
  void shouldSendACommandWithoutAJobAttemptBeforeANewHoldOfItOnceTheReleaseTimeHasPassed() {
    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 66)));
    clock.advance(Duration.ofSeconds(37));

    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 72)));

    assertThat(executor.holdBacks())
        .containsExactly(
            new HeldBack(WORKER, Map.of(attemptId, Duration.ofSeconds(36))),
            new HeldBack(WORKER, Map.of()),
            new HeldBack(WORKER, Map.of(attemptId, Duration.ofSeconds(42))));
  }

  @Test
  @DisplayName(
      "Should release a job attempt explicitly when its player waits after the release time that the"
          + " server counted, since the worker may have received the hold late")
  void
      shouldReleaseAJobAttemptExplicitlyWhenItsPlayerWaitsAfterTheReleaseTimeThatTheServerCounted() {
    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 66)));
    clock.advance(Duration.ofSeconds(40));

    holdBack.reconsider(registration, List.of());

    assertThat(executor.holdBacks().getLast()).isEqualTo(new HeldBack(WORKER, Map.of()));
  }

  @Test
  @DisplayName(
      "Should raise both marks by how much the longest media segment ahead outlasts the target"
          + " segment duration, so a resume leaves the viewer time to produce it")
  void shouldRaiseBothMarksByHowMuchTheLongestMediaSegmentAheadOutlastsTheTargetSegmentDuration() {
    // A 45 s merged segment ahead outlasts the 6 s target by 39 s: the job attempt is held above 99
    // s
    // and released at 69 s.
    holdBack.reconsider(
        registration,
        List.of(
            leadBuilder(WORKER, attemptId, 99)
                .longestSegmentAhead(Duration.ofSeconds(45))
                .build()));
    holdBack.reconsider(
        registration,
        List.of(
            leadBuilder(WORKER, attemptId, 100)
                .longestSegmentAhead(Duration.ofSeconds(45))
                .build()));

    assertThat(executor.holdBacks())
        .containsExactly(new HeldBack(WORKER, Map.of(attemptId, Duration.ofSeconds(31))));
  }

  @Test
  @DisplayName(
      "Should keep another stream session's hold on the same worker when one stream session's job"
          + " attempt is released")
  void shouldKeepAnotherStreamSessionsHoldOnTheSameWorkerWhenOneIsReleased() {
    var otherSession = reg(UUID.randomUUID());
    var otherAttempt = UUID.randomUUID();
    holdBack.reconsider(otherSession, List.of(lead(WORKER, otherAttempt, 70)));
    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 66)));

    holdBack.reconsider(registration, List.of());

    assertThat(executor.holdBacks())
        .containsExactly(
            new HeldBack(WORKER, Map.of(otherAttempt, Duration.ofSeconds(40))),
            new HeldBack(
                WORKER,
                Map.of(otherAttempt, Duration.ofSeconds(40), attemptId, Duration.ofSeconds(36))),
            new HeldBack(WORKER, Map.of(otherAttempt, Duration.ofSeconds(40))));
  }

  @Test
  @DisplayName(
      "Should send each worker only its own holds and release them all when the stream session"
          + " ends")
  void shouldSendEachWorkerOnlyItsOwnHoldsAndReleaseThemAllWhenTheStreamSessionEnds() {
    var otherAttempt = UUID.randomUUID();
    holdBack.reconsider(
        registration, List.of(lead(WORKER, attemptId, 66), lead(OTHER_WORKER, otherAttempt, 90)));

    holdBack.forget(registration);

    assertThat(executor.holdBacks())
        .containsExactlyInAnyOrder(
            new HeldBack(WORKER, Map.of(attemptId, Duration.ofSeconds(36))),
            new HeldBack(OTHER_WORKER, Map.of(otherAttempt, Duration.ofSeconds(60))),
            new HeldBack(WORKER, Map.of()),
            new HeldBack(OTHER_WORKER, Map.of()));
  }

  @Test
  @DisplayName(
      "Should count each hold started and each hold ended, a lapsed hold held again counting as"
          + " both")
  void shouldCountEachHoldStartedAndEachHoldEndedWhenALapsedHoldIsHeldAgain() {
    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 66)));
    clock.advance(Duration.ofSeconds(37));
    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 72)));

    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 30)));

    assertThat(executor.holdBacks()).hasSize(4);
    assertThat(count("streamarr.streaming.hold_backs")).isEqualTo(2);
    assertThat(count("streamarr.streaming.hold_back_releases")).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "Should count no hold started or ended when a command only moves a held job attempt's"
          + " release earlier")
  void shouldCountNoHoldStartedOrEndedWhenACommandOnlyMovesAHeldJobAttemptsReleaseEarlier() {
    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 66)));

    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 40)));

    assertThat(executor.holdBacks()).hasSize(2);
    assertThat(count("streamarr.streaming.hold_backs")).isEqualTo(1);
    assertThat(count("streamarr.streaming.hold_back_releases")).isZero();
  }

  @Test
  @DisplayName(
      "Should count another stream session's hold on the same worker once, however many commands"
          + " list it")
  void shouldCountAnotherStreamSessionsHoldOnTheSameWorkerOnceHoweverManyCommandsListIt() {
    var otherSession = reg(UUID.randomUUID());
    var otherAttempt = UUID.randomUUID();
    holdBack.reconsider(otherSession, List.of(lead(WORKER, otherAttempt, 70)));
    holdBack.reconsider(registration, List.of(lead(WORKER, attemptId, 66)));

    holdBack.forget(registration);

    assertThat(executor.holdBacks()).hasSize(3);
    assertThat(count("streamarr.streaming.hold_backs")).isEqualTo(2);
    assertThat(count("streamarr.streaming.hold_back_releases")).isEqualTo(1);
  }

  private double count(String name) {
    return meters.counter(name).count();
  }

  // A lead whose segments ahead last the plain 6 s.
  private static HoldBack.AttemptLead lead(ExecutionTargetId target, UUID attemptId, long seconds) {
    return leadBuilder(target, attemptId, seconds).build();
  }

  private static HoldBack.AttemptLead.AttemptLeadBuilder leadBuilder(
      ExecutionTargetId target, UUID attemptId, long seconds) {
    return HoldBack.AttemptLead.builder()
        .attemptId(attemptId)
        .target(target)
        .lead(Duration.ofSeconds(seconds))
        .longestSegmentAhead(Duration.ofSeconds(6));
  }
}
