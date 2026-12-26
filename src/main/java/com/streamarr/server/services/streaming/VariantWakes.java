package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.time.Duration;

/** Wakes a call that waits for what happens to a variant's job attempt. */
public interface VariantWakes {

  /**
   * Takes the next wake of the variant. The caller takes it before it looks at the variant, so it
   * misses nothing in between, and closes it when it stops waiting on it.
   */
  Wake nextWake(StreamSessionRegistration registration, String variantLabel);

  /**
   * Whether the server shuts down, so the caller gives up instead of waiting again. Asked after it
   * took its wake, which a shutdown that begins later fires.
   */
  boolean isShuttingDown();

  interface Wake extends AutoCloseable {

    /** Blocks until the wake fires or the timeout elapses; answers whether the wake fired. */
    boolean await(Duration timeout) throws InterruptedException;

    @Override
    void close();
  }
}
