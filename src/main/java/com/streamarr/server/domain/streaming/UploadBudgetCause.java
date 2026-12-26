package com.streamarr.server.domain.streaming;

/**
 * The upload budget that made the server play an encode in place of a copy, with the upload speed
 * that a ServerAdmin had entered when the server applied it (ADR 0104, ADR 0106).
 */
public record UploadBudgetCause(int internetUploadMegabitsPerSecond) {}
