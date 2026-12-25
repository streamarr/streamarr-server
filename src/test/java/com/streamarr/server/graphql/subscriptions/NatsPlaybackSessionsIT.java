package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.PlaybackSessionDetailsFixture.hlsStreamSessionDetailsBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionDetailsFixture.playbackSessionDetailsBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionEventBridgeFixture.unconnectedBridgeBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.mintHandle;
import static com.streamarr.server.support.ServerSettingsTestSupport.resetServerSettings;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.google.protobuf.InvalidProtocolBufferException;
import com.streamarr.playback.v1.PlaybackSessionProto.PlaybackSessionChanged;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.properties.AuthTokenProperties;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.auth.TokenClaims;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.activestream.ActiveStreamService;
import com.streamarr.server.services.streaming.activestream.ActiveStreamSnapshotBridge;
import com.streamarr.server.services.streaming.activestream.ActiveStreamSnapshots;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionChange;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionDetails;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionMessages;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.ServerSettingsEventBridge;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import com.streamarr.server.services.streaming.playbacksession.UploadBudgetUseAnnouncer;
import com.streamarr.server.services.streaming.playlist.UploadBudget;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.GraphQlHttpTestClient;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import com.streamarr.server.support.TokenTestSupport;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import io.nats.client.Message;
import io.nats.client.Subscription;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@Tag("IntegrationTest")
@DisplayName("NATS Playback Session Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ActiveStreamSubscriptionIT.RegisteringStreams.class)
// The context stays connected to the shared NATS server, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class NatsPlaybackSessionsIT extends AbstractIntegrationTest {

  private static final String CHANGED = "playbackSessionChanged";
  private static final Duration BOUND = Duration.ofSeconds(10);
  private static final String STATE =
      """
      id formatAttemptCount
      currentFormatAttempt {
        __typename
        ... on ReadyPlaybackFormatAttempt {
          streamSession { id uploadBudgetUse ... on HlsStreamSession { streamUrl } }
        }
      }
      """;

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport auth;
  @Autowired private AuthTokenProperties tokenProperties;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private LibraryRepository libraries;
  @Autowired private MovieRepository movies;
  @Autowired private ServerInstance serverInstance;
  @Autowired private PlaybackSessionService playbackSessions;
  @Autowired private ApplicationEventPublisher events;
  @Autowired private TransactionTemplate transactions;
  @Autowired private ServerSettingsService serverSettings;
  @Autowired private UploadBudget uploadBudget;
  @Autowired private ProducerLifecycleService producerLifecycle;
  @Autowired private RuntimeStreamSessionRegistry streamSessions;
  @Autowired private MediaFileRepository mediaFiles;
  @Autowired private DSLContext dsl;
  private final List<GraphQlTransportWsTestClient> sockets = new ArrayList<>();
  private final List<String> openPlaybacks = new ArrayList<>();
  private final List<AuthTestSupport.TestIdentity> outsiders = new ArrayList<>();
  private final UUID otherInstance = UUID.randomUUID();
  private ActiveSubscriptions activeSubscriptions;
  private GraphQlHttpTestClient http;
  private AuthTestSupport.TestIdentity viewer;
  private PlaybackAuthority owner;
  private Connection otherProcess;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> NatsServerContainer.shared().url());
  }

  @BeforeEach
  void openClients() {
    activeSubscriptions = new ActiveSubscriptions(meterRegistry);
    http = new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)));
    viewer = auth.createIdentity();
    owner = auth.profileIdentityOf(viewer).playbackAuthority();
    otherProcess = NatsServerContainer.shared().connect();
  }

  @AfterEach
  void releaseResources() throws InterruptedException {
    openPlaybacks.forEach(this::destroyPlayback);
    sockets.forEach(GraphQlTransportWsTestClient::close);
    otherProcess.close();
    http.close();
    activeSubscriptions.awaitNoneActive();
    resetServerSettings(dsl);
    outsiders.forEach(auth::deleteIdentity);
    auth.deleteIdentity(viewer);
  }

  @Test
  @DisplayName(
      "Should publish the change with its owner and no playback token when a playback session that"
          + " this server instance holds changes")
  void shouldPublishTheChangeWithItsOwnerAndNoPlaybackTokenWhenAHeldPlaybackSessionChanges()
      throws InterruptedException {
    var published = otherProcess.subscribe("streamarr.playback.*");
    flush();

    var playbackId = startPlayback(savedMovieFile());

    var raw = nextReadyMessageOf(published, playbackId);
    assertThat(raw.getSubject()).isEqualTo(subjectOf(UUID.fromString(playbackId)));
    var message = parse(raw.getData());
    assertThat(message.getServerInstanceId()).isEqualTo(serverInstance.id().toString());
    assertThat(PlaybackSessionMessages.fromMessage(message).owner()).isEqualTo(owner);
    assertThat(message.toString()).doesNotContain("&t=");
    var ready = message.getPlaybackSession().getReady();
    assertThat(queriedStreamUrl(playbackId))
        .startsWith("/api/stream/%s/%s/".formatted(ready.getId(), ready.getSignedDecisions()));
  }

  @Test
  @DisplayName(
      "Should publish only the next committed change when a timeline change and a rolled-back"
          + " change come first")
  void shouldPublishOnlyTheNextCommittedChangeWhenATimelineChangeAndARolledBackChangeComeFirst()
      throws InterruptedException {
    var published = otherProcess.subscribe("streamarr.playback.*");
    flush();
    var playbackId = startPlayback(savedMovieFile());
    var playbackSessionId = UUID.fromString(playbackId);
    nextReadyMessageOf(published, playbackId);

    events.publishEvent(
        new PlaybackSessionChangedEvent(
            playbackSessionId, PlaybackSessionChangedEvent.Change.TIMELINE));
    transactions.executeWithoutResult(transaction -> {
      events.publishEvent(new PlaybackSessionChangedEvent(playbackSessionId));
      transaction.setRollbackOnly();
    });
    failTheStreamSessionOf(playbackSessionId);

    var first = parse(nextMessageOf(published, playbackId).getData());
    assertThat(first.getPlaybackSession().hasFailed())
        .as("the failed attempt in %s", first)
        .isTrue();
  }

  @Test
  @DisplayName(
      "Should deliver the change with a playback token for its owner when another server instance"
          + " that holds the playback session publishes it")
  void shouldDeliverTheChangeWithAPlaybackTokenForItsOwnerWhenAnotherInstancePublishesIt() {
    var streamSession = hlsStreamSessionDetailsBuilder(owner.profileId()).build();
    var details =
        playbackSessionDetailsBuilder()
            .currentFormatAttempt(new PlaybackSessionDetails.FormatAttempt.Ready(streamSession))
            .build();
    var socket = follow(details.id(), CHANGED);

    publishUntilDelivered(socket, CHANGED, messageOf(details, owner));

    var streamUrl =
        changeIn(socket.nextMessageFor(CHANGED))
            .at("/currentFormatAttempt/streamSession/streamUrl")
            .asString();
    var root = "/api/stream/%s/%s/".formatted(streamSession.id(), streamSession.signedDecisions());
    assertThat(streamUrl).startsWith(root + "multivariant.m3u8?ps=" + details.id() + "&t=");
    var token =
        TokenTestSupport.decode(streamUrl.substring(streamUrl.indexOf("&t=") + 3), tokenProperties);
    assertThat(token.getClaimAsString(TokenClaims.SESSION_ID))
        .isEqualTo(owner.authSessionId().toString());
  }

  @Test
  @DisplayName(
      "Should deliver the change that another server instance publishes when this server instance"
          + " stops holding the playback session that the owner follows")
  void shouldDeliverThePublishedChangeWhenThisInstanceStopsHoldingThePlaybackSession() {
    var playbackId = startPlayback(savedMovieFile());
    var playbackSessionId = UUID.fromString(playbackId);
    var socket = follow(playbackSessionId, CHANGED);
    var destroyed = destroyPlayback(playbackId);
    openPlaybacks.remove(playbackId);
    assertThat(destroyed.path("errors").isMissingNode()).as("errors in %s", destroyed).isTrue();
    assertThat(playbackSessions.held(playbackSessionId)).isEmpty();

    publishUntilDelivered(socket, CHANGED, messageOf(attempt(playbackSessionId, 7), owner));

    assertThat(attemptCountsOf(socket, CHANGED)).contains(7);
  }

  // NATS hands this server instance its own message before the fence that another process
  // publishes after it, so a second delivery of the change would arrive before the fence.
  @Test
  @DisplayName(
      "Should deliver each change of a playback session that this server instance holds to its"
          + " owner once when NATS delivers the change back")
  void shouldDeliverEachChangeHereToItsOwnerOnceWhenNatsDeliversTheChangeBack()
      throws InterruptedException {
    var playbackId = startPlayback(savedMovieFile());
    var playbackSessionId = UUID.fromString(playbackId);
    var socket = follow(playbackSessionId, CHANGED);
    publishUntilDelivered(socket, CHANGED, messageOf(attempt(playbackSessionId, 5), owner));
    var published = otherProcess.subscribe(subjectOf(playbackSessionId));
    flush();

    events.publishEvent(new PlaybackSessionChangedEvent(playbackSessionId));
    var changedHere =
        parse(nextReadyMessageOf(published, playbackId).getData()).getPlaybackSession();
    var fence = messageOf(attempt(playbackSessionId, 9), owner);
    otherProcess.publish(subjectOf(fence), fence.toByteArray());

    awaitAttemptCount(socket, CHANGED, 9);
    assertThat(attemptCountsOf(socket, CHANGED))
        .containsOnlyOnce(changedHere.getFormatAttemptCount());
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PlaybackSubscriptionIT.Outsider.class)
  @DisplayName(
      "Should deliver nothing when an outsider owns the change that another server instance"
          + " publishes")
  void shouldDeliverNothingWhenAnOutsiderOwnsThePublishedChange(
      PlaybackSubscriptionIT.Outsider outsider) {
    var stranger = outsider.of(auth, viewer);
    outsiders.add(stranger);
    var strangersAuthority = auth.profileIdentityOf(stranger).playbackAuthority();
    var playbackSessionId = UUID.randomUUID();
    var socket = follow(playbackSessionId, CHANGED);
    var refused = messageOf(attempt(playbackSessionId, 2), strangersAuthority);
    var probe = messageOf(attempt(playbackSessionId, 1), owner);

    publishUntilDelivered(socket, CHANGED, refused, probe);

    assertThat(attemptCountsOf(socket, CHANGED)).containsOnly(1);
  }

  @ParameterizedTest
  @EnumSource(SkippedMessage.class)
  @DisplayName(
      "Should skip a message and keep listening when this server instance published it or cannot"
          + " read it")
  void shouldSkipAMessageAndKeepListeningWhenThisInstancePublishedItOrCannotReadIt(
      SkippedMessage kind) {
    var playbackSessionId = UUID.randomUUID();
    var socket = follow(playbackSessionId, CHANGED);
    var readable = messageOf(attempt(playbackSessionId, 2), owner).toBuilder();
    var skipped =
        switch (kind) {
          case FROM_THIS_SERVER_INSTANCE ->
              readable.setServerInstanceId(serverInstance.id().toString()).build();
          case UNREADABLE -> readable.setHouseholdId("none").build();
        };
    var probe = messageOf(attempt(playbackSessionId, 1), owner);

    publishUntilDelivered(socket, CHANGED, skipped, probe);

    assertThat(attemptCountsOf(socket, CHANGED)).containsOnly(1);
  }

  @Test
  @DisplayName(
      "Should listen once on a playback session's subject and hand each change to every operation"
          + " when several operations follow it")
  void shouldListenOnceAndHandEachChangeToEveryOperationWhenSeveralOperationsFollowIt() {
    var server = NatsServerContainer.shared();
    var playbackSessionId = UUID.randomUUID();
    var subject = "streamarr.playback." + playbackSessionId;
    var socket = follow(playbackSessionId, "first");
    socket.subscribe("second", changes(playbackSessionId));
    activeSubscriptions.awaitCount(CHANGED, 2);
    await().atMost(BOUND).until(() -> server.subscriptionsOn(subject) == 1);
    publishUntilDelivered(socket, "second", messageOf(attempt(playbackSessionId, 1), owner));

    for (var count : List.of(2, 3)) {
      var message = messageOf(attempt(playbackSessionId, count), owner);
      otherProcess.publish(subjectOf(message), message.toByteArray());
    }

    for (var operation : List.of("first", "second")) {
      awaitAttemptCount(socket, operation, 3);
      assertThat(attemptCountsOf(socket, operation)).containsOnlyOnce(2);
    }

    socket.complete("first");
    activeSubscriptions.awaitCount(CHANGED, 1);
    var afterFirst = messageOf(attempt(playbackSessionId, 4), owner);
    otherProcess.publish(subjectOf(afterFirst), afterFirst.toByteArray());
    awaitAttemptCount(socket, "second", 4);
    assertThat(attemptCountsOf(socket, "second")).containsOnlyOnce(4);

    socket.complete("second");
    await().atMost(BOUND).until(() -> server.subscriptionsOn(subject) == 0);
  }

  @Test
  @DisplayName(
      "Should deliver the new use of the upload budget when a ServerAdmin turns the budget on and"
          + " off at another server instance than the one that holds the playback session")
  void shouldDeliverTheNewUploadBudgetUseWhenTheBudgetTurnsOnAndOffAtAnotherInstance() {
    var server = NatsServerContainer.shared();
    try (var holder = new HoldingInstance()) {
      var playbackSessionId = holder.play();
      var socket = follow(playbackSessionId, CHANGED);
      NatsTraffic.publishUntil(
          () -> holder.changes.publish(playbackSessionId),
          () -> !socket.receivedMessages().isEmpty());
      await().atMost(BOUND).until(() -> server.subscriptionsOn("streamarr.settings.events") >= 2);

      changeUploadBudget("20");
      awaitUploadBudgetUse(socket, UploadBudgetUse.COUNTED);

      changeUploadBudget("null");
      awaitUploadBudgetUse(socket, UploadBudgetUse.BUDGET_OFF);
    }
  }

  @Test
  @DisplayName(
      "Should deliver the new use of the upload budget when a ServerAdmin turns the budget on and"
          + " off at the server instance that holds the playback session")
  void shouldDeliverTheNewUploadBudgetUseWhenTheBudgetTurnsOnAndOffHere() {
    var socket = follow(UUID.fromString(startPlayback(savedMovieFile())), CHANGED);

    changeUploadBudget("20");
    awaitUploadBudgetUse(socket, UploadBudgetUse.COUNTED);

    changeUploadBudget("null");
    awaitUploadBudgetUse(socket, UploadBudgetUse.BUDGET_OFF);
  }

  @Test
  @DisplayName(
      "Should deliver the new use of the upload budget when the server suspends the stream session"
          + " while the budget is on")
  void shouldDeliverTheNewUploadBudgetUseWhenTheServerSuspendsTheStreamSession() {
    var playbackSessionId = UUID.fromString(startPlayback(savedMovieFile()));
    var socket = follow(playbackSessionId, CHANGED);
    changeUploadBudget("20");
    awaitUploadBudgetUse(socket, UploadBudgetUse.COUNTED);

    suspendTheStreamSessionOf(playbackSessionId);

    awaitUploadBudgetUse(socket, UploadBudgetUse.SUSPENDED);
  }

  @Test
  @DisplayName(
      "Should deliver changes only from the server instance that plays a moved playback session when"
          + " a ServerAdmin turns the budget on and off")
  void shouldDeliverChangesOnlyFromTheInstanceThatPlaysAMovedPlaybackSessionWhenTheBudgetChanges() {
    var server = NatsServerContainer.shared();
    try (var left = new HoldingInstance()) {
      var moved = UUID.fromString(startPlayback(savedMovieFile()));
      left.keepASuspendedCopyOf(moved);
      var stillThere = left.play();
      var socket = follow(moved, CHANGED);
      socket.subscribe("still there", changes(stillThere));
      activeSubscriptions.awaitCount(CHANGED, 2);
      await().atMost(BOUND).until(() -> left.snapshots.hold(moved));
      await().atMost(BOUND).until(() -> server.subscriptionsOn("streamarr.settings.events") >= 2);
      for (var followed : List.of(moved, stillThere)) {
        await().atMost(BOUND).until(() -> server.subscriptionsOn(subjectOf(followed)) == 1);
      }

      changeUploadBudget("20");
      awaitUploadBudgetUse(socket, "still there", UploadBudgetUse.COUNTED);
      awaitUploadBudgetUse(socket, CHANGED, UploadBudgetUse.COUNTED);
      changeUploadBudget("null");
      awaitUploadBudgetUse(socket, "still there", UploadBudgetUse.BUDGET_OFF);
      awaitUploadBudgetUse(socket, CHANGED, UploadBudgetUse.BUDGET_OFF);

      var playing = playbackSessions.held(moved).orElseThrow().snapshot().currentFormatAttempt();
      assertThat(streamSessionIdsOf(socket, CHANGED))
          .containsOnly(playing.streamSessionId().toString());
    }
  }

  private void changeUploadBudget(String megabitsPerSecond) {
    var serverAdmin = auth.createAdminIdentity();
    outsiders.add(serverAdmin);
    var changed =
        http.execute(
            auth.accountBearer(serverAdmin),
            """
            mutation {
              changeUploadBudget(input: {internetUploadMegabitsPerSecond: %s}) {
                uploadBudgetSetting { internetUploadMegabitsPerSecond }
              }
            }
            """
                .formatted(megabitsPerSecond));
    assertThat(
            changed.at(
                "/data/changeUploadBudget/uploadBudgetSetting/internetUploadMegabitsPerSecond"))
        .as("the saved setting in %s", changed)
        .hasToString(megabitsPerSecond);
  }

  private static void awaitUploadBudgetUse(
      GraphQlTransportWsTestClient socket, UploadBudgetUse expected) {
    awaitUploadBudgetUse(socket, CHANGED, expected);
  }

  private static void awaitUploadBudgetUse(
      GraphQlTransportWsTestClient socket, String operation, UploadBudgetUse expected) {
    var use = "";
    while (!expected.name().equals(use)) {
      use =
          changeIn(socket.nextMessageFor(operation))
              .at("/currentFormatAttempt/streamSession/uploadBudgetUse")
              .asString();
    }
  }

  /**
   * A server instance beside the one under test, which holds the viewer's playback session and
   * shares the PostgreSQL and NATS servers.
   */
  private final class HoldingInstance implements AutoCloseable {

    private final NatsMessaging nats =
        new NatsMessaging(new NatsProperties(NatsServerContainer.shared().url()));
    private final PlaybackSessionService held =
        playbackServiceBuilder(new FakeCreatingStreamingService()).build();
    private final ActiveStreamSnapshots snapshots =
        new ActiveStreamSnapshots(Clock.systemUTC(), _ -> {});
    private final PlaybackSessionEventBridge changes;

    private HoldingInstance() {
      var instance = new ServerInstance();
      changes =
          unconnectedBridgeBuilder(held, mediaFiles)
              .nats(nats)
              .serverInstance(instance)
              .uploadBudget(uploadBudget)
              .build();
      var announcer =
          UploadBudgetUseAnnouncer.builder()
              .serverSettings(serverSettings)
              .playbackSessions(held)
              .otherHolders(snapshots)
              .eventPublisher(this::publishAChange)
              .containedFailures(new ContainedFailureMetrics(new SimpleMeterRegistry()))
              .build();
      ServerSettingsEventBridge.builder()
          .nats(nats)
          .serverInstance(instance)
          .uploadBudgetUse(announcer)
          .build();
      ActiveStreamSnapshotBridge.builder()
          .nats(nats)
          .serverInstance(instance)
          .activeStreams(
              ActiveStreamService.builder().playbackSessions(held).snapshots(snapshots).build())
          .snapshots(snapshots)
          .build();
      nats.start();
    }

    private UUID play() {
      return play(startPlaybackBuilder());
    }

    private UUID play(
        StartPlaybackSessionCommand.StartPlaybackSessionCommandBuilder playbackBuilder) {
      var viewing = playbackBuilder.identity(auth.profileIdentityOf(viewer)).build();
      return acceptedPlayback(held.start(viewing)).playbackSessionId();
    }

    private void keepASuspendedCopyOf(UUID playbackSessionId) {
      play(startPlaybackBuilder().playbackSessionId(playbackSessionId));
      var attempt = held.held(playbackSessionId).orElseThrow().snapshot().currentFormatAttempt();
      ((PlaybackFormatAttempt.Ready) attempt)
          .session()
          .setHandle(mintHandle(1L, TranscodeStatus.SUSPENDED));
    }

    private void publishAChange(Object event) {
      changes.publish(((PlaybackSessionChangedEvent) event).playbackSessionId());
    }

    @Override
    public void close() {
      nats.stop();
    }
  }

  private enum SkippedMessage {
    FROM_THIS_SERVER_INSTANCE,
    UNREADABLE
  }

  private GraphQlTransportWsTestClient follow(UUID playbackSessionId, String operation) {
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, auth.profileBearer(viewer));
    sockets.add(socket);
    socket.subscribe(operation, changes(playbackSessionId));
    activeSubscriptions.awaitCount(CHANGED, 1);
    return socket;
  }

  private static String changes(UUID playbackSessionId) {
    return """
    subscription { playbackSessionChanged(playbackSessionId: "%s") { %s } }
    """
        .formatted(playbackSessionId, STATE);
  }

  // The listen opens after the operation starts, so the other instance publishes again until the
  // operation has the last message's change. NATS delivers one connection's messages in order.
  private void publishUntilDelivered(
      GraphQlTransportWsTestClient socket, String operation, PlaybackSessionChanged... messages) {
    var last = messages[messages.length - 1].getPlaybackSession().getFormatAttemptCount();
    NatsTraffic.publishUntil(
        () -> {
          for (var message : messages) {
            otherProcess.publish(subjectOf(message), message.toByteArray());
          }
        },
        () -> attemptCountsOf(socket, operation).contains(last));
  }

  private static PlaybackSessionDetails attempt(UUID playbackSessionId, int formatAttemptCount) {
    return playbackSessionDetailsBuilder()
        .id(playbackSessionId)
        .formatAttemptCount(formatAttemptCount)
        .build();
  }

  private static void awaitAttemptCount(
      GraphQlTransportWsTestClient socket, String operation, int formatAttemptCount) {
    var count = 0;
    while (count != formatAttemptCount) {
      count = changeIn(socket.nextMessageFor(operation)).path("formatAttemptCount").asInt();
    }
  }

  private PlaybackSessionChanged messageOf(PlaybackSessionDetails details, PlaybackAuthority by) {
    return PlaybackSessionMessages.toMessage(
        otherInstance,
        PlaybackSessionChange.builder()
            .owner(by)
            .details(details)
            .replacementSubtitleTracks(List.of())
            .build());
  }

  private static String subjectOf(PlaybackSessionChanged message) {
    return subjectOf(UUID.fromString(message.getPlaybackSession().getId()));
  }

  private static String subjectOf(UUID playbackSessionId) {
    return "streamarr.playback." + playbackSessionId;
  }

  private static List<Integer> attemptCountsOf(
      GraphQlTransportWsTestClient socket, String operation) {
    return socket.receivedMessages().stream()
        .filter(message -> operation.equals(message.path("id").asString()))
        .map(message -> changeIn(message).path("formatAttemptCount").asInt())
        .toList();
  }

  private static List<String> streamSessionIdsOf(
      GraphQlTransportWsTestClient socket, String operation) {
    return socket.receivedMessages().stream()
        .filter(message -> operation.equals(message.path("id").asString()))
        .map(message -> changeIn(message).at("/currentFormatAttempt/streamSession/id").asString())
        .toList();
  }

  private static JsonNode changeIn(JsonNode message) {
    var payload = message.path("payload");
    assertThat(payload.path("errors").isMissingNode()).as("errors in %s", payload).isTrue();
    return payload.path("data").path(CHANGED);
  }

  private void flush() throws InterruptedException {
    try {
      otherProcess.flush(BOUND);
    } catch (TimeoutException e) {
      throw new AssertionError("NATS did not confirm the subscription within " + BOUND, e);
    }
  }

  // Starting a playback session can publish it while its format attempt is pending.
  private static Message nextReadyMessageOf(Subscription published, String playbackId)
      throws InterruptedException {
    while (true) {
      var message = nextMessageOf(published, playbackId);
      if (parse(message.getData()).getPlaybackSession().hasReady()) {
        return message;
      }
    }
  }

  // The subscription may also carry the changes of other playback sessions.
  private static Message nextMessageOf(Subscription published, String playbackId)
      throws InterruptedException {
    var deadline = System.nanoTime() + BOUND.toNanos();
    while (true) {
      var remaining = Duration.ofNanos(deadline - System.nanoTime());
      var message = remaining.isPositive() ? published.nextMessage(remaining) : null;
      assertThat(message).as("a change of %s within %s", playbackId, BOUND).isNotNull();
      if (parse(message.getData()).getPlaybackSession().getId().equals(playbackId)) {
        return message;
      }
    }
  }

  private static PlaybackSessionChanged parse(byte[] data) {
    try {
      return PlaybackSessionChanged.parseFrom(data);
    } catch (InvalidProtocolBufferException e) {
      throw new AssertionError("A message on the subject is not a playback session change", e);
    }
  }

  private String startPlayback(UUID mediaFileId) {
    var playbackSessionId = UUID.randomUUID().toString();
    var created =
        http.executeForPlaybackSession(
            auth.profileBearer(viewer),
            playbackSessionId,
            """
            mutation {
              createPlaybackSession(
                input: {playbackSessionId: "%s", mediaFileId: "%s", networkRoute: INTERNET, capabilities: %s}
              ) {
                playbackSession { id }
              }
            }
            """
                .formatted(playbackSessionId, mediaFileId, PlaybackSubscriptionIT.CAPABILITIES));
    assertThat(created.path("errors").isMissingNode()).as("errors in %s", created).isTrue();
    var playbackId = created.at("/data/createPlaybackSession/playbackSession/id").asString();
    openPlaybacks.add(playbackId);
    return playbackId;
  }

  private JsonNode destroyPlayback(String playbackId) {
    return http.executeForPlaybackSession(
        auth.profileBearer(viewer),
        playbackId,
        """
        mutation {
          destroyPlaybackSession(input: {playbackSessionId: "%s"}) { playbackSessionId }
        }
        """
            .formatted(playbackId));
  }

  private void failTheStreamSessionOf(UUID playbackSessionId) {
    var playing =
        playbackSessions.held(playbackSessionId).orElseThrow().snapshot().currentFormatAttempt();
    events.publishEvent(
        TerminalTranscodeFailureEvent.builder()
            .registration(playing.registration())
            .jobAttemptId(UUID.randomUUID())
            .variantLabel("default")
            .failure(TranscodeFailure.INVALID_SPECIFICATION)
            .build());
  }

  // The stream sessions of this test start no job attempt, and only one with a job attempt can be
  // suspended.
  private void suspendTheStreamSessionOf(UUID playbackSessionId) {
    var registration =
        playbackSessions
            .held(playbackSessionId)
            .orElseThrow()
            .snapshot()
            .currentFormatAttempt()
            .registration();
    streamSessions
        .find(registration)
        .orElseThrow()
        .setHandle(mintHandle(1L, TranscodeStatus.ACTIVE));
    assertThat(producerLifecycle.suspendIfLastAccessedBefore(registration, Instant.MAX)).isTrue();
  }

  private String queriedStreamUrl(String playbackId) {
    var queried =
        http.executeForPlaybackSession(
            auth.profileBearer(viewer),
            playbackId,
            """
            query { playbackSession(id: "%s") { %s } }
            """
                .formatted(playbackId, STATE));
    assertThat(queried.path("errors").isMissingNode()).as("errors in %s", queried).isTrue();
    return queried
        .at("/data/playbackSession/currentFormatAttempt/streamSession/streamUrl")
        .asString();
  }

  private UUID savedMovieFile() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var movie =
        movies.saveAndFlush(
            Movie.builder()
                .title("Held Here")
                .titleSort("Held Here")
                .library(library)
                .files(
                    Set.of(
                        MediaFile.builder()
                            .libraryId(library.getId())
                            .filename(UUID.randomUUID() + ".mkv")
                            .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv")
                            .status(MediaFileStatus.MATCHED)
                            .build()))
                .build());
    return movie.getFiles().iterator().next().getId();
  }
}
