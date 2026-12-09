package com.streamarr.server.services.subtitle;

import java.util.Set;

/** The attempt folders that live stream sessions read their subtitle documents from. */
public interface SubtitleAttemptFoldersInUse {

  Set<SubtitleAttemptFolder> attemptFoldersInUse();
}
