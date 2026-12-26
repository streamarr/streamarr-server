package com.streamarr.server.graphql.resolvers;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsData;
import com.streamarr.server.domain.Library;
import com.streamarr.server.graphql.dataloaders.LibraryItemCountLoaderKey;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.library.LibraryCountsService.Counts;
import graphql.schema.DataFetchingEnvironment;
import java.util.concurrent.CompletableFuture;
import lombok.RequiredArgsConstructor;
import org.dataloader.DataLoader;

@DgsComponent
@RequiredArgsConstructor
public class LibraryCountsResolver {

  private final AuthorizationService authorization;

  @DgsData(parentType = "Library")
  public CompletableFuture<Integer> itemCount(DataFetchingEnvironment environment) {
    var viewer = authorization.currentIdentity();
    authorization.requireProfile(viewer);
    Library library = environment.getSource();
    DataLoader<LibraryItemCountLoaderKey, Counts> loader =
        environment.getDataLoader("libraryItemCount");
    return loader
        .load(new LibraryItemCountLoaderKey(viewer, library.getId()))
        .thenApply(Counts::total);
  }
}
