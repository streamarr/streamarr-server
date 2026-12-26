package com.streamarr.server.graphql.resolvers;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsData;
import com.streamarr.server.graphql.dataloaders.LibraryItemCounts;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.library.LibraryCountsService.Counts;
import graphql.schema.DataFetchingEnvironment;
import java.util.concurrent.CompletableFuture;
import lombok.RequiredArgsConstructor;

@DgsComponent
@RequiredArgsConstructor
public class LibraryCountsResolver {

  private final AuthorizationService authorization;

  @DgsData(parentType = "Library")
  public CompletableFuture<Integer> itemCount(DataFetchingEnvironment environment) {
    var viewer = authorization.currentIdentity();
    authorization.requireProfile(viewer);
    return LibraryItemCounts.of(environment, viewer).thenApply(Counts::total);
  }
}
