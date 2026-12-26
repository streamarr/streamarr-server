package com.streamarr.server.domain.streaming;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** The owners of one stream session's running job attempts, one for each variant. */
final class RunningJobAttempts {

  private final Map<String, RunningJobAttempt> owners = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, TranscodeHandle> handles = new ConcurrentHashMap<>();

  RunningJobAttempt of(String variantLabel) {
    return owners.computeIfAbsent(variantLabel, label -> new RunningJobAttempt(label, handles));
  }

  /** A live view, by variant label, of the job attempts that the variants have. */
  Map<String, TranscodeHandle> handles() {
    return Collections.unmodifiableMap(handles);
  }
}
