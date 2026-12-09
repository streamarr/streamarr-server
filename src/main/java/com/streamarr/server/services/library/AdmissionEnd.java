package com.streamarr.server.services.library;

import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * A stored stop or a draining shutdown (ADR 0027): the execution admits no further task and a scan
 * stops waiting for probes, while admitted tasks finish their foreground steps.
 */
@FunctionalInterface
public interface AdmissionEnd {

  /** Reads whether the execution admits no further task. */
  boolean isReached();

  /**
   * Reads the end each time the admission, once granted, asks for a next subject. A subject already
   * found stays available, even if the end is reached in between.
   */
  default <S> Iterator<S> untilReached(Iterator<S> subjects) {
    return new Iterator<>() {
      private boolean found;

      @Override
      public boolean hasNext() {
        found = found || !isReached() && subjects.hasNext();
        return found;
      }

      @Override
      public S next() {
        if (!hasNext()) {
          throw new NoSuchElementException("The execution admits no further task");
        }

        found = false;
        return subjects.next();
      }
    };
  }
}
