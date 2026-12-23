package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.services.streaming.StartRefusal;
import java.util.UUID;
import lombok.NonNull;

/** Whether a worker accepted a variant's job attempt, and why it refused otherwise. */
public sealed interface JobDispatch {

  /** The job attempt that the worker accepted, which can differ from the one the job asked for. */
  record Dispatched(@NonNull UUID jobAttemptId, @NonNull VariantDispatch dispatch)
      implements JobDispatch {}

  record Refused(@NonNull StartRefusal reason) implements JobDispatch {}
}
