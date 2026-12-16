package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.TranscodeHandle;
import lombok.NonNull;

/** A start on one execution target: the accepted job attempt, or why the target refused it. */
public sealed interface TargetedStart {

  record Accepted(@NonNull TranscodeHandle handle) implements TargetedStart {}

  record Refused(@NonNull StartRefusal reason) implements TargetedStart {}
}
