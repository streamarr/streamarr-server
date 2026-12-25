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
import com.streamarr.server.services.events.serversettings.UploadBudgetChangedEvent;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

@Tag("UnitTest")
@DisplayName("Upload Budget Use Announcer Tests")
class UploadBudgetUseAnnouncerTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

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
          .eventPublisher(events)
          .containedFailures(new ContainedFailureMetrics(meters))
          .checkExecutor(Runnable::run)
          .build();

  @BeforeEach
  void startTheServerWhileTheBudgetIsOff() {
    streams.shapeSessionsByCommand(
        (command, session) -> session.networkRoute(command.networkRoute()));
    announcer.onApplicationReady();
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
      "Should announce nothing when a ServerAdmin enters another upload speed at a server that"
          + " started with the budget on")
  void
      shouldAnnounceNothingWhenAServerAdminEntersAnotherSpeedAtAServerThatStartedWithTheBudgetOn() {
    var settingsAtTheStart = storedSettings.findAll().getFirst();
    settingsAtTheStart.setInternetUploadMegabitsPerSecond(20);
    storedSettings.save(settingsAtTheStart);
    announcer.onApplicationReady();
    playOver(NetworkRoute.INTERNET);

    saveUploadBudget(Optional.of(30));

    assertThat(announced()).isEmpty();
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
      "Should count the failure and announce the playback session at the next change when the"
          + " database does not answer")
  void shouldCountTheFailureAndAnnounceAtTheNextChangeWhenTheDatabaseDoesNotAnswer() {
    var playing = playOver(NetworkRoute.INTERNET);
    storedSettings.duringTheFirstReadAfterTheNextSave(() -> {
      throw new DataAccessResourceFailureException("The database does not answer");
    });
    saveUploadBudget(Optional.of(20));
    assertThat(announced()).isEmpty();
    assertThat(noticeFailures()).isOne();

    saveUploadBudget(Optional.of(30));

    assertThat(announced()).containsExactly(playing);
  }

  @Test
  @DisplayName(
      "Should announce every turn of the upload budget when a check that read an older setting"
          + " ends after the next change")
  void shouldAnnounceEveryTurnWhenACheckThatReadAnOlderSettingEndsAfterTheNextChange()
      throws Exception {
    var playing = playOver(NetworkRoute.INTERNET);
    var readTheOlderSetting = new CountDownLatch(1);
    var databaseAnswers = new CountDownLatch(1);
    storedSettings.duringTheFirstReadAfterTheNextSave(() -> {
      readTheOlderSetting.countDown();
      awaitWithinBound(databaseAnswers);
    });

    try (var turnsOn = BoundedTask.start(() -> saveUploadBudget(Optional.of(20)))) {
      awaitWithinBound(readTheOlderSetting);
      try (var turnsOff = BoundedTask.start(() -> saveUploadBudget(Optional.empty()))) {
        await().atMost(BOUND).until(() -> turnsOff.isDone() || turnsOff.isBlockedOnAMonitor());
        databaseAnswers.countDown();
        turnsOn.await(BOUND);
        turnsOff.await(BOUND);
      }
    }

    saveUploadBudget(Optional.of(20));

    assertThat(announced()).containsExactly(playing, playing, playing);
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
    if (event instanceof UploadBudgetChangedEvent) {
      announcer.onUploadBudgetChanged();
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

  /** The settings row of a database whose first answer after a save can fail or come late. */
  private static final class StoredSettings extends FakeServerSettingsRepository {

    private volatile Runnable duringTheFirstReadAfterTheNextSave = () -> {};
    private volatile Runnable duringTheNextRead = () -> {};

    private void duringTheFirstReadAfterTheNextSave(Runnable action) {
      duringTheFirstReadAfterTheNextSave = action;
    }

    @Override
    public <S extends ServerSettings> S save(S settings) {
      var saved = super.save(settings);
      duringTheNextRead = duringTheFirstReadAfterTheNextSave;
      duringTheFirstReadAfterTheNextSave = () -> {};
      return saved;
    }

    // Each read has a copy of its own, so a later save does not change an earlier answer.
    @Override
    public List<ServerSettings> findAll() {
      List<ServerSettings> answer = List.of(super.findAll().getFirst().toBuilder().build());
      var action = duringTheNextRead;
      duringTheNextRead = () -> {};
      action.run();
      return answer;
    }
  }
}
