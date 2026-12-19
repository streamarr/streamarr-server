package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.identity.v1.Passport;
import com.streamarr.profile.v1.ProfileEvent;
import com.streamarr.profile.v1.WatchStateChanged;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.fixtures.ProxiedNatsServer;
import com.streamarr.server.graphql.dto.WatchStateChange;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.streaming.PlaybackSessionActivity;
import com.streamarr.server.services.streaming.PlaybackSessionService;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import reactor.core.publisher.Flux;

@Tag("IntegrationTest")
@DisplayName("NATS Reconnect Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ActiveStreamSubscriptionIT.RegisteringStreams.class)
// The context stays connected to this class's own NATS server, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class NatsReconnectIT extends AbstractIntegrationTest {

  private static final ProxiedNatsServer NATS = ProxiedNatsServer.start();
  private static final Duration RECONNECT_BOUND = Duration.ofSeconds(30);
  private static final String PROFILE_EVENTS = "streamarr.profile.events";
  private static final String LIBRARY_ADDED = "libraryAdded";
  private static final String PLAYBACK_CHANGED = "playbackSessionChanged";

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport auth;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private NatsMessaging nats;
  @Autowired private LibraryBroadcasters libraries;
  @Autowired private LibraryContentsBroadcasters libraryContents;
  @Autowired private ActiveStreamBroadcaster activeStreams;

  @Autowired
  private KeyedSubscriptionBroadcaster<UUID, WatchStateChange> watchStateChangeBroadcaster;

  @Autowired private PlaybackSessionChanges playbackChanges;
  @Autowired private PlaybackSessionService playbackSessions;
  @Autowired private StreamingService streams;
  @Autowired private LibraryRepository libraryRows;
  @Autowired private MediaFileRepository mediaFiles;
  @Autowired private ApplicationEventPublisher events;

  @Autowired
  private KeyedSubscriptionBroadcaster<UUID, PlaybackSubtitleExtractionFinishedEvent>
      playbackSubtitleExtractionFinishedBroadcaster;

  private final List<RecordingSubscriber<?>> operations = new ArrayList<>();
  private final List<GraphQlTransportWsTestClient> sockets = new ArrayList<>();
  private final List<AuthTestSupport.TestIdentity> identities = new ArrayList<>();
  private final List<UUID> mediaFileIds = new ArrayList<>();
  private final List<UUID> libraryIds = new ArrayList<>();

  @DynamicPropertySource
  static void connectThroughTheProxy(DynamicPropertyRegistry registry) {
    registry.add("nats.url", NATS::url);
  }

  @AfterAll
  static void stopNats() {
    NATS.close();
  }

  // Another instance's change reaches this instance only once its connection to NATS is open.
  @BeforeEach
  void awaitTheConnectionToNats() throws InterruptedException {
    var profileId = UUID.randomUUID();
    var probe = operation(watchStateChangeBroadcaster.register(profileId));
    try (var otherProcess = NATS.connect()) {
      NatsTraffic.publishUntil(
          otherProcess,
          PROFILE_EVENTS,
          watchStateChangedFor(profileId).toByteArray(),
          probe::hasValues);
    }
  }

  @AfterEach
  void releaseOperations() {
    sockets.forEach(GraphQlTransportWsTestClient::close);
    operations.forEach(RecordingSubscriber::dispose);
    new ActiveSubscriptions(meterRegistry).awaitNoneActive();
    playbackSessions.closeMediaFiles(Set.copyOf(mediaFileIds));
    mediaFileIds.forEach(mediaFiles::deleteById);
    libraryIds.forEach(libraryRows::deleteById);
    identities.forEach(auth::deleteIdentity);
  }

  @Test
  @DisplayName(
      "Should end each subscription that NATS feeds with SUBSCRIPTION_OVERFLOW when the server"
          + " instance reconnects to NATS")
  void shouldEndEachSubscriptionThatNatsFeedsWithSubscriptionOverflowWhenTheInstanceReconnects()
      throws InterruptedException {
    var viewer = auth.createIdentity();
    identities.add(viewer);
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, auth.profileBearer(viewer));
    sockets.add(socket);
    socket.subscribe(LIBRARY_ADDED, "subscription { libraryAdded { id } }");
    new ActiveSubscriptions(meterRegistry).awaitCount(LIBRARY_ADDED, 1);
    var natsFed =
        Map.ofEntries(
            entry("libraryStatusChanged", operation(libraries.getStatusChanges().register())),
            entry("libraryAdded", operation(libraries.getAdditions().register())),
            entry("libraryRemoved", operation(libraries.getRemovedLibraries().register())),
            entry("libraryItemAdded", operation(libraryContents.getAdditions().register(key()))),
            entry("libraryItemUpdated", operation(libraryContents.getUpdates().register(key()))),
            entry("libraryItemRemoved", operation(libraryContents.getRemovals().register(key()))),
            entry(
                "libraryItemCountChanged",
                operation(libraryContents.getItemCountChanges().register(key()))),
            entry("watchStateChanged", operation(watchStateChangeBroadcaster.register(key()))),
            entry(
                "playbackSubtitleExtractionFinished",
                operation(playbackSubtitleExtractionFinishedBroadcaster.register(key()))),
            entry("activeStreamsChanged", operation(activeStreams.getChanges().register())),
            entry(
                "playbackSessionChanged",
                operation(
                    playbackChanges.owned(key(), defaultPlaybackAuthorityBuilder().build()))));
    var reconnected = reconnection();

    NATS.restartServer();

    awaitReconnection(reconnected);
    var ended = socket.nextMessageFor(LIBRARY_ADDED);
    assertThat(ended.path("type").asString()).isEqualTo("error");
    assertThat(ended.at("/payload/0/extensions/code").asString())
        .isEqualTo("SUBSCRIPTION_OVERFLOW");
    natsFed.forEach((field, operation) ->
        assertThat(operation.awaitError())
            .as(field)
            .isInstanceOf(SubscriptionOverflowException.class));
  }

  @Test
  @DisplayName(
      "Should deliver a change of a playback session that this server instance holds to its owner"
          + " when NATS is unavailable")
  void shouldDeliverAChangeHereToItsOwnerWhenNatsIsUnavailable() throws InterruptedException {
    var viewer = auth.createIdentity();
    identities.add(viewer);
    var start = startPlaybackBuilder().identity(auth.profileIdentityOf(viewer)).build();
    var playback = acceptedPlayback(playbackSessions.start(start));
    var playbackSessionId = playback.playbackSessionId();
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, auth.profileBearer(viewer));
    sockets.add(socket);
    socket.subscribe(
        PLAYBACK_CHANGED,
        """
        subscription { playbackSessionChanged(playbackSessionId: "%s") { id } }
        """
            .formatted(playbackSessionId));
    new ActiveSubscriptions(meterRegistry).awaitCount(PLAYBACK_CHANGED, 1);
    var reconnected = reconnection();
    NATS.cut();
    try {
      events.publishEvent(new PlaybackSessionChangedEvent(playbackSessionId));

      var delivered = socket.nextMessageFor(PLAYBACK_CHANGED);
      assertThat(delivered.at("/payload/data/playbackSessionChanged/id").asString())
          .isEqualTo(playbackSessionId.toString());
    } finally {
      NATS.restore();
      playbackSessions.close(playbackRequest(playback, start));
      awaitReconnection(reconnected);
    }
  }

  @Test
  @DisplayName(
      "Should end only playback of media removed while NATS was unavailable when this server"
          + " instance reconnects")
  void shouldEndOnlyPlaybackOfMediaRemovedWhileNatsWasUnavailableWhenTheInstanceReconnects()
      throws InterruptedException {
    var viewer = auth.createIdentity();
    identities.add(viewer);
    var removedLibrary = libraryRows.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var keptLibrary = libraryRows.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    libraryIds.add(keptLibrary.getId());
    var removed = startedPlayback(viewer, storedMediaFile(removedLibrary));
    var kept = startedPlayback(viewer, storedMediaFile(keptLibrary));
    mediaFileIds.add(kept.mediaFileId());
    var reconnected = reconnection();
    NATS.cut();

    // Another server instance removes the library now, and its LibraryRemoved message cannot
    // reach this instance, because plain NATS keeps no message for a disconnected subscriber.
    mediaFiles.deleteById(removed.mediaFileId());
    libraryRows.deleteById(removedLibrary.getId());
    NATS.restore();

    awaitReconnection(reconnected);
    assertThat(playbackSessions.activity())
        .extracting(PlaybackSessionActivity::playbackSessionId)
        .as("this server instance's open playback sessions after the reconnect")
        .contains(kept.playbackSessionId())
        .doesNotContain(removed.playbackSessionId());
    assertThat(streams.getAllSessions())
        .extracting(StreamSession::getSessionId)
        .as("this server instance's stream sessions after the reconnect")
        .contains(kept.streamSessionId())
        .doesNotContain(removed.streamSessionId());
  }

  private <T> RecordingSubscriber<T> operation(Flux<T> registration) {
    var operation = new RecordingSubscriber<T>(Long.MAX_VALUE);
    operations.add(operation);
    registration.subscribe(operation);
    return operation;
  }

  // The client runs reconnect actions in registration order, so this one runs after the
  // application's own.
  private CountDownLatch reconnection() {
    var reconnected = new CountDownLatch(1);
    nats.whenReconnected(reconnected::countDown);
    return reconnected;
  }

  private static void awaitReconnection(CountDownLatch reconnected) throws InterruptedException {
    assertThat(reconnected.await(RECONNECT_BOUND.toMillis(), TimeUnit.MILLISECONDS))
        .as("a reconnection to NATS within %s", RECONNECT_BOUND)
        .isTrue();
  }

  private MediaFile storedMediaFile(Library library) {
    return mediaFiles.saveAndFlush(
        MediaFile.builder()
            .libraryId(library.getId())
            .status(MediaFileStatus.MATCHED)
            .filename(UUID.randomUUID() + ".mkv")
            .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv")
            .build());
  }

  private StartedPlayback startedPlayback(AuthTestSupport.TestIdentity viewer, MediaFile file) {
    var started =
        acceptedPlayback(
            playbackSessions.start(
                startPlaybackBuilder()
                    .identity(auth.profileIdentityOf(viewer))
                    .mediaFileId(file.getId())
                    .build()));
    return new StartedPlayback(
        started.playbackSessionId(),
        started.currentFormatAttempt().streamSessionId(),
        file.getId());
  }

  private record StartedPlayback(UUID playbackSessionId, UUID streamSessionId, UUID mediaFileId) {}

  private static UUID key() {
    return UUID.randomUUID();
  }

  private static ProfileEvent watchStateChangedFor(UUID profileId) {
    var passport =
        Passport.newBuilder()
            .setAccountId(UUID.randomUUID().toString())
            .setProfileId(profileId.toString());
    return ProfileEvent.newBuilder()
        .setServerInstanceId(UUID.randomUUID().toString())
        .setWatchStateChanged(
            WatchStateChanged.newBuilder()
                .setPassport(passport)
                .addItemIds(UUID.randomUUID().toString()))
        .build();
  }
}
