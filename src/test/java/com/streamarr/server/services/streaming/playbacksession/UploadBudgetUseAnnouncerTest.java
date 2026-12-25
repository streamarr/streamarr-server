package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.accountScopedBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.mintHandle;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.ServerSettings;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.services.events.serversettings.ServerSettingChangedEvent;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.activestream.ActiveStreamSnapshots;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.StreamSessionSuspensionChangedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

@Tag("UnitTest")
@DisplayName("Upload Budget Use Announcer Tests")
class UploadBudgetUseAnnouncerTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  private Executor announcementExecutor = Runnable::run;
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final StoredSettings storedSettings = new StoredSettings();
  private final ServerSettingsService settings =
      new ServerSettingsService(
          new FakeAuthorizationService(accountScopedBuilder().build()),
          storedSettings,
          this::commit);
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final PlaybackSessionService playback = playbackServiceBuilder(streams).build();
  private final UploadBudgetUseAnnouncer announcer =
      UploadBudgetUseAnnouncer.builder()
          .serverSettings(settings)
          .playbackSessions(playback)
          .otherHolders(new ActiveStreamSnapshots(Clock.systemUTC(), _ -> {}))
          .eventPublisher(events)
          .containedFailures(new ContainedFailureMetrics(meters))
          .announcementExecutor(announcement -> announcementExecutor.execute(announcement))
          .build();

  @BeforeEach
  void shapeStreamSessionsByCommand() {
    streams.shapeSessionsByCommand(
        (command, session) -> session.networkRoute(command.networkRoute()));
  }

  @Test
  @DisplayName(
      "Should announce every playback session over the internet when a ServerAdmin turns the upload"
          + " budget on")
  void shouldAnnounceEveryInternetPlaybackSessionWhenAServerAdminTurnsTheUploadBudgetOn() {
    var first = playOver(NetworkRoute.INTERNET);
    var second = playOver(NetworkRoute.INTERNET);

    saveUploadBudget(Optional.of(20));

    assertThat(announced()).containsExactlyInAnyOrder(first, second);
  }

  @Test
  @DisplayName(
      "Should announce a playback session over the internet when a ServerAdmin turns the upload"
          + " budget off")
  void shouldAnnounceAnInternetPlaybackSessionWhenAServerAdminTurnsTheUploadBudgetOff() {
    saveUploadBudget(Optional.of(20));
    var playing = playOver(NetworkRoute.INTERNET);

    saveUploadBudget(Optional.empty());

    assertThat(announced()).containsExactly(playing);
  }

  @Test
  @DisplayName(
      "Should announce nothing for a playback session over the local network when the upload budget"
          + " turns on and off")
  void shouldAnnounceNothingForALocalNetworkPlaybackSessionWhenTheUploadBudgetTurnsOnAndOff() {
    playOver(NetworkRoute.LOCAL_NETWORK);

    saveUploadBudget(Optional.of(20));
    saveUploadBudget(Optional.empty());

    assertThat(announced()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should announce a playback session whose stream session is suspended when the upload budget"
          + " turns on")
  void shouldAnnounceAPlaybackSessionWhoseStreamSessionIsSuspendedWhenTheUploadBudgetTurnsOn() {
    // Its use changes from BUDGET_OFF to SUSPENDED.
    var suspended = playOver(NetworkRoute.INTERNET);
    suspend(suspended);

    saveUploadBudget(Optional.of(20));

    assertThat(announced()).containsExactly(suspended);
  }

  @Test
  @DisplayName(
      "Should announce nothing for a playback session without a stream session when the upload"
          + " budget turns on")
  void shouldAnnounceNothingForAPlaybackSessionWithoutAStreamSessionWhenTheBudgetTurnsOn() {
    fail(playOver(NetworkRoute.INTERNET));

    saveUploadBudget(Optional.of(20));

    assertThat(announced()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should announce a playback session that started in between when a ServerAdmin turns the"
          + " upload budget on and off before the announcement of the first change")
  void shouldAnnounceAPlaybackSessionThatStartedInBetweenWhenTheBudgetTurnsOnAndOff() {
    var waiting = new ArrayDeque<Runnable>();
    announcementExecutor = waiting::add;
    saveUploadBudget(Optional.of(20));
    var startedWhileOn = playOver(NetworkRoute.INTERNET);
    saveUploadBudget(Optional.empty());

    waiting.forEach(Runnable::run);

    assertThat(announced()).contains(startedWhileOn);
  }

  @Test
  @DisplayName(
      "Should announce the other playback session and count the failure when a listener fails on"
          + " the first one")
  void shouldAnnounceTheOtherPlaybackSessionWhenAListenerFailsOnTheFirstOne() {
    var first = playOver(NetworkRoute.INTERNET);
    var second = playOver(NetworkRoute.INTERNET);
    var failed = new ArrayList<UUID>();
    events.whilePublishing(event -> {
      if (failed.isEmpty()) {
        failed.add(((PlaybackSessionChangedEvent) event).playbackSessionId());
        throw new IllegalStateException("The listener failed");
      }
    });

    saveUploadBudget(Optional.of(20));

    assertThat(Stream.concat(failed.stream(), announced().stream()))
        .containsExactlyInAnyOrder(first, second);
    assertThat(noticeFailures()).isOne();
  }

  @Test
  @DisplayName(
      "Should announce a later change when a listener still handles the announcement of an earlier"
          + " one")
  void shouldAnnounceALaterChangeWhenAListenerStillHandlesTheAnnouncementOfAnEarlierOne()
      throws Exception {
    var playing = playOver(NetworkRoute.INTERNET);
    var listening = new CountDownLatch(1);
    var listenerEnds = new CountDownLatch(1);
    events.whilePublishing(_ -> {
      if (listening.getCount() > 0) {
        listening.countDown();
        awaitWithinBound(listenerEnds);
      }
    });

    try (var earlier = BoundedTask.start(() -> saveUploadBudget(Optional.of(20)))) {
      awaitWithinBound(listening);
      try (var later = BoundedTask.start(() -> saveUploadBudget(Optional.empty()))) {
        await().atMost(BOUND).until(() -> later.isDone() || later.isBlockedOnAMonitor());

        assertThat(announced()).containsExactly(playing);

        listenerEnds.countDown();
        later.await(BOUND);
        earlier.await(BOUND);
      } finally {
        listenerEnds.countDown();
      }
    }
  }

  @Test
  @DisplayName(
      "Should count the failure when the database does not answer after a stream session was"
          + " suspended")
  void shouldCountTheFailureWhenTheDatabaseDoesNotAnswerAfterAStreamSessionWasSuspended() {
    var suspended = playOver(NetworkRoute.INTERNET);
    suspend(suspended);
    var registration = streamSessionOf(suspended).getRegistration();
    saveUploadBudget(Optional.of(20));
    events.clear();
    storedSettings.stopAnswering();

    announcer.onStreamSessionSuspensionChanged(
        new StreamSessionSuspensionChangedEvent(registration));

    assertThat(announced()).isEmpty();
    assertThat(noticeFailures()).isOne();
  }

  private static void awaitWithinBound(CountDownLatch latch) {
    try {
      assertThat(latch.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted at the race point", interrupted);
    }
  }

  private void saveUploadBudget(Optional<Integer> megabitsPerSecond) {
    var outcome = settings.changeUploadBudget(accountScopedBuilder().build(), megabitsPerSecond);
    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
  }

  private void commit(Object event) {
    if (event instanceof ServerSettingChangedEvent changed) {
      announcer.onServerSettingChanged(changed);
    }
  }

  private UUID playOver(NetworkRoute route) {
    return acceptedPlayback(playback.start(startPlaybackBuilder().networkRoute(route).build()))
        .playbackSessionId();
  }

  private void suspend(UUID playbackSessionId) {
    streamSessionOf(playbackSessionId).setHandle(mintHandle(1L, TranscodeStatus.SUSPENDED));
  }

  private void fail(UUID playbackSessionId) {
    playback.onTerminalTranscodeFailure(
        TerminalTranscodeFailureEvent.builder()
            .registration(streamSessionOf(playbackSessionId).getRegistration())
            .jobAttemptId(UUID.randomUUID())
            .variantLabel(StreamSession.defaultVariant())
            .failure(TranscodeFailure.INVALID_SPECIFICATION)
            .build());
    assertThat(playback.activity(playbackSessionId).orElseThrow().currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Failed.class);
  }

  private StreamSession streamSessionOf(UUID playbackSessionId) {
    var attempt = playback.activity(playbackSessionId).orElseThrow().currentFormatAttempt();
    assertThat(attempt).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    return ((PlaybackFormatAttempt.Ready) attempt).session();
  }

  private List<UUID> announced() {
    return events.getEventsOfType(PlaybackSessionChangedEvent.class).stream()
        .map(PlaybackSessionChangedEvent::playbackSessionId)
        .toList();
  }

  private double noticeFailures() {
    return meters
        .get("streamarr.streaming.contained_failures")
        .tag("operation", "upload_budget_use_notice")
        .counter()
        .count();
  }

  /** The settings row of a database that can stop answering. */
  private static final class StoredSettings extends FakeServerSettingsRepository {

    private boolean answers = true;

    private void stopAnswering() {
      answers = false;
    }

    @Override
    public List<ServerSettings> findAll() {
      if (!answers) {
        throw new DataAccessResourceFailureException("The database does not answer");
      }

      return super.findAll();
    }
  }
}
