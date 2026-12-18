package com.streamarr.server.graphql.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.UnknownFieldSet;
import com.streamarr.identity.v1.Passport;
import com.streamarr.profile.v1.ProfileEvent;
import com.streamarr.profile.v1.WatchStateChanged;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.graphql.dto.WatchStateChange;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.events.library.LibraryItemAudience;
import com.streamarr.server.services.events.library.LibraryItemUpdatedEvent;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.watchprogress.WatchStatusService;
import com.streamarr.server.support.AuthTestSupport;
import io.nats.client.Connection;
import io.nats.client.Subscription;
import java.time.Duration;
import java.util.Collection;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import reactor.core.publisher.Flux;

@Tag("IntegrationTest")
@DisplayName("Profile Event Bridge Integration Tests")
// The context stays connected to the shared NATS server, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ProfileEventBridgeIT extends AbstractIntegrationTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final Duration CONNECT_BOUND = Duration.ofSeconds(30);
  private static final String PROFILE_EVENTS = "streamarr.profile.events";

  @Autowired private AuthTestSupport auth;
  @Autowired private LibraryRepository libraries;
  @Autowired private MovieRepository movies;
  @Autowired private WatchStatusService watchStatus;
  @Autowired private ServerInstance serverInstance;
  @Autowired private KeyedSubscriptionBroadcaster<UUID, WatchStateChange> watchStateChanges;
  @Autowired private LibraryContentsBroadcasters contentsBroadcasters;
  private AuthTestSupport.TestIdentity identity;
  private Library library;
  private Connection otherProcess;
  private Subscription published;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> NatsServerContainer.shared().url());
  }

  @BeforeEach
  void connectAnotherProcess() {
    identity = auth.createIdentity();
    library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    otherProcess = NatsServerContainer.shared().connect();
    published = otherProcess.subscribe(PROFILE_EVENTS);
    awaitReceiving();
  }

  @AfterEach
  void releaseResources() throws InterruptedException {
    otherProcess.close();
    auth.deleteIdentity(identity);
  }

  @Test
  @DisplayName(
      "Should publish the Passport and the items when a Profile's watch state changes on this"
          + " instance")
  void shouldPublishThePassportAndTheItemsWhenAProfilesWatchStateChangesOnThisInstance()
      throws InterruptedException {
    var movie = createMovieWithFile();

    watchStatus.markWatched(auth.profileIdentityOf(identity), movie.getId());

    assertThat(nextPublishedByThisInstance())
        .isEqualTo(watchStateChanged(serverInstance.id(), Set.of(movie.getId())));
  }

  @Test
  @DisplayName(
      "Should deliver the change to the Profile's subscribers when the Profile's watch state"
          + " changes on another instance")
  void shouldDeliverTheChangeToTheProfilesSubscribersWhenItsWatchStateChangesOnAnotherInstance() {
    var movie = createMovieWithFile();
    var profileId = identity.profile().getId();
    var changes = recording(watchStateChanges.register(profileId));
    var updates = recording(contentsBroadcasters.getUpdates().register(library.getId()));

    publishFrom(UUID.randomUUID(), watchStateChanged(Set.of(movie.getId())));

    assertThat(changes.take()).isEqualTo(new WatchStateChange(Set.of(movie.getId())));
    assertThat(updates.take())
        .isEqualTo(
            LibraryItemUpdatedEvent.builder()
                .libraryId(library.getId())
                .itemId(movie.getId())
                .kind(MediaType.MOVIE)
                .audience(LibraryItemAudience.profile(profileId))
                .build());
  }

  @Test
  @DisplayName("Should skip the change when its message is this instance's own")
  void shouldSkipTheChangeWhenItsMessageIsThisInstancesOwn() {
    var ownItemId = UUID.randomUUID();
    var laterItemId = UUID.randomUUID();
    var changes = recording(watchStateChanges.register(identity.profile().getId()));

    publishFrom(serverInstance.id(), watchStateChanged(Set.of(ownItemId)));
    publishFrom(UUID.randomUUID(), watchStateChanged(Set.of(laterItemId)));

    assertThat(changes.take()).isEqualTo(new WatchStateChange(Set.of(laterItemId)));
  }

  @Test
  @DisplayName(
      "Should skip the event and keep receiving when another instance publishes a kind of event"
          + " this instance does not know")
  void shouldSkipTheEventAndKeepReceivingWhenAnotherInstancePublishesAnUnknownKindOfEvent() {
    var itemId = UUID.randomUUID();
    var changes = recording(watchStateChanges.register(identity.profile().getId()));
    var newerKind =
        UnknownFieldSet.newBuilder()
            .addField(
                99,
                UnknownFieldSet.Field.newBuilder()
                    .addLengthDelimited(ByteString.copyFromUtf8(itemId.toString()))
                    .build())
            .build();

    otherProcess.publish(
        PROFILE_EVENTS,
        ProfileEvent.newBuilder()
            .setServerInstanceId(UUID.randomUUID().toString())
            .setUnknownFields(newerKind)
            .build()
            .toByteArray());
    publishFrom(UUID.randomUUID(), watchStateChanged(Set.of(itemId)));

    assertThat(changes.take()).isEqualTo(new WatchStateChange(Set.of(itemId)));
  }

  // The client connects and subscribes on threads of its own, so the test publishes until a change
  // arrives.
  private void awaitReceiving() {
    var probedProfileId = UUID.randomUUID();
    var probed = recording(watchStateChanges.register(probedProfileId));
    var probe =
        ProfileEvent.newBuilder()
            .setServerInstanceId(UUID.randomUUID().toString())
            .setWatchStateChanged(
                WatchStateChanged.newBuilder()
                    .setPassport(
                        Passport.newBuilder()
                            .setAccountId(UUID.randomUUID().toString())
                            .setProfileId(probedProfileId.toString())))
            .build()
            .toByteArray();
    await()
        .atMost(CONNECT_BOUND)
        .until(
            () -> {
              otherProcess.publish(PROFILE_EVENTS, probe);
              return probed.hasValues();
            });
    probed.dispose();
  }

  private void publishFrom(UUID serverInstanceId, WatchStateChanged.Builder changed) {
    otherProcess.publish(
        PROFILE_EVENTS,
        ProfileEvent.newBuilder()
            .setServerInstanceId(serverInstanceId.toString())
            .setWatchStateChanged(changed)
            .build()
            .toByteArray());
  }

  private ProfileEvent nextPublishedByThisInstance() throws InterruptedException {
    for (var message = published.nextMessage(BOUND);
        message != null;
        message = published.nextMessage(BOUND)) {
      var event = parse(message.getData());
      if (serverInstance.isSelf(event.getServerInstanceId())) {
        return event;
      }
    }

    throw new AssertionError("This instance published no profile event within " + BOUND);
  }

  private static ProfileEvent parse(byte[] data) {
    try {
      return ProfileEvent.parseFrom(data);
    } catch (InvalidProtocolBufferException e) {
      throw new AssertionError("A profile event that does not parse", e);
    }
  }

  private ProfileEvent watchStateChanged(UUID serverInstanceId, Collection<UUID> itemIds) {
    return ProfileEvent.newBuilder()
        .setServerInstanceId(serverInstanceId.toString())
        .setWatchStateChanged(watchStateChanged(itemIds))
        .build();
  }

  private WatchStateChanged.Builder watchStateChanged(Collection<UUID> itemIds) {
    return WatchStateChanged.newBuilder()
        .setPassport(
            Passport.newBuilder()
                .setAccountId(identity.account().getId().toString())
                .setProfileId(identity.profile().getId().toString()))
        .addAllItemIds(itemIds.stream().map(UUID::toString).toList());
  }

  private Movie createMovieWithFile() {
    var file =
        MediaFile.builder()
            .libraryId(library.getId())
            .status(MediaFileStatus.MATCHED)
            .filename("movie-" + UUID.randomUUID() + ".mkv")
            .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv")
            .build();

    return movies.saveAndFlush(
        Movie.builder()
            .title("Movie " + UUID.randomUUID())
            .files(Set.of(file))
            .library(library)
            .build());
  }

  private static <T> RecordingSubscriber<T> recording(Flux<T> registration) {
    var subscriber = new RecordingSubscriber<T>(Long.MAX_VALUE);
    registration.subscribe(subscriber);
    return subscriber;
  }
}
