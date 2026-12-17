package com.streamarr.server.services.nats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.graphql.dto.RemovedLibrary;
import com.streamarr.server.graphql.subscriptions.LibraryBroadcasters;
import com.streamarr.server.graphql.subscriptions.RecordingSubscriber;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.services.library.LibraryAdministrationService;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.support.AuthTestSupport;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@Tag("IntegrationTest")
@DisplayName("NATS Outage Integration Tests")
@TestPropertySource(properties = "spring.main.cloud-platform=kubernetes")
// The context keeps trying to reach NATS, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class NatsUnavailableIT extends AbstractIntegrationTest {

  private static final int UNUSED_PORT = unusedPort();

  @Autowired private MockMvc mockMvc;
  @Autowired private NatsMessaging nats;
  @Autowired private AuthTestSupport auth;
  @Autowired private LibraryRepository libraries;
  @Autowired private LibraryAdministrationService administration;
  @Autowired private LibraryBroadcasters broadcasters;
  private final List<AuthTestSupport.TestIdentity> identities = new ArrayList<>();

  @DynamicPropertySource
  static void pointAtAnUnavailableNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> "nats://127.0.0.1:" + UNUSED_PORT);
  }

  @AfterEach
  void deleteIdentities() {
    identities.forEach(auth::deleteIdentity);
  }

  @Test
  @DisplayName("Should report the server ready when NATS is unavailable")
  void shouldReportTheServerReadyWhenNatsIsUnavailable() throws Exception {
    assertThat(nats.isRunning()).as("NATS messaging started").isTrue();

    mockMvc
        .perform(get("/actuator/health/readiness"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UP"));
  }

  @Test
  @DisplayName("Should deliver a removal to local subscribers when NATS is unavailable")
  void shouldDeliverARemovalToLocalSubscribersWhenNatsIsUnavailable() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var removals = new RecordingSubscriber<RemovedLibrary>(Long.MAX_VALUE);
    broadcasters.getRemovedLibraries().register().subscribe(removals);
    var administrator = auth.createAdminIdentity();
    identities.add(administrator);

    var outcome = administration.removeLibrary(auth.identityOf(administrator), library.getId());

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(removals.take()).isEqualTo(new RemovedLibrary(library.getId()));
  }

  private static int unusedPort() {
    try (var socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
