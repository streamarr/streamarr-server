package com.streamarr.server.graphql.dataloaders;

import com.netflix.graphql.dgs.DgsDataLoader;
import com.streamarr.server.services.identity.ProfileSharePartiesService;
import com.streamarr.server.services.identity.ShareReference;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.dataloader.MappedBatchLoader;

/** The display name of the Account that requested each share of a response, for each reader. */
@DgsDataLoader(name = ShareRequesterNameDataLoader.NAME)
@RequiredArgsConstructor
public class ShareRequesterNameDataLoader
    implements MappedBatchLoader<ReaderLoaderKey<ShareReference>, String> {

  public static final String NAME = "shareRequesterName";

  private final ProfileSharePartiesService sharePartiesService;

  @Override
  public CompletionStage<Map<ReaderLoaderKey<ShareReference>, String>> load(
      Set<ReaderLoaderKey<ShareReference>> keys) {
    return CompletableFuture.completedFuture(
        ReaderLoaderKey.loadByReader(
            keys, sharePartiesService::requesterNames, Function.identity()));
  }
}
