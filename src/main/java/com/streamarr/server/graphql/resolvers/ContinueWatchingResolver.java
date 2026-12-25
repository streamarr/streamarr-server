package com.streamarr.server.graphql.resolvers;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsData;
import com.netflix.graphql.dgs.DgsQuery;
import com.netflix.graphql.dgs.DgsTypeResolver;
import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.pagination.OrderMediaBy;
import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.graphql.cursor.ConnectionArguments;
import com.streamarr.server.graphql.cursor.PositionCursorCodec;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.graphql.dto.ListPlacement;
import com.streamarr.server.graphql.dto.OrderedEdge;
import com.streamarr.server.graphql.dto.RemovedFromList;
import com.streamarr.server.graphql.dto.WatchStateChange;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.pagination.ListIdentity;
import com.streamarr.server.services.pagination.MediaOrder;
import com.streamarr.server.services.pagination.PaginationService;
import com.streamarr.server.services.watchprogress.ContinueWatchingList;
import com.streamarr.server.services.watchprogress.ContinueWatchingService;
import graphql.relay.Connection;
import graphql.schema.DataFetchingEnvironment;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;

@DgsComponent
@RequiredArgsConstructor
public class ContinueWatchingResolver {

  private static final String LIST = "continue-watching";

  private static final int PAGE_SIZE = 20;

  private final ContinueWatchingService continueWatchingService;
  private final AuthorizationService authorizationService;
  private final PaginationService paginationService;
  private final RelayConnectionAdapter connections;
  private final PositionCursorCodec cursors;

  @DgsQuery
  public Connection<BaseCollectable<?>> continueWatching(DataFetchingEnvironment dfe) {
    var pagination = ConnectionArguments.paginationOptions(paginationService, dfe, PAGE_SIZE);
    var identity = authorizationService.currentIdentity();
    var list = listOf(authorizationService.requireProfile(identity));
    var page = continueWatchingService.getPage(identity, cursors.pageRequest(list, pagination));
    return connections.toOrderedConnection(page, list, ContinueWatchingResolver::orderOf);
  }

  @DgsData(parentType = "WatchStateChange", field = "continueWatching")
  public List<ListPlacement> placements(DataFetchingEnvironment dfe) {
    WatchStateChange change = dfe.getSource();
    var identity = authorizationService.currentIdentity();
    var list = listOf(authorizationService.requireProfile(identity));
    var rows = continueWatchingService.findMatchingItems(identity, change.itemIds());
    return change.itemIds().stream()
        .map(id ->
            Optional.ofNullable(rows.get(id))
                .<ListPlacement>map(
                    row -> connections.toEdge(row, list, ContinueWatchingResolver::orderOf))
                .orElseGet(() -> new RemovedFromList(id)))
        .toList();
  }

  @DgsTypeResolver(name = "ContinueWatchingPlacement")
  public String placementType(ListPlacement placement) {
    return switch (placement) {
      case OrderedEdge<?> _ -> "ContinueWatchingEdge";
      case RemovedFromList _ -> "RemovedFromList";
    };
  }

  private static ListIdentity listOf(UUID profileId) {
    return new ListIdentity(LIST, profileId);
  }

  private static MediaOrder orderOf(Position position) {
    return MediaOrder.at(
        OrderMediaBy.LAST_WATCHED, ContinueWatchingList.LAST_WATCHED_FIRST.direction(), position);
  }

  @DgsTypeResolver(name = "ContinueWatchingMedia")
  public String resolveContinueWatchingMedia(Object media) {
    return switch (media) {
      case Movie _ -> "Movie";
      case Episode _ -> "Episode";
      default ->
          throw new IllegalArgumentException(
              "Unknown continue watching media type: " + media.getClass().getSimpleName());
    };
  }
}
