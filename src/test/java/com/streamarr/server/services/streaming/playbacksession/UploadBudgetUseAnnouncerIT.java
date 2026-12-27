package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.support.ServerSettingsTestSupport.resetServerSettings;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.services.audit.SystemWork;
import com.streamarr.server.services.events.serversettings.ServerSettingChangedEvent;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.serversettings.UploadBudgetSetting;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.activestream.ActiveStreamSnapshots;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Upload Budget Use Announcer Integration Tests")
class UploadBudgetUseAnnouncerIT extends AbstractIntegrationTest {

  private static final Duration BOUND = Duration.ofSeconds(10);

  @Autowired private ServerSettingsService serverSettings;
  @Autowired private AuthTestSupport auth;
  @Autowired private TransactionTemplate transactions;
  @Autowired private DSLContext dsl;

  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final PlaybackSessionService playback =
      playbackServiceBuilder(new FakeCreatingStreamingService()).build();
  private AuthTestSupport.TestIdentity serverAdmin;
  private UploadBudgetUseAnnouncer announcer;

  @BeforeEach
  void setUp() {
    resetServerSettings(dsl);
    serverAdmin = auth.createAdminIdentity();
    announcer =
        UploadBudgetUseAnnouncer.builder()
            .serverSettings(serverSettings)
            .playbackSessions(playback)
            .otherHolders(new ActiveStreamSnapshots(Clock.systemUTC(), _ -> {}))
            .eventPublisher(events)
            .containedFailures(new ContainedFailureMetrics(new SimpleMeterRegistry()))
            .build();
  }

  @AfterEach
  void tearDown() {
    resetServerSettings(dsl);
    auth.deleteIdentity(serverAdmin);
  }

  @Test
  @DisplayName(
      "Should let a listener read that the budget is off when another change turned it off before"
          + " the announcement of an older change")
  void shouldLetAListenerReadThatTheBudgetIsOffWhenAnotherChangeCameBeforeTheAnnouncement()
      throws InterruptedException {
    acceptedPlayback(playback.start(startPlaybackBuilder().build()));
    var read = new LinkedBlockingQueue<UploadBudgetSetting>();
    events.whilePublishing(_ -> read.add(serverSettings.uploadBudget()));

    turnTheBudgetOn(() -> BoundedTask.runWithin(BOUND, () -> resetServerSettings(dsl)));

    assertThat(read.poll(BOUND.toSeconds(), TimeUnit.SECONDS))
        .extracting(UploadBudgetSetting::internetUploadMegabitsPerSecond)
        .isEqualTo(Optional.empty());
  }

  // The committing thread runs the action before it tells the announcer of its change.
  private void turnTheBudgetOn(BoundedTask.Action afterTheCommit) {
    SystemWork.runAsSystemActor(() ->
        transactions.executeWithoutResult(_ -> {
          assertThat(
                  serverSettings.changeUploadBudget(auth.identityOf(serverAdmin), Optional.of(20)))
              .isInstanceOf(Outcome.Accepted.class);
          TransactionSynchronizationManager.registerSynchronization(
              new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                  try {
                    afterTheCommit.run();
                  } catch (Exception e) {
                    throw new AssertionError("The other change failed", e);
                  }

                  announcer.onServerSettingChanged(
                      new ServerSettingChangedEvent(
                          ServerSettingChangedEvent.Setting.UPLOAD_BUDGET));
                }
              });
        }));
  }
}
