package com.streamarr.server.services.subtitle;

import java.util.List;
import lombok.NonNull;

/** What one listing of the store found: its attempt folders and its empty media file folders. */
public record StoredFolders(
    @NonNull List<StoredAttemptFolder> attemptFolders,
    @NonNull List<StoredMediaFileFolder> emptyMediaFileFolders) {

  public StoredFolders {
    attemptFolders = List.copyOf(attemptFolders);
    emptyMediaFileFolders = List.copyOf(emptyMediaFileFolders);
  }
}
