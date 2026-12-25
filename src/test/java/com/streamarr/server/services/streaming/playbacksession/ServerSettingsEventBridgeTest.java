package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.accountScopedBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.events.serversettings.ServerSettingChangedEvent;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.activestream.ActiveStreamSnapshots;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.settings.v1.ServerSettingsEvent;
import com.streamarr.settings.v1.UploadBudgetChanged;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Server Settings Event Bridge Tests")
class ServerSettingsEventBridgeTest {

  private final FakeServerSettingsRepository sharedSettings = new FakeServerSettingsRepository();
  private final List<LinkedNats> natsServer = new ArrayList<>();
  private final Instance here = new Instance();
  private final Instance elsewhere = new Instance();

  @Test
  @DisplayName(
      "Should announce a playback session on the instance that holds it when a ServerAdmin turns"
          + " the upload budget on at another instance")
  void shouldAnnounceAPlaybackSessionWhereItIsHeldWhenTheBudgetTurnsOnAtAnotherInstance() {
    var playing = here.play();

    elsewhere.saveUploadBudget(Optional.of(20));

    assertThat(here.announced()).containsExactly(playing);
  }

  @Test
  @DisplayName(
      "Should announce the playback session when the instance that holds it reconnects after it"
          + " missed the change")
  void
      shouldAnnounceThePlaybackSessionWhenTheInstanceThatHoldsItReconnectsAfterItMissedTheChange() {
    var playing = here.play();
    here.nats.disconnect();
    elsewhere.saveUploadBudget(Optional.of(20));
    assertThat(here.announced()).isEmpty();

    here.nats.reconnect();

    assertThat(here.announced()).containsExactly(playing);
  }

  @Test
  @DisplayName(
      "Should announce a playback session that started while the budget was on when its instance"
          + " reconnects after it missed that the budget turned on and off")
  void shouldAnnounceAPlaybackSessionStartedInBetweenWhenItsInstanceMissedBothChanges() {
    here.nats.disconnect();
    elsewhere.saveUploadBudget(Optional.of(20));
    var startedWhileOn = here.play();
    elsewhere.saveUploadBudget(Optional.empty());
    assertThat(here.announced()).isEmpty();

    here.nats.reconnect();

    assertThat(here.announced()).containsExactly(startedWhileOn);
  }

  @Test
  @DisplayName(
      "Should announce the playback session when the instance that saved the change without NATS"
          + " reconnects")
  void shouldAnnounceThePlaybackSessionWhenTheInstanceThatSavedTheChangeWithoutNatsReconnects() {
    var playing = here.play();
    elsewhere.nats.disconnect();
    elsewhere.saveUploadBudget(Optional.of(20));
    assertThat(here.announced()).isEmpty();

    elsewhere.nats.reconnect();

    assertThat(here.announced()).containsExactly(playing);
  }

  @Test
  @DisplayName("Should announce nothing when this server instance receives its own message")
  void shouldAnnounceNothingWhenThisServerInstanceReceivesItsOwnMessage() {
    here.play();
    turnTheBudgetOnWithoutAMessage();

    elsewhere.nats.publish(
        NatsSubject.SERVER_SETTINGS_EVENTS,
        ServerSettingsEvent.newBuilder()
            .setServerInstanceId(here.serverInstance.id().toString())
            .setUploadBudgetChanged(UploadBudgetChanged.getDefaultInstance())
            .build());

    assertThat(here.announced()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should ignore a changed setting that a later version of the contract added when its message"
          + " arrives")
  void shouldIgnoreAChangedSettingThatALaterVersionAddedWhenItsMessageArrives() {
    here.play();
    turnTheBudgetOnWithoutAMessage();

    elsewhere.nats.publish(
        NatsSubject.SERVER_SETTINGS_EVENTS,
        ServerSettingsEvent.newBuilder()
            .setServerInstanceId(elsewhere.serverInstance.id().toString())
            .setUnknownFields(
                NatsTraffic.newerKindCarrying(UploadBudgetChanged.getDefaultInstance()))
            .build());

    assertThat(here.announced()).isEmpty();
  }

  private void turnTheBudgetOnWithoutAMessage() {
    var settings = sharedSettings.findAll().getFirst();
    settings.setInternetUploadMegabitsPerSecond(20);
    sharedSettings.save(settings);
  }

  /** One server instance, which shares its database and its NATS server with the other one. */
  private final class Instance {

    private final ServerInstance serverInstance = new ServerInstance();
    private final LinkedNats nats = new LinkedNats();
    private final CapturingEventPublisher events = new CapturingEventPublisher();
    private final PlaybackSessionService playback =
        playbackServiceBuilder(new FakeCreatingStreamingService()).build();
    private final ServerSettingsService settings =
        new ServerSettingsService(
            new FakeAuthorizationService(accountScopedBuilder().build()),
            sharedSettings,
            this::commit);
    private final UploadBudgetUseAnnouncer announcer =
        UploadBudgetUseAnnouncer.builder()
            .serverSettings(settings)
            .playbackSessions(playback)
            .otherHolders(new ActiveStreamSnapshots(Clock.systemUTC(), _ -> {}))
            .eventPublisher(events)
            .containedFailures(new ContainedFailureMetrics(new SimpleMeterRegistry()))
            .announcementExecutor(Runnable::run)
            .build();
    private final ServerSettingsEventBridge bridge =
        ServerSettingsEventBridge.builder()
            .nats(nats)
            .serverInstance(serverInstance)
            .uploadBudgetUse(announcer)
            .build();

    private UUID play() {
      return acceptedPlayback(playback.start(startPlaybackBuilder().build())).playbackSessionId();
    }

    private void saveUploadBudget(Optional<Integer> megabitsPerSecond) {
      var outcome = settings.changeUploadBudget(accountScopedBuilder().build(), megabitsPerSecond);
      assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    }

    private void commit(Object event) {
      if (event instanceof ServerSettingChangedEvent changed) {
        announcer.onServerSettingChanged(changed);
        bridge.onServerSettingChanged(changed);
      }
    }

    private List<UUID> announced() {
      return events.getEventsOfType(PlaybackSessionChangedEvent.class).stream()
          .map(PlaybackSessionChangedEvent::playbackSessionId)
          .toList();
    }
  }

  /** Delivers each message's bytes at once to every connected instance, its publisher included. */
  private final class LinkedNats extends NatsMessaging {

    private final List<Subscription<?>> subscriptions = new ArrayList<>();
    private final List<Runnable> reconnectActions = new ArrayList<>();
    private boolean connected = true;

    private LinkedNats() {
      super(new NatsProperties("nats://not-connected"));
      natsServer.add(this);
    }

    private void disconnect() {
      connected = false;
    }

    private void reconnect() {
      connected = true;
      reconnectActions.forEach(Runnable::run);
    }

    @Override
    public <T extends Message> void subscribe(NatsSubject<T> subject, Consumer<T> receiver) {
      subscriptions.add(new Subscription<>(subject, receiver));
    }

    @Override
    public void whenReconnected(Runnable action) {
      reconnectActions.add(action);
    }

    @Override
    public <T extends Message> boolean publish(NatsSubject<T> subject, T message) {
      if (connected) {
        natsServer.stream()
            .filter(receiving -> receiving.connected)
            .flatMap(receiving -> receiving.subscriptions.stream())
            .filter(subscription -> subscription.subject().equals(subject))
            .forEach(subscription -> subscription.deliver(message));
      }

      return connected;
    }
  }

  private record Subscription<T extends Message>(NatsSubject<T> subject, Consumer<T> receiver) {

    // A subject carries one message type.
    @SuppressWarnings("unchecked")
    private void deliver(Message message) {
      try {
        receiver.accept((T) message.getParserForType().parseFrom(message.toByteArray()));
      } catch (InvalidProtocolBufferException e) {
        throw new AssertionError("The message does not parse", e);
      }
    }
  }
}
