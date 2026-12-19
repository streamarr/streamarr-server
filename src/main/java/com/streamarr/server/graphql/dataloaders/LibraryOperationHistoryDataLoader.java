package com.streamarr.server.graphql.dataloaders;

import com.netflix.graphql.dgs.DgsDataLoader;
import com.streamarr.server.domain.LibraryOperation;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.library.LibraryAdministrationService;
import com.streamarr.server.services.pagination.ListPage;
import com.streamarr.server.services.pagination.PageRequest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.dataloader.MappedBatchLoader;

/**
 * Pages the history of every library in a response together. A library requested twice with
 * different arguments, through aliases, is paged in a later batch.
 */
@DgsDataLoader(name = "libraryOperationHistory")
@RequiredArgsConstructor
public class LibraryOperationHistoryDataLoader
    implements MappedBatchLoader<LibraryOperationHistoryLoaderKey, ListPage<LibraryOperation>> {

  private final LibraryAdministrationService libraryAdministrationService;

  @Override
  public CompletionStage<Map<LibraryOperationHistoryLoaderKey, ListPage<LibraryOperation>>> load(
      Set<LibraryOperationHistoryLoaderKey> keys) {
    var pages = new HashMap<LibraryOperationHistoryLoaderKey, ListPage<LibraryOperation>>();
    keys.stream()
        .collect(Collectors.groupingBy(LibraryOperationHistoryLoaderKey::identity))
        .forEach((identity, keysOfIdentity) -> pages.putAll(pagesFor(identity, keysOfIdentity)));
    return CompletableFuture.completedFuture(pages);
  }

  private Map<LibraryOperationHistoryLoaderKey, ListPage<LibraryOperation>> pagesFor(
      AuthenticatedIdentity identity, Collection<LibraryOperationHistoryLoaderKey> keys) {
    var pages = new HashMap<LibraryOperationHistoryLoaderKey, ListPage<LibraryOperation>>();
    var remaining = keys;
    while (!remaining.isEmpty()) {
      var batch = new LinkedHashMap<UUID, PageRequest>();
      var later = new ArrayList<LibraryOperationHistoryLoaderKey>();
      remaining.forEach(key -> addOrDefer(key, batch, later));
      libraryAdministrationService
          .libraryOperationHistoryPages(identity, batch)
          .forEach((libraryId, page) ->
              pages.put(
                  new LibraryOperationHistoryLoaderKey(identity, libraryId, batch.get(libraryId)),
                  page));
      remaining = later;
    }

    return pages;
  }

  private static void addOrDefer(
      LibraryOperationHistoryLoaderKey key,
      Map<UUID, PageRequest> batch,
      List<LibraryOperationHistoryLoaderKey> later) {
    if (batch.putIfAbsent(key.libraryId(), key.request()) != null) {
      later.add(key);
    }
  }
}
