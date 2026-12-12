package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import lombok.NonNull;

/** How one worker can run a variant. Only a successful start commits the choice. */
public sealed interface VariantDispatch {
  record Copy() implements VariantDispatch {}

  /** The original pin on continuation, otherwise the worker's selected offer. */
  record Encode(@NonNull WorkerVerifiedEncoder encoder) implements VariantDispatch {}

  /** Legacy jobs with an omitted or unknown mode take a slot without selecting an encoder. */
  record UnknownMode() implements VariantDispatch {}
}
