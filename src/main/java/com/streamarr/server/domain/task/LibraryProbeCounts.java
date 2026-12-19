package com.streamarr.server.domain.task;

import lombok.Builder;

/**
 * The probes requested for a library's media files: those with a stored probe result for the
 * requested inputs, those without a matching result that have a recorded failure for the requested
 * inputs, and those still pending.
 */
@Builder
public record LibraryProbeCounts(long saved, long failed, long pending) {}
