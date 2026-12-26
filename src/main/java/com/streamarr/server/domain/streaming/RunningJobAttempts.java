package com.streamarr.server.domain.streaming;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * The owners of one stream session's running job attempts, one for each variant. Only an owner can
 * change its job attempt. Everything else reads a view.
 */
final class RunningJobAttempts {

  private final Map<String, RunningJobAttempt> owners = new ConcurrentHashMap<>();
  private final Function<String, RunningJobAttempt> newOwner;
  private final Map<String, TranscodeHandle> readOnlyHandles;

  RunningJobAttempts() {
    var handles = new ConcurrentHashMap<String, TranscodeHandle>();
    newOwner = variantLabel -> new RunningJobAttempt(variantLabel, handles);
    readOnlyHandles = Collections.unmodifiableMap(handles);
  }

  RunningJobAttempt getOrCreate(String variantLabel) {
    return owners.computeIfAbsent(variantLabel, newOwner);
  }

  /** A live view, by variant label, of the job attempts that the variants have. */
  Map<String, TranscodeHandle> handles() {
    return readOnlyHandles;
  }
}
