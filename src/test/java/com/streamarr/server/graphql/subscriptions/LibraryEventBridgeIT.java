package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.library.v1.MediaType.MEDIA_TYPE_MOVIE;
import static com.streamarr.server.graphql.subscriptions.LibrarySubscriptionsInstance.awaitReceivingFrom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.google.protobuf.UnknownFieldSet;
import com.streamarr.library.v1.LibraryAdded;
import com.streamarr.library.v1.LibraryEvent;
import com.streamarr.library.v1.LibraryItemAdded;
import com.streamarr.library.v1.LibraryItemCountChanged;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.LibraryStatus;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.fakes.FakeLibraryRepository;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.graphql.dto.RemovedLibrary;
import com.streamarr.server.services.concurrency.ResultWait;
import com.streamarr.server.services.concurrency.Sleeper;
import com.streamarr.server.services.events.library.LibraryAddedEvent;
import com.streamarr.server.services.events.library.LibraryItemAddedEvent;
import com.streamarr.server.services.events.library.LibraryItemAudience;
import com.streamarr.server.services.events.library.LibraryItemCountChangedEvent;
import com.streamarr.server.services.events.library.LibraryItemRemovedEvent;
import com.streamarr.server.services.events.library.LibraryItemUpdatedEvent;
import com.streamarr.server.services.events.library.LibraryRemovedEvent;
import com.streamarr.server.services.events.library.LibraryStatusChangedEvent;
import com.streamarr.server.services.library.LibraryQueryService;
import com.streamarr.server.support.BoundedTask;
import io.nats.client.Connection;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

@Tag("IntegrationTest")
@DisplayName("Library Event Bridge Integration Tests")
class LibraryEventBridgeIT {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final String LIBRARY_EVENTS = "streamarr.library.events";

  private final FakeLibraryRepository libraryData = new FakeLibraryRepository();
  private final LibraryQueryService libraryQueries =
      LibraryQueryService.builder().libraries(libraryData).build();
  private LibrarySubscriptionsInstance publishing;
  private LibrarySubscriptionsInstance receiving;
  private Connection otherProcess;

  @BeforeEach
  void connectServerInstances() {
    var nats = NatsServerContainer.shared();
    publishing = new LibrarySubscriptionsInstance(nats.url(), libraryQueries);
    receiving = new LibrarySubscriptionsInstance(nats.url(), libraryQueries);
    otherProcess = nats.connect();
    awaitReceivingFrom(otherProcess, publishing.getContentsBroadcasters());
    awaitReceivingFrom(otherProcess, receiving.getContentsBroadcasters());
  }

  @AfterEach
  void disconnectServerInstances() throws InterruptedException {
    publishing.close();
    receiving.close();
    otherProcess.close();
  }

  @Test
  @DisplayName("Should deliver the library to another server instance once when a library is added")
  void shouldDeliverTheLibraryToAnotherServerInstanceOnceWhenALibraryIsAdded() {
    var library = libraryData.save(LibraryFixtureCreator.buildFakeLibrary());
    var later = libraryData.save(LibraryFixtureCreator.buildFakeLibrary());
    var additions = recording(receiving.getBroadcasters().getAdditions().register());

    publishing.getBridge().onLibraryAdded(new LibraryAddedEvent(library.getId()));
    publishing.getBridge().onLibraryAdded(new LibraryAddedEvent(later.getId()));

    assertThat(additions.take().getId()).isEqualTo(library.getId());
    assertThat(additions.take().getId()).isEqualTo(later.getId());
  }

  @Test
  @DisplayName(
      "Should deliver the removal and complete the library's contents on another server instance"
          + " when a library is removed")
  void shouldDeliverTheRemovalAndCompleteTheLibrarysContentsWhenALibraryIsRemoved() {
    var libraryId = UUID.randomUUID();
    var removals = recording(receiving.getBroadcasters().getRemovedLibraries().register());
    var itemAdditions =
        receiving.getContentsBroadcasters().getAdditions().register(libraryId).then().toFuture();

    publishing.getBridge().onLibraryRemoved(new LibraryRemovedEvent(libraryId, Set.of()));

    assertThat(removals.take()).isEqualTo(new RemovedLibrary(libraryId));
    assertThat(itemAdditions).succeedsWithin(BOUND);
  }

  @Test
  @DisplayName(
      "Should deliver the library's current status to another server instance when its status"
          + " changes")
  void shouldDeliverTheLibrarysCurrentStatusToAnotherServerInstanceWhenItsStatusChanges() {
    var library = libraryData.save(LibraryFixtureCreator.buildFakeLibrary());
    library.setStatus(LibraryStatus.SCANNING);
    var statuses = recording(receiving.getBroadcasters().getStatusChanges().register());

    publishing.getBridge().onLibraryStatusChanged(new LibraryStatusChangedEvent(library.getId()));

    assertThat(statuses.take())
        .extracting(Library::getId, Library::getStatus)
        .containsExactly(library.getId(), LibraryStatus.SCANNING);
  }

  @Test
  @DisplayName(
      "Should end a scan's wait for probes on another server instance when a stop is stored for"
          + " its library")
  void shouldEndAScansWaitForProbesOnAnotherServerInstanceWhenAStopIsStoredForItsLibrary()
      throws Exception {
    var library = libraryData.save(LibraryFixtureCreator.buildFakeLibrary());
    var stopStored = new AtomicBoolean();
    var probeWait =
        ResultWait.<UUID>builder()
            .events(receiving.getAttemptEnds().forScans())
            .clock(Clock.systemUTC())
            .sleeper(Sleeper.parking())
            .checkInterval(Duration.ofHours(1))
            .pending(Set.of(UUID.randomUUID()))
            .readAll(UnaryOperator.identity())
            .readNamed(UnaryOperator.identity())
            .ended(stopStored::get)
            .build();

    try (var scan = BoundedTask.start(probeWait::await)) {
      await().atMost(BOUND).until(scan::isWaiting);
      stopStored.set(true);
      publishing.getBridge().onLibraryStatusChanged(new LibraryStatusChangedEvent(library.getId()));

      assertThat(scan.await(Duration.ofSeconds(2))).hasSize(1);
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = MediaType.class,
      names = {"MOVIE", "OTHER"})
  @DisplayName("Should deliver the item to another server instance when a library item is added")
  void shouldDeliverTheItemToAnotherServerInstanceWhenALibraryItemIsAdded(MediaType kind) {
    var added =
        LibraryItemAddedEvent.builder()
            .libraryId(UUID.randomUUID())
            .itemId(UUID.randomUUID())
            .kind(kind)
            .build();
    var additions =
        recording(receiving.getContentsBroadcasters().getAdditions().register(added.libraryId()));

    publishing.getBridge().onLibraryItemChanged(added);

    assertThat(additions.take()).isEqualTo(added);
  }

  @Test
  @DisplayName(
      "Should deliver the item to every Profile on another server instance when a library item is"
          + " updated")
  void shouldDeliverTheItemToEveryProfileOnAnotherServerInstanceWhenALibraryItemIsUpdated() {
    var updated = everyProfileUpdate(UUID.randomUUID());
    var updates =
        recording(receiving.getContentsBroadcasters().getUpdates().register(updated.libraryId()));

    publishing.getBridge().onLibraryItemChanged(updated);

    assertThat(updates.take()).isEqualTo(updated);
  }

  @Test
  @DisplayName(
      "Should deliver the item's identity to another server instance when a library item is"
          + " removed")
  void shouldDeliverTheItemsIdentityToAnotherServerInstanceWhenALibraryItemIsRemoved() {
    var removed =
        LibraryItemRemovedEvent.builder()
            .libraryId(UUID.randomUUID())
            .itemId(UUID.randomUUID())
            .kind(MediaType.SERIES)
            .build();
    var removals =
        recording(receiving.getContentsBroadcasters().getRemovals().register(removed.libraryId()));

    publishing.getBridge().onLibraryItemChanged(removed);

    assertThat(removals.take()).isEqualTo(removed);
  }

  @Test
  @DisplayName(
      "Should deliver an item count notice to another server instance when a library's item"
          + " count changes")
  void shouldDeliverAnItemCountNoticeToAnotherServerInstanceWhenALibrarysItemCountChanges() {
    var libraryId = UUID.randomUUID();
    var counts =
        recording(receiving.getContentsBroadcasters().getItemCountChanges().register(libraryId));

    publishing.getBridge().onLibraryItemCountChanged(new LibraryItemCountChangedEvent(libraryId));

    assertThat(counts.take()).isEqualTo(libraryId);
  }

  @Test
  @DisplayName(
      "Should keep a watch-state update on its server instance when the update concerns one"
          + " Profile")
  void shouldKeepAWatchStateUpdateOnItsServerInstanceWhenTheUpdateConcernsOneProfile() {
    var libraryId = UUID.randomUUID();
    var watched =
        LibraryItemUpdatedEvent.builder()
            .libraryId(libraryId)
            .itemId(UUID.randomUUID())
            .kind(MediaType.MOVIE)
            .audience(LibraryItemAudience.profile(UUID.randomUUID()))
            .build();
    var refreshed = everyProfileUpdate(libraryId);
    var updates = recording(receiving.getContentsBroadcasters().getUpdates().register(libraryId));

    publishing.getBridge().onLibraryItemChanged(watched);
    publishing.getBridge().onLibraryItemChanged(refreshed);

    assertThat(updates.take()).isEqualTo(refreshed);
  }

  @Test
  @DisplayName(
      "Should skip the event and keep receiving when another server instance publishes a kind of"
          + " event this instance does not know")
  void shouldSkipTheEventAndKeepReceivingWhenAnotherInstancePublishesAnUnknownKindOfEvent() {
    var library = libraryData.save(LibraryFixtureCreator.buildFakeLibrary());
    var libraryId = library.getId();
    var marker = UUID.randomUUID();
    var libraryAdditions = recording(receiving.getBroadcasters().getAdditions().register());
    var libraryRemovals = recording(receiving.getBroadcasters().getRemovedLibraries().register());
    var statuses = recording(receiving.getBroadcasters().getStatusChanges().register());
    var contents = receiving.getContentsBroadcasters();
    var itemAdditions = recording(contents.getAdditions().register(libraryId));
    var itemUpdates = recording(contents.getUpdates().register(libraryId));
    var itemRemovals = recording(contents.getRemovals().register(libraryId));
    var counts = recording(contents.getItemCountChanges().register(libraryId));
    var markerCounts = recording(contents.getItemCountChanges().register(marker));
    var newerKind =
        UnknownFieldSet.newBuilder()
            .addField(
                99,
                UnknownFieldSet.Field.newBuilder()
                    .addLengthDelimited(
                        LibraryAdded.newBuilder()
                            .setLibraryId(libraryId.toString())
                            .build()
                            .toByteString())
                    .build())
            .build();

    publishFromAnotherInstance(LibraryEvent.newBuilder().setUnknownFields(newerKind));
    publishFromAnotherInstance(
        LibraryEvent.newBuilder()
            .setLibraryItemCountChanged(
                LibraryItemCountChanged.newBuilder().setLibraryId(marker.toString())));

    assertThat(markerCounts.take()).isEqualTo(marker);
    assertThat(
            List.of(
                libraryAdditions,
                libraryRemovals,
                statuses,
                itemAdditions,
                itemUpdates,
                itemRemovals,
                counts))
        .noneMatch(RecordingSubscriber::hasValues);
  }

  @ParameterizedTest(name = "kind {0}")
  @ValueSource(ints = {0, 99})
  @DisplayName(
      "Should skip an item change when another server instance names a kind of item this instance"
          + " does not know")
  void shouldSkipAnItemChangeWhenAnotherServerInstanceNamesAnUnknownKindOfItem(int kind) {
    var libraryId = UUID.randomUUID();
    var additions =
        recording(receiving.getContentsBroadcasters().getAdditions().register(libraryId));
    var unknownKindItem = UUID.randomUUID();
    var movie = UUID.randomUUID();

    publishFromAnotherInstance(
        LibraryEvent.newBuilder()
            .setLibraryItemAdded(itemAdded(libraryId, unknownKindItem).setKindValue(kind)));
    publishFromAnotherInstance(
        LibraryEvent.newBuilder()
            .setLibraryItemAdded(itemAdded(libraryId, movie).setKind(MEDIA_TYPE_MOVIE)));

    assertThat(additions.take().itemId()).isEqualTo(movie);
  }

  private void publishFromAnotherInstance(LibraryEvent.Builder event) {
    otherProcess.publish(
        LIBRARY_EVENTS,
        event.setServerInstanceId(UUID.randomUUID().toString()).build().toByteArray());
  }

  private static LibraryItemAdded.Builder itemAdded(UUID libraryId, UUID itemId) {
    return LibraryItemAdded.newBuilder()
        .setLibraryId(libraryId.toString())
        .setItemId(itemId.toString());
  }

  private static LibraryItemUpdatedEvent everyProfileUpdate(UUID libraryId) {
    return LibraryItemUpdatedEvent.builder()
        .libraryId(libraryId)
        .itemId(UUID.randomUUID())
        .kind(MediaType.MOVIE)
        .audience(LibraryItemAudience.everyProfile())
        .build();
  }

  private static <T> RecordingSubscriber<T> recording(Flux<T> registration) {
    var subscriber = new RecordingSubscriber<T>(Long.MAX_VALUE);
    registration.subscribe(subscriber);
    return subscriber;
  }
}
