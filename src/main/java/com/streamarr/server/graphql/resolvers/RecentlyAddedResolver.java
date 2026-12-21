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
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.exceptions.InvalidIdException;
import com.streamarr.server.graphql.cursor.ConnectionArguments;
import com.streamarr.server.graphql.cursor.PositionCursorCodec;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.graphql.dto.OrderedEdge;
import com.streamarr.server.graphql.subscriptions.LibraryContentsBroadcasters;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.library.LibraryContentsService;
import com.streamarr.server.services.library.RecentlyAddedCard;
import com.streamarr.server.services.library.RecentlyAddedService;
import com.streamarr.server.services.pagination.ListIdentity;
import com.streamarr.server.services.pagination.MediaOrder;
import com.streamarr.server.services.pagination.PaginationService;
import graphql.relay.Connection;
import graphql.schema.DataFetchingEnvironment;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.reactivestreams.Publisher;

@DgsComponent
@RequiredArgsConstructor
public class RecentlyAddedResolver {
  private final RecentlyAddedService shelf;
  private final LibraryContentsService contents;
  private final LibraryContentsBroadcasters broadcasters;
  private final AuthorizationService authorization;
  private final PaginationService pagination;
  private final PositionCursorCodec cursors;
  private final RelayConnectionAdapter connections;

  @DgsData(parentType = "Library")
  public Connection<RecentlyAddedCard> recentlyAdded(DataFetchingEnvironment environment) {
    Library library = environment.getSource();
    var list = listOf(library.getId(), authorization.requireProfile());
    var options = ConnectionArguments.paginationOptions(pagination, environment, 20);
    var page =
        shelf.page(authorization.currentIdentity(), library, cursors.pageRequest(list, options));
    return connections.toOrderedConnection(
        page, list, position -> MediaOrder.at(OrderMediaBy.ADDED, SortDirection.DESC, position));
  }

  private static ListIdentity listOf(UUID libraryId, UUID profileId) {
    return new ListIdentity("recently-added", List.of(libraryId, profileId));
  }

  @DgsTypeResolver(name = "RecentlyAddedTarget")
  public String target(Object item) {
    return switch (item) {
      case Movie _ -> "Movie";
      case Episode _ -> "Episode";
      case Season _ -> "Season";
      case Series _ -> "Series";
      default -> throw new IllegalArgumentException("Unknown Recently added target");
    };
  }

  @DgsSubscription
  public Publisher<CardChange> recentlyAddedCardChanged(@InputArgument String libraryId) {
    var identity = authorization.currentIdentity();
    var profile = contents.requireSubscriptionProfile(identity);
    UUID id;
    try {
      id = UUID.fromString(libraryId);
    } catch (IllegalArgumentException _) {
      throw new InvalidIdException(libraryId);
    }

    var list = listOf(id, profile);
    return broadcasters
        .getCardChanges()
        .register(id, () -> contents.findLibrary(id).isPresent())
        .map(change -> {
          var edge =
              shelf
                  .changedRow(identity, change)
                  .map(row ->
                      connections.toEdge(
                          row,
                          list,
                          position ->
                              MediaOrder.at(OrderMediaBy.ADDED, SortDirection.DESC, position)));
          return new CardChange(id, change.itemId(), edge.orElse(null));
        });
  }

  public record CardChange(UUID libraryId, UUID itemId, OrderedEdge<RecentlyAddedCard> edge) {
    public Optional<RecentlyAddedCard> card() {
      return Optional.ofNullable(edge).map(OrderedEdge::node);
    }
  }
}
