package com.streamarr.server.graphql.dataloaders;

import com.netflix.graphql.dgs.DgsDataLoader;
import com.streamarr.server.services.library.LibraryCountsService;
import com.streamarr.server.services.library.LibraryCountsService.Counts;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.dataloader.MappedBatchLoader;

@DgsDataLoader(name = "libraryItemCount")
@RequiredArgsConstructor
public class LibraryItemCountDataLoader
    implements MappedBatchLoader<LibraryItemCountLoaderKey, Counts> {

  private final LibraryCountsService counts;

  @Override
  public CompletionStage<Map<LibraryItemCountLoaderKey, Counts>> load(
      Set<LibraryItemCountLoaderKey> keys) {
    var result = new HashMap<LibraryItemCountLoaderKey, Counts>();
    keys.stream()
        .collect(Collectors.groupingBy(LibraryItemCountLoaderKey::viewer))
        .forEach((viewer, viewerKeys) -> {
          var libraryIds = viewerKeys.stream().map(LibraryItemCountLoaderKey::libraryId).toList();
          var countsByLibrary = counts.getItemCounts(viewer, libraryIds);
          viewerKeys.forEach(key -> result.put(key, countsByLibrary.get(key.libraryId())));
        });
    return CompletableFuture.completedFuture(result);
  }
}
