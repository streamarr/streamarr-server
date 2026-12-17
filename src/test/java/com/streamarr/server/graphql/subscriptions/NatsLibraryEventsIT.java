package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.graphql.subscriptions.LibrarySubscriptionsInstance.awaitReceivingFrom;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.graphql.dto.RemovedLibrary;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.services.events.library.LibraryRemovedEvent;
import com.streamarr.server.services.library.LibraryAdministrationService;
import com.streamarr.server.services.library.LibraryQueryService;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.support.AuthTestSupport;
import io.nats.client.Connection;
import java.util.ArrayList;
import java.util.List;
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

@Tag("IntegrationTest")
@DisplayName("NATS Library Events Integration Tests")
// The context stays connected to the shared NATS server, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class NatsLibraryEventsIT extends AbstractIntegrationTest {

  @Autowired private AuthTestSupport auth;
  @Autowired private LibraryRepository libraries;
  @Autowired private LibraryAdministrationService administration;
  @Autowired private LibraryQueryService libraryQueries;
  @Autowired private LibraryBroadcasters broadcasters;
  @Autowired private LibraryContentsBroadcasters contentsBroadcasters;
  private final List<AuthTestSupport.TestIdentity> identities = new ArrayList<>();
  private LibrarySubscriptionsInstance otherInstance;
  private Connection otherProcess;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> NatsServerContainer.shared().url());
  }

  @BeforeEach
  void connectAnotherServerInstance() {
    var nats = NatsServerContainer.shared();
    otherInstance = new LibrarySubscriptionsInstance(nats.url(), libraryQueries);
    otherProcess = nats.connect();
    awaitReceivingFrom(otherProcess, contentsBroadcasters);
    awaitReceivingFrom(otherProcess, otherInstance.getContentsBroadcasters());
  }

  @AfterEach
  void releaseResources() throws InterruptedException {
    otherInstance.close();
    otherProcess.close();
    identities.forEach(auth::deleteIdentity);
  }

  @Test
  @DisplayName(
      "Should deliver the removal to another server instance when a ServerAdmin removes a library")
  void shouldDeliverTheRemovalToAnotherServerInstanceWhenAServerAdminRemovesALibrary() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var otherRemovals = recording(otherInstance.getBroadcasters().getRemovedLibraries());

    removeLibrary(library.getId());

    assertThat(otherRemovals.take()).isEqualTo(new RemovedLibrary(library.getId()));
  }

  @Test
  @DisplayName(
      "Should deliver its own removal to local subscribers once when NATS delivers the removal"
          + " back")
  void shouldDeliverItsOwnRemovalToLocalSubscribersOnceWhenNatsDeliversTheRemovalBack() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var localRemovals = recording(broadcasters.getRemovedLibraries());
    var otherRemovals = recording(otherInstance.getBroadcasters().getRemovedLibraries());
    removeLibrary(library.getId());
    // NATS sends this instance its own removal before the other instance's later one.
    assertThat(otherRemovals.take()).isEqualTo(new RemovedLibrary(library.getId()));
    var laterLibraryId = UUID.randomUUID();

    otherInstance
        .getBridge()
        .onLibraryRemoved(new LibraryRemovedEvent(laterLibraryId, "file:///later", Set.of()));

    assertThat(localRemovals.take()).isEqualTo(new RemovedLibrary(library.getId()));
    assertThat(localRemovals.take()).isEqualTo(new RemovedLibrary(laterLibraryId));
  }

  private void removeLibrary(UUID libraryId) {
    var administrator = auth.createAdminIdentity();
    identities.add(administrator);
    assertThat(administration.removeLibrary(auth.identityOf(administrator), libraryId))
        .isInstanceOf(Outcome.Accepted.class);
  }

  private static <T> RecordingSubscriber<T> recording(SubscriptionBroadcaster<T> broadcaster) {
    var subscriber = new RecordingSubscriber<T>(Long.MAX_VALUE);
    broadcaster.register().subscribe(subscriber);
    return subscriber;
  }
}
