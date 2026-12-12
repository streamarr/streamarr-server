package com.streamarr.server.services.library;

import static com.streamarr.server.domain.task.KeyframeScanScheduledTasks.BITRATE_SCAN_TASK_NAME;
import static com.streamarr.server.fixtures.BitrateScanChunkFixture.chunk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.github.kagkarlsson.scheduler.event.SchedulerListeners;
import com.github.kagkarlsson.scheduler.task.Execution;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.ExecutionOperations;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.StreamMeasurements;
import com.streamarr.server.domain.task.BitrateScanTaskRequest;
import com.streamarr.server.fakes.FakeBitrateScanRepository;
import com.streamarr.server.fakes.FakeTaskRepository;
import com.streamarr.server.fakes.FakeTransactionManager;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Bitrate scan completion")
class BitrateScanCompletionTest {

  private final BitrateScanTaskRequest request =
      BitrateScanTaskRequest.builder()
          .mediaFileId(UUID.randomUUID())
          .filepathUri("file:///media/movie.mkv")
          .snapshot(new SourceFileSnapshot(1234, Instant.EPOCH))
          .keyframePositionsDigest("0a1b")
          .measurementVersion(StreamMeasurements.CURRENT_VERSION)
          .build();
  private final Execution scheduled =
      new Execution(
          Instant.EPOCH,
          new TaskInstance<>(BITRATE_SCAN_TASK_NAME, request.mediaFileId().toString(), request));
  private final FakeBitrateScanRepository scans = new FakeBitrateScanRepository();
  private final FakeTaskRepository tasks = new FakeTaskRepository();
  private final BitrateScanCompletion completion =
      BitrateScanCompletion.builder()
          .scans(scans)
          .transactionManager(new FakeTransactionManager())
          .scanTasks(tasks)
          .build();

  @Test
  @DisplayName("Should keep the task when the scheduler omits the completed execution")
  void shouldKeepTheTaskWhenTheSchedulerOmitsTheCompletedExecution() {
    var handler = completion.handlerFor(request, new BitrateScanResult.Completed());
    var operations =
        new ExecutionOperations<BitrateScanTaskRequest>(tasks, SchedulerListeners.NOOP, scheduled);

    assertThatNullPointerException()
        .isThrownBy(() -> handler.complete(null, operations))
        .withMessageContaining("execution");
    assertThat(tasks.removed()).isEmpty();
  }

  @Test
  @DisplayName("Should keep staged chunks when the scheduler omits the execution operations")
  void shouldKeepStagedChunksWhenTheSchedulerOmitsTheExecutionOperations() {
    var stored = chunk(0, 1);
    scans.storeChunkFollowing(request.mediaFileId(), request.key(), stored);
    var handler = completion.handlerFor(request, new BitrateScanResult.Completed());
    var execution = ExecutionComplete.success(scheduled, Instant.EPOCH, Instant.EPOCH);

    assertThatNullPointerException()
        .isThrownBy(() -> handler.complete(execution, null))
        .withMessageContaining("operations");
    assertThat(scans.findChunks(request.mediaFileId(), request.key())).containsExactly(stored);
  }
}
