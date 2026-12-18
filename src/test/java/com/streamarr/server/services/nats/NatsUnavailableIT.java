package com.streamarr.server.services.nats;

import static com.streamarr.server.support.AuthTestSupport.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.ProxiedNatsServer;
import com.streamarr.server.graphql.dto.RemovedLibrary;
import com.streamarr.server.graphql.subscriptions.LibraryBroadcasters;
import com.streamarr.server.graphql.subscriptions.RecordingSubscriber;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.support.AuthTestSupport;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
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

  private static final ProxiedNatsServer NATS = ProxiedNatsServer.start();

  @Autowired private MockMvc mockMvc;
  @Autowired private NatsMessaging nats;
  @Autowired private AuthTestSupport auth;
  @Autowired private LibraryRepository libraries;
  @Autowired private LibraryBroadcasters broadcasters;
  private final List<AuthTestSupport.TestIdentity> identities = new ArrayList<>();

  @DynamicPropertySource
  static void pointAtAnUnavailableNats(DynamicPropertyRegistry registry) {
    NATS.cut();
    registry.add("nats.url", NATS::url);
  }

  @AfterAll
  static void stopNats() {
    NATS.close();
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
  @DisplayName(
      "Should remove the library and deliver the removal to local subscribers when a ServerAdmin"
          + " removes a library while NATS is unavailable")
  void shouldRemoveTheLibraryAndDeliverTheRemovalLocallyWhenNatsIsUnavailable() throws Exception {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var removals = new RecordingSubscriber<RemovedLibrary>(Long.MAX_VALUE);
    broadcasters.getRemovedLibraries().register().subscribe(removals);
    var administrator = auth.createAdminIdentity();
    identities.add(administrator);

    mockMvc
        .perform(
            post("/graphql")
                .contentType(MediaType.APPLICATION_JSON)
                .content(removeLibrary(library.getId()))
                .with(bearer(auth.profileBearer(administrator))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist())
        .andExpect(
            jsonPath("$.data.removeLibrary.removedLibraryId").value(library.getId().toString()));

    assertThat(libraries.existsById(library.getId())).isFalse();
    assertThat(removals.take()).isEqualTo(new RemovedLibrary(library.getId()));
  }

  private static String removeLibrary(UUID libraryId) {
    return """
        {"query": "mutation { removeLibrary(input: {libraryId: \\"%s\\"}) { removedLibraryId } }"}
        """
        .formatted(libraryId);
  }
}
