package com.streamarr.server.domain.task;

import lombok.Builder;

/**
 * The probes requested for a library's media files: those with a stored probe result for the
 * requested inputs, those whose latest attempt failed and retries, and those still pending.
 */
@Builder
public record LibraryProbeCounts(long saved, long failed, long pending) {}
