package com.streamarr.server.graphql.dataloaders;

import com.netflix.graphql.dgs.DgsDataLoader;
import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.services.mediafile.MediaOfFiles;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import lombok.RequiredArgsConstructor;
import org.dataloader.MappedBatchLoader;

/**
 * Batches the movie or episode of each media file in one response, keyed by media file ID. A media
 * file without one has no entry.
 */
@DgsDataLoader(name = MediaOfFilesDataLoader.NAME)
@RequiredArgsConstructor
public class MediaOfFilesDataLoader implements MappedBatchLoader<UUID, BaseCollectable<?>> {

  public static final String NAME = "mediaOfFiles";

  private final MediaOfFiles mediaOfFiles;

  @Override
  public CompletionStage<Map<UUID, BaseCollectable<?>>> load(Set<UUID> mediaFileIds) {
    return CompletableFuture.completedFuture(mediaOfFiles.mediaByFileId(mediaFileIds));
  }
}
