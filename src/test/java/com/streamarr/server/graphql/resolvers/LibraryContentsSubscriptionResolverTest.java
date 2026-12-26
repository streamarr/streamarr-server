package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.profileScopedBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.Library;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeLibraryRepository;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.graphql.subscriptions.LibraryContentsBroadcasters;
import com.streamarr.server.graphql.subscriptions.RecordingSubscriber;
import com.streamarr.server.graphql.subscriptions.SubscriptionOverflowException;
import com.streamarr.server.properties.SubscriptionProperties;
import com.streamarr.server.services.library.LibraryContentsService;
import com.streamarr.server.services.library.LibraryCountsService;
import graphql.execution.DataFetcherResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import reactor.core.scheduler.Schedulers;

@Tag("UnitTest")
@DisplayName("Library contents subscription resolver")
class LibraryContentsSubscriptionResolverTest {

  private static final int OPERATION_BUFFER = 2;
  private static final Map<String, String> SUBSCRIPTION_SETTINGS =
      Map.of(
          "graphql.subscriptions.operation-buffer", String.valueOf(OPERATION_BUFFER),
          "graphql.subscriptions.max-operations-per-connection", "10",
          "graphql.subscriptions.connection-send-buffer", "64KB",
          "graphql.subscriptions.delivery-fetch-timeout", "5s");

  @Test
  @DisplayName(
      "Should fail an item count subscription when it stops requesting and more changes arrive"
          + " than its buffer holds")
  void shouldFailAnItemCountSubscriptionWhenItStopsRequestingBeyondItsBuffer() {
    var identity = profileScopedBuilder().build();
    var authorization = new FakeAuthorizationService(identity).allowAll();
    var libraries = new FakeLibraryRepository();
    var library = libraries.save(LibraryFixtureCreator.buildFakeLibrary());
    var broadcasters =
        new LibraryContentsBroadcasters(
            new SimpleMeterRegistry(),
            Schedulers.immediate(),
            new Binder(new MapConfigurationPropertySource(SUBSCRIPTION_SETTINGS))
                .bindOrCreate("graphql.subscriptions", SubscriptionProperties.class));
    var resolver =
        LibraryContentsSubscriptionResolver.builder()
            .authorization(authorization)
            .contents(
                LibraryContentsService.builder()
                    .libraries(libraries)
                    .authorization(authorization)
                    .build())
            .counts(new LibraryCountsService(null, null, authorization))
            .broadcasters(broadcasters)
            .build();
    var stalled = new RecordingSubscriber<DataFetcherResult<Library>>(0);
    resolver.libraryItemCountChanged(library.getId().toString()).subscribe(stalled);

    for (var change = 0; change <= OPERATION_BUFFER; change++) {
      broadcasters.getItemCountChanges().broadcast(library.getId(), library.getId());
    }

    assertThat(stalled.awaitError()).isInstanceOf(SubscriptionOverflowException.class);
  }
}
