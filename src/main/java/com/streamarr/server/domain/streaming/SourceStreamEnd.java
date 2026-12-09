package com.streamarr.server.domain.streaming;

import java.time.Duration;
import lombok.NonNull;

/**
 * Where a source stream ends on the keyframe positions' zero-based timeline (ADR 0094), read from
 * its packets, not the header: a job attempt reports it for a chosen stream whose last sample it
 * read, and a keyframe packet scan for each stream whose packets it read.
 */
public record SourceStreamEnd(int streamIndex, @NonNull Duration endTime) {}
