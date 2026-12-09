package com.streamarr.server.services.subtitle;

import java.time.Instant;
import lombok.NonNull;

/** An attempt's folder that the subtitle document store holds, with the folder's last write. */
public record StoredAttemptFolder(
    @NonNull SubtitleAttemptFolder folder, @NonNull Instant lastModified) {}
