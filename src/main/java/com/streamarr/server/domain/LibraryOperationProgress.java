package com.streamarr.server.domain;

import com.streamarr.server.domain.task.LibraryProbeCounts;
import lombok.Builder;
import lombok.NonNull;

/**
 * What PostgreSQL holds for an open library operation: the probes requested for its library's media
 * files, and the images of its primary artwork that still need a result.
 */
@Builder
public record LibraryOperationProgress(
    @NonNull LibraryProbeCounts probes, long primaryImagesPending) {}
