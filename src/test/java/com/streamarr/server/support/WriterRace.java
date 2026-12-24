package com.streamarr.server.support;

import static com.streamarr.server.support.PostgresLockTestSupport.awaitWaitersBehind;
import static com.streamarr.server.support.PostgresLockTestSupport.lockRow;
import static com.streamarr.server.support.PostgresLockTestSupport.waitersBehind;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Two writers that meet while the test holds {@code heldRow}. The first one stops at that row with
 * the locks it has by then. The second one has to wait too, unless {@code
 * secondFinishesWithoutWaiting} says that it has to finish meanwhile.
 */
@Builder
public record WriterRace<A, B>(
    @NonNull JdbcTemplate jdbc,
    @NonNull RowLockTarget heldRow,
    @NonNull Callable<A> first,
    @NonNull Callable<B> second,
    boolean secondFinishesWithoutWaiting) {

  /** Releases the row once both writers have arrived, and returns after both have ended. */
  public Ended<A, B> run() throws Exception {
    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var held = lockRow(heldRow)) {
      var firstWriter = executor.submit(first);
      awaitWaitersBehind(jdbc, held.backendPid(), 1);

      var secondWriter = executor.submit(second);
      await()
          .atMost(Duration.ofSeconds(10))
          .until(() -> secondWriter.isDone() || waitersBehind(jdbc, held.backendPid(), "%") == 2);
      assertThat(secondWriter.isDone())
          .as("the second writer finished without waiting")
          .isEqualTo(secondFinishesWithoutWaiting);

      held.release();
      return new Ended<>(firstWriter, secondWriter);
    }
  }

  public record Ended<A, B>(Future<A> first, Future<B> second) {}
}
