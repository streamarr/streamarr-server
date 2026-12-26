package com.streamarr.server.graphql.dataloaders;

import com.netflix.graphql.dgs.DgsDataLoader;
import com.streamarr.server.services.identity.ProfileSharePartiesService;
import com.streamarr.server.services.identity.ShareProfile;
import com.streamarr.server.services.identity.ShareReference;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.dataloader.MappedBatchLoader;

/** The Profile on each share of a response, read together for each reader. */
@DgsDataLoader(name = ShareProfileDataLoader.NAME)
@RequiredArgsConstructor
public class ShareProfileDataLoader
    implements MappedBatchLoader<ReaderLoaderKey<ShareReference>, ShareProfile> {

  public static final String NAME = "shareProfile";

  private final ProfileSharePartiesService sharePartiesService;

  @Override
  public CompletionStage<Map<ReaderLoaderKey<ShareReference>, ShareProfile>> load(
      Set<ReaderLoaderKey<ShareReference>> keys) {
    return CompletableFuture.completedFuture(
        ReaderLoaderKey.loadByReader(keys, sharePartiesService::profiles, Function.identity()));
  }
}
