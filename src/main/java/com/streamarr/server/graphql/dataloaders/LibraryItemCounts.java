package com.streamarr.server.graphql.dataloaders;

import com.streamarr.server.domain.Library;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.library.LibraryCountsService.Counts;
import com.streamarr.server.services.library.RestrictedCounts;
import graphql.schema.DataFetchingEnvironment;
import java.util.concurrent.CompletableFuture;
import org.dataloader.DataLoader;

/**
 * The counts of the Library that a field belongs to. A count notice brings the counts that decided
 * its delivery. Every other Library loads them.
 */
public final class LibraryItemCounts {

  private LibraryItemCounts() {}

  public static CompletableFuture<Counts> of(
      DataFetchingEnvironment environment, AuthenticatedIdentity viewer) {
    Library library = environment.getSource();
    Object context = environment.getLocalContext();
    if (context instanceof RestrictedCounts noticed
        && noticed.libraryId().equals(library.getId())) {
      return CompletableFuture.completedFuture(noticed.visible());
    }

    DataLoader<LibraryItemCountLoaderKey, Counts> loader =
        environment.getDataLoader("libraryItemCount");
    return loader.load(new LibraryItemCountLoaderKey(viewer, library.getId()));
  }
}
