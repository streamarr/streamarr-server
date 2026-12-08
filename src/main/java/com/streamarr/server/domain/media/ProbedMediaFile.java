package com.streamarr.server.domain.media;

import java.util.UUID;
import lombok.NonNull;

/** A media file with a successful stored probe outcome. */
public record ProbedMediaFile(@NonNull UUID mediaFileId, @NonNull String filepathUri) {}
