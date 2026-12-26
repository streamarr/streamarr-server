package com.streamarr.server.graphql.resolvers;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsData;
import com.netflix.graphql.dgs.DgsSubscription;
import com.netflix.graphql.dgs.DgsTypeResolver;
import com.netflix.graphql.dgs.InputArgument;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.pagination.OrderMediaBy;
import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.exceptions.LibraryNotFoundException;
import com.streamarr.server.graphql.Ids;
import com.streamarr.server.graphql.cursor.ConnectionArguments;
import com.streamarr.server.graphql.cursor.PositionCursorCodec;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.graphql.dto.ListPlacement;
import com.streamarr.server.graphql.dto.OrderedEdge;
import com.streamarr.server.graphql.dto.RemovedFromList;
import com.streamarr.server.graphql.subscriptions.LibraryContentsBroadcasters;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.events.library.RecentlyAddedMediaChangedEvent;
import com.streamarr.server.services.library.LibraryContentsService;
import com.streamarr.server.services.library.RecentlyAddedMedia;
import com.streamarr.server.services.library.RecentlyAddedService;
import com.streamarr.server.services.pagination.ListIdentity;
import com.streamarr.server.services.pagination.MediaOrder;
import com.streamarr.server.services.pagination.PaginationService;
import com.streamarr.server.services.visibility.TitleVisibilityService;
import graphql.relay.Connection;
import graphql.schema.DataFetchingEnvironment;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import lombok.RequiredArgsConstructor;
import org.reactivestreams.Publisher;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;

@DgsComponent
@RequiredArgsConstructor
public class RecentlyAddedResolver {
  private final RecentlyAddedService shelf;
  private final LibraryContentsService contents;
  private final LibraryContentsBroadcasters broadcasters;
  private final AuthorizationService authorization;
  private final TitleVisibilityService titleVisibility;
  private final PaginationService pagination;
  private final PositionCursorCodec cursors;
  private final RelayConnectionAdapter connections;

  @DgsData(parentType = "Library")
  public Connection<RecentlyAddedMedia> recentlyAdded(DataFetchingEnvironment environment) {
    Library library = environment.getSource();
    var list = listOf(library.getId(), authorization.requireProfile());
    var options = ConnectionArguments.paginationOptions(pagination, environment, 20);
    var page =
        shelf.page(authorization.currentIdentity(), library, cursors.pageRequest(list, options));
    return connections.toOrderedConnection(page, list, RecentlyAddedResolver::orderAt);
  }

  private static ListIdentity listOf(UUID libraryId, UUID profileId) {
    return new ListIdentity("recently-added", List.of(libraryId, profileId));
  }

  @DgsTypeResolver(name = "RecentlyAddedItem")
  public String itemType(Object item) {
    return switch (item) {
      case Movie _ -> "Movie";
      case Episode _ -> "Episode";
      case Season _ -> "Season";
      case Series _ -> "Series";
      default -> throw new IllegalArgumentException("Unknown Recently added item");
    };
  }

  @DgsSubscription
  public Publisher<RecentlyAddedMediaChange> recentlyAddedMediaChanged(
      @InputArgument String libraryId) {
    var identity = authorization.currentIdentity();
    var profile = contents.requireSubscriptionProfile(identity);
    var id = Ids.parseUuid(libraryId);

    var list = listOf(id, profile);
    return broadcasters
        .getRecentlyAddedMediaChanges()
        .register(id, () -> contents.findLibrary(id).isPresent())
        .filter(change -> {
          // A read that cannot begin would decide nothing, so access is decided before the read.
          contents.requireSubscriptionProfile(identity);
          return titleVisibility.mayLearnOfChange(
              identity, change.itemId(), change.formerCertifications());
        })
        .map(change -> new RecentlyAddedMediaChange(id, currentPlacement(identity, change, list)))
        .onErrorComplete(LibraryNotFoundException.class);
  }

  /** A failed read becomes a field error, so the operation still delivers later changes. */
  private CompletableFuture<ListPlacement> currentPlacement(
      AuthenticatedIdentity identity, RecentlyAddedMediaChangedEvent change, ListIdentity list) {
    try {
      var row = shelf.changedRow(identity, change);
      return CompletableFuture.completedFuture(
          row.<ListPlacement>map(
                  shown -> connections.toEdge(shown, list, RecentlyAddedResolver::orderAt))
              .orElseGet(() -> new RemovedFromList(change.itemId())));
    } catch (DataAccessException | TransactionException failure) {
      return CompletableFuture.failedFuture(failure);
    }
  }

  @DgsTypeResolver(name = "RecentlyAddedPlacement")
  public String placementType(ListPlacement placement) {
    return switch (placement) {
      case OrderedEdge<?> _ -> "RecentlyAddedEdge";
      case RemovedFromList _ -> "RemovedFromList";
    };
  }

  private static MediaOrder orderAt(Position position) {
    return MediaOrder.at(OrderMediaBy.ADDED, SortDirection.DESC, position);
  }

  public record RecentlyAddedMediaChange(
      UUID libraryId, CompletableFuture<ListPlacement> placement) {}
}
