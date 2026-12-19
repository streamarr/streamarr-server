package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import java.util.Optional;
import java.util.UUID;

/** Fails each media file lookup, as an unavailable database would. */
final class UnavailableMediaFiles extends FakeMediaFileRepository {

  @Override
  public Optional<MediaFile> findById(UUID id) {
    throw new IllegalStateException("The database is unavailable");
  }
}
