package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.services.streaming.StartRefusal;
import lombok.NonNull;

/** Whether a worker accepted a variant's job attempt, and why it refused otherwise. */
public sealed interface JobDispatch {

  record Dispatched(@NonNull VariantDispatch dispatch) implements JobDispatch {}

  record Refused(@NonNull StartRefusal reason) implements JobDispatch {}
}
