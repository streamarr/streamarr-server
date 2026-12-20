package com.streamarr.server.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/**
 * The end of the first execution that a scheduler reports, once the execution's completion has run.
 * A scheduler's {@code stop()} can return before then, while the execution still runs.
 */
public final class ExecutionEnd extends AbstractSchedulerListener {

  private final CompletableFuture<ExecutionComplete> reported = new CompletableFuture<>();

  @Override
  public void onExecutionComplete(ExecutionComplete executionComplete) {
    reported.complete(executionComplete);
  }

  public void await(Duration bound) {
    assertThat(reported).as("The execution's end is reported").succeedsWithin(bound);
  }
}
