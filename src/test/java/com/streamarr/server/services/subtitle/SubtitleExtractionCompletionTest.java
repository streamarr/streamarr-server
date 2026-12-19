package com.streamarr.server.services.subtitle;

import static com.streamarr.server.fixtures.SubtitleExtractionFixture.SNAPSHOT;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.extractedBuilder;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.failedBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.kagkarlsson.scheduler.event.SchedulerListeners;
import com.github.kagkarlsson.scheduler.task.Execution;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.ExecutionOperations;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.task.SubtitleExtractionFailures;
import com.streamarr.server.domain.task.SubtitleExtractionScheduledTasks;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.fakes.FakeSubtitleExtractionRepository;
import com.streamarr.server.fakes.FakeTaskRepository;
import com.streamarr.server.fakes.FakeTransactionManager;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.transaction.TransactionSystemException;

@Tag("UnitTest")
@DisplayName("Subtitle Extraction Completion Tests")
class SubtitleExtractionCompletionTest {

  private static final Instant NOW = Instant.parse("2026-12-09T08:00:00Z");
  private static final UUID MEDIA_FILE_ID = UUID.randomUUID();

  private final FakeSubtitleExtractionRepository extractions =
      new FakeSubtitleExtractionRepository();
  private final FakeTaskRepository tasks = new FakeTaskRepository();
  private final FakeTransactionManager transactions = new FakeTransactionManager();
  private final List<Announcement> announcements = new ArrayList<>();
  private final SubtitleExtractionCompletion completion =
      SubtitleExtractionCompletion.builder()
          .repository(extractions)
          .transactionManager(transactions)
          .clock(Clock.fixed(NOW, ZoneOffset.UTC))
          .properties(new ProbeSchedulingProperties(null, null, null))
          .extractionTasks(tasks)
          .eventPublisher(
              event -> announcements.add(new Announcement(event, transactions.commits())))
          .build();

  @ParameterizedTest(name = "{0}")
  @MethodSource("resultsThatEndTheExtraction")
  @DisplayName("Should announce that the media file's extraction finished when the execution ends")
  void shouldAnnounceThatTheMediaFilesExtractionFinishedWhenTheExecutionEnds(
      String scenario, SubtitleExtractionResult result) {
    extractions.storeProbeOutcome(MEDIA_FILE_ID, SNAPSHOT);
    extractions.publish(extractedBuilder(MEDIA_FILE_ID).build());

    complete(request().build(), result);

    assertThat(announcements)
        .extracting(Announcement::event)
        .containsExactly(new SubtitleExtractionFinishedEvent(MEDIA_FILE_ID));
  }

  private static Stream<Arguments> resultsThatEndTheExtraction() {
    return Stream.of(
        Arguments.of("an attempt stored the extraction", new SubtitleExtractionResult.Completed()),
        Arguments.of(
            "the stored extraction read the same inputs",
            new SubtitleExtractionResult.AlreadyStored()));
  }

  @Test
  @DisplayName("Should announce that the extraction finished when the third failure is stored")
  void shouldAnnounceThatTheExtractionFinishedWhenTheThirdFailureIsStored() {
    extractions.storeProbeOutcome(MEDIA_FILE_ID, SNAPSHOT);
    var failure = failedBuilder(MEDIA_FILE_ID).build();
    extractions.saveFailures(
        MEDIA_FILE_ID, new SubtitleExtractionFailures(2, Optional.of(failure.inputsDigest())));

    complete(request().build(), new SubtitleExtractionResult.Failed(failure));

    assertThat(extractions.findCurrent(MEDIA_FILE_ID, SNAPSHOT)).contains(failure);
    assertThat(announcements)
        .extracting(Announcement::event)
        .containsExactly(new SubtitleExtractionFinishedEvent(MEDIA_FILE_ID));
  }

  // A listener reads the stored extraction, so the announcement follows the commit (ADR 0010).
  @Test
  @DisplayName("Should announce the finished extraction only once its transaction has committed")
  void shouldAnnounceTheFinishedExtractionOnlyOnceItsTransactionHasCommitted() {
    extractions.storeProbeOutcome(MEDIA_FILE_ID, SNAPSHOT);

    complete(request().build(), new SubtitleExtractionResult.Completed());

    assertThat(announcements).extracting(Announcement::commitsBefore).containsExactly(1);
  }

  // The rollback keeps the execution scheduled, so the extraction has not finished.
  @Test
  @DisplayName("Should announce nothing when the completion's transaction fails to commit")
  void shouldAnnounceNothingWhenTheCompletionsTransactionFailsToCommit() {
    extractions.storeProbeOutcome(MEDIA_FILE_ID, SNAPSHOT);
    transactions.failNextCommitWith(new TransactionSystemException("The commit failed"));
    var request = request().build();
    var completed = new SubtitleExtractionResult.Completed();

    assertThatThrownBy(() -> complete(request, completed))
        .isInstanceOf(TransactionSystemException.class);

    assertThat(transactions.commits()).isZero();
    assertThat(announcements).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("resultsThatRunTheExtractionAgain")
  @DisplayName("Should announce nothing when the extraction runs again")
  void shouldAnnounceNothingWhenTheExtractionRunsAgain(
      String scenario, SubtitleExtractionResult result) {
    extractions.storeProbeOutcome(MEDIA_FILE_ID, SNAPSHOT);

    complete(request().build(), result);

    assertThat(tasks.removed()).isEmpty();
    assertThat(announcements).isEmpty();
  }

  private static Stream<Arguments> resultsThatRunTheExtractionAgain() {
    return Stream.of(
        Arguments.of("no worker took the attempt", new SubtitleExtractionResult.Deferred()),
        Arguments.of(
            "the inputs changed during the attempt", new SubtitleExtractionResult.InputsChanged()),
        Arguments.of(
            "the first attempt failed",
            new SubtitleExtractionResult.Failed(failedBuilder(MEDIA_FILE_ID).build())),
        Arguments.of(
            "the stored extraction was dropped", new SubtitleExtractionResult.AlreadyStored()));
  }

  @Test
  @DisplayName("Should announce nothing when the stored outcome reads another source snapshot")
  void shouldAnnounceNothingWhenTheStoredOutcomeReadsAnotherSourceSnapshot() {
    var changed = new SourceFileSnapshot(SNAPSHOT.size() + 1, SNAPSHOT.modifiedAt());
    extractions.storeProbeOutcome(MEDIA_FILE_ID, changed);

    complete(request().build(), new SubtitleExtractionResult.Completed());

    assertThat(tasks.removed()).isEmpty();
    assertThat(announcements).isEmpty();
  }

  @Test
  @DisplayName("Should announce nothing when the media file has no stored outcome any more")
  void shouldAnnounceNothingWhenTheMediaFileHasNoStoredOutcomeAnyMore() {
    complete(request().build(), new SubtitleExtractionResult.Completed());

    assertThat(tasks.removed()).hasSize(1);
    assertThat(announcements).isEmpty();
  }

  private void complete(SubtitleExtractionTaskRequest request, SubtitleExtractionResult result) {
    var instance =
        new TaskInstance<>(
            SubtitleExtractionScheduledTasks.TASK_NAME, request.mediaFileId().toString(), request);
    var execution = new Execution(NOW, instance, true, "server", null, null, 0, NOW, 1L);
    completion
        .handlerFor(request, result)
        .complete(
            ExecutionComplete.success(execution, NOW, NOW),
            new ExecutionOperations<>(tasks, SchedulerListeners.NOOP, execution, () -> NOW));
  }

  private static SubtitleExtractionTaskRequest.SubtitleExtractionTaskRequestBuilder request() {
    return SubtitleExtractionTaskRequest.builder()
        .mediaFileId(MEDIA_FILE_ID)
        .filepathUri("file:///media/movies/newly-added.mkv")
        .snapshot(SNAPSHOT);
  }

  /** One published event, with the transactions that had committed before it. */
  private record Announcement(Object event, int commitsBefore) {}
}
