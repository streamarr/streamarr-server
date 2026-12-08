package com.streamarr.server.domain.task;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * The durable request to extract a media file's text subtitle tracks from this source snapshot.
 * {@code failedAttempts} counts the attempts that ended in a failure since the snapshot changed;
 * busy workers and stops never count.
 */
@Builder(toBuilder = true)
public record SubtitleExtractionTaskRequest(
    @NonNull UUID mediaFileId,
    @NonNull String filepathUri,
    @NonNull SourceFileSnapshot snapshot,
    int failedAttempts) {}
