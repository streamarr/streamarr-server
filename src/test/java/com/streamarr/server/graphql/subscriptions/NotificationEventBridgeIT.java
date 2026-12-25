package com.streamarr.server.graphql.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.identity.v1.Passport;
import com.streamarr.notification.v1.NotificationEvent;
import com.streamarr.notification.v1.NotificationsChanged;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.domain.notification.SubjectReference;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.graphql.dto.NotificationsChange;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.events.notification.ProfileShareAnswer;
import com.streamarr.server.services.events.notification.ProfileShareAnsweredSnapshot;
import com.streamarr.server.services.events.notification.SharingNotificationKinds;
import com.streamarr.server.services.events.notification.TellNotificationEvent;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.notification.events.AccountNotificationsChangedEvent;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import com.streamarr.server.support.StoredNotificationRows;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.Disposable;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;

@Tag("IntegrationTest")
@DisplayName("Notification Event Bridge Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
// The context stays connected to the shared NATS server, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class NotificationEventBridgeIT extends AbstractIntegrationTest {

  private static final String NOTIFICATION_EVENTS = "streamarr.notification.events";
  private static final String FIELD = "notificationsChanged";
  private static final String NOTIFICATIONS = "notifications";

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport auth;
  @Autowired private DSLContext dsl;
  @Autowired private KeyedSubscriptionBroadcaster<UUID, NotificationsChange> notificationChanges;
  @Autowired private ApplicationEventPublisher events;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private TransactionTemplate transactions;
  @Autowired private ServerInstance serverInstance;
  private final List<GraphQlTransportWsTestClient> sockets = new ArrayList<>();
  private final List<Disposable> recordings = new ArrayList<>();
  private final List<AuthTestSupport.TestIdentity> identities = new ArrayList<>();
  private StoredNotificationRows rows;
  private AuthTestSupport.TestIdentity sam;
  private AuthTestSupport.TestIdentity theo;
  private KeyedSubscriptionBroadcaster<UUID, NotificationsChange> otherNotificationChanges;
  private NatsMessaging otherNats;
  private NotificationEventBridge otherInstance;
  private Connection otherProcess;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> NatsServerContainer.shared().url());
  }

  @BeforeEach
  void connectAnotherServerInstance() {
    rows = new StoredNotificationRows(dsl);
    sam = identity();
    theo = identity();
    var natsServer = NatsServerContainer.shared();
    otherNotificationChanges =
        KeyedSubscriptionBroadcaster.<UUID, NotificationsChange>builder()
            .field(FIELD)
            .meterRegistry(new SimpleMeterRegistry())
            .deliveryScheduler(Schedulers.immediate())
            .operationBuffer(64)
            .build();
    otherNats = new NatsMessaging(new NatsProperties(natsServer.url()));
    otherInstance =
        new NotificationEventBridge(
            otherNats,
            new ServerInstance(),
            new AccountNotificationsEventListener(otherNotificationChanges));
    otherNats.start();
    otherProcess = natsServer.connect();
    awaitReceiving(notificationChanges);
    awaitReceiving(otherNotificationChanges);
  }

  @AfterEach
  void releaseResources() throws InterruptedException {
    sockets.forEach(GraphQlTransportWsTestClient::close);
    recordings.forEach(Disposable::dispose);
    new ActiveSubscriptions(meterRegistry).awaitNoneActive();
    otherNats.stop();
    otherProcess.close();
    rows.deleteOf(identities.stream().map(NotificationEventBridgeIT::recipient).toList());
    identities.reversed().forEach(auth::deleteIdentity);
  }

  @Test
  @DisplayName(
      "Should deliver the stored Notification only to its recipient when another server instance"
          + " stores it")
  void shouldDeliverTheStoredNotificationOnlyToItsRecipientWhenAnotherServerInstanceStoresIt() {
    var stored = tell(sam, theo);
    var samsSocket = subscribedAs(sam);
    var theosSocket = subscribedAs(theo);

    otherInstance.onAccountNotificationsChanged(changeFor(sam, stored.get(sam)));
    otherInstance.onAccountNotificationsChanged(changeFor(theo, stored.get(theo)));

    var toSam = next(samsSocket);
    assertThat(toSam.path("unreadNotificationCount").asInt()).isEqualTo(1);
    assertThat(toSam.at("/notifications/0/node/id").asString())
        .isEqualTo(stored.get(sam).toString());
    assertThat(next(theosSocket).at("/notifications/0/node/id").asString())
        .isEqualTo(stored.get(theo).toString());
  }

  @Test
  @DisplayName(
      "Should tell another server instance each recipient's changes once when a transaction here"
          + " commits")
  void shouldTellAnotherServerInstanceEachRecipientsChangesOnceWhenATransactionHereCommits() {
    var toSam = recording(otherNotificationChanges, sam.account().getId());
    var toTheo = recording(otherNotificationChanges, theo.account().getId());

    var stored = tell(sam, theo);
    var later = tell(sam, theo);

    assertThat(toSam.take()).isEqualTo(change(stored.get(sam)));
    assertThat(toSam.take()).isEqualTo(change(later.get(sam)));
    assertThat(toTheo.take()).isEqualTo(change(stored.get(theo)));
    assertThat(toTheo.take()).isEqualTo(change(later.get(theo)));
  }

  @Test
  @DisplayName(
      "Should deliver a change on this instance to local subscribers once when NATS delivers the"
          + " change back")
  void shouldDeliverAChangeOnThisInstanceToLocalSubscribersOnceWhenNatsDeliversTheChangeBack() {
    var local = recording(notificationChanges, sam.account().getId());
    var other = recording(otherNotificationChanges, sam.account().getId());
    var here = tell(sam).get(sam);
    var there = UUID.randomUUID();
    // NATS sends this instance its own change before the other instance's later one.
    assertThat(other.take()).isEqualTo(change(here));

    otherInstance.onAccountNotificationsChanged(changeFor(sam, there));

    assertThat(local.take()).isEqualTo(change(here));
    assertThat(local.take()).isEqualTo(change(there));
  }

  @Test
  @DisplayName("Should publish only the committed change when a change before it rolls back")
  void shouldPublishOnlyTheCommittedChangeWhenAChangeBeforeItRollsBack()
      throws InterruptedException {
    var published =
        NatsTraffic.listen(otherProcess, NOTIFICATION_EVENTS, NotificationEvent.parser());

    transactions.executeWithoutResult(transaction -> {
      events.publishEvent(news(SubjectReference.profileShare(UUID.randomUUID()), theo));
      transaction.setRollbackOnly();
    });
    var committed = tell(sam).get(sam);

    assertThat(
            published.through(
                notificationEvent(serverInstance.id(), sam.account().getId(), committed)))
        .extracting(event -> event.getNotificationsChanged().getPassport().getAccountId())
        .isNotEmpty()
        .doesNotContain(theo.account().getId().toString());
  }

  @Test
  @DisplayName("Should deliver the next change when another process publishes an unknown event")
  void shouldDeliverTheNextChangeWhenAnotherProcessPublishesAnUnknownEvent() {
    var received = recording(notificationChanges, sam.account().getId());
    var known = UUID.randomUUID();
    var unknown =
        NotificationEvent.newBuilder().setServerInstanceId(UUID.randomUUID().toString()).build();

    otherProcess.publish(NOTIFICATION_EVENTS, unknown.toByteArray());
    otherProcess.publish(
        NOTIFICATION_EVENTS,
        notificationEvent(UUID.randomUUID(), sam.account().getId(), known).toByteArray());

    assertThat(received.take()).isEqualTo(change(known));
  }

  // The probe repeats until it arrives, so it names an Account of its own: a late repeat reaches no
  // recording of a test.
  private void awaitReceiving(KeyedSubscriptionBroadcaster<UUID, NotificationsChange> receiving) {
    var probedAccountId = UUID.randomUUID();
    var probed = recording(receiving, probedAccountId);
    var message =
        notificationEvent(UUID.randomUUID(), probedAccountId, UUID.randomUUID()).toByteArray();
    NatsTraffic.publishUntil(otherProcess, NOTIFICATION_EVENTS, message, probed::hasValues);
  }

  private RecordingSubscriber<NotificationsChange> recording(
      KeyedSubscriptionBroadcaster<UUID, NotificationsChange> broadcaster, UUID accountId) {
    var subscriber = new RecordingSubscriber<NotificationsChange>(Long.MAX_VALUE);
    broadcaster.register(accountId).subscribe(subscriber);
    recordings.add(subscriber);
    return subscriber;
  }

  private GraphQlTransportWsTestClient subscribedAs(AuthTestSupport.TestIdentity viewer) {
    var activeSubscriptions = new ActiveSubscriptions(meterRegistry);
    var before = activeSubscriptions.count(FIELD);
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, auth.accountBearer(viewer));
    sockets.add(socket);
    socket.subscribe(
        NOTIFICATIONS,
        "subscription { notificationsChanged { unreadNotificationCount"
            + " notifications { ... on NotificationEdge { node { id } } } } }");
    activeSubscriptions.awaitCount(FIELD, (int) before + 1);
    return socket;
  }

  private static JsonNode next(GraphQlTransportWsTestClient socket) {
    var message = socket.nextMessageFor(NOTIFICATIONS);
    assertThat(message.path("type").asString()).as("%s", message).isEqualTo("next");
    assertThat(message.path("payload").has("errors")).as("errors in %s", message).isFalse();
    return message.at("/payload/data/notificationsChanged");
  }

  /** Tells each recipient news in one transaction, and answers each one's Notification. */
  private Map<AuthTestSupport.TestIdentity, UUID> tell(AuthTestSupport.TestIdentity... recipients) {
    var subject = SubjectReference.profileShare(UUID.randomUUID());
    transactions.executeWithoutResult(_ -> events.publishEvent(news(subject, recipients)));
    var idsByRecipient =
        rows.about(subject).stream()
            .collect(
                Collectors.toMap(
                    StoredNotificationRows.Row::recipient, StoredNotificationRows.Row::id));
    return Stream.of(recipients)
        .collect(Collectors.toMap(told -> told, told -> idsByRecipient.get(recipient(told))));
  }

  private static TellNotificationEvent news(
      SubjectReference subject, AuthTestSupport.TestIdentity... recipients) {
    return TellNotificationEvent.builder()
        .kind(SharingNotificationKinds.PROFILE_SHARE_ANSWERED)
        .subject(subject)
        .recipients(
            Stream.of(recipients)
                .map(NotificationEventBridgeIT::recipient)
                .collect(Collectors.toSet()))
        .snapshot(new ProfileShareAnsweredSnapshot("Ash", ProfileShareAnswer.ACCEPTED))
        .at(Instant.now())
        .build();
  }

  private static NotificationsChange change(UUID notificationId) {
    return new NotificationsChange(List.of(notificationId));
  }

  private static AccountNotificationsChangedEvent changeFor(
      AuthTestSupport.TestIdentity recipient, UUID notificationId) {
    return new AccountNotificationsChangedEvent(
        recipient.account().getId(), List.of(notificationId));
  }

  private static NotificationEvent notificationEvent(
      UUID serverInstanceId, UUID accountId, UUID notificationId) {
    var changed =
        NotificationsChanged.newBuilder()
            .setPassport(Passport.newBuilder().setAccountId(accountId.toString()))
            .addNotificationIds(notificationId.toString());
    return NotificationEvent.newBuilder()
        .setServerInstanceId(serverInstanceId.toString())
        .setNotificationsChanged(changed)
        .build();
  }

  private static RecipientReference recipient(AuthTestSupport.TestIdentity identity) {
    return RecipientReference.account(identity.account().getId());
  }

  private AuthTestSupport.TestIdentity identity() {
    var identity = auth.createIdentity();
    identities.add(identity);
    return identity;
  }
}
