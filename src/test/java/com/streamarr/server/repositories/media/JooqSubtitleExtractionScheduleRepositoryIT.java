package com.streamarr.server.repositories.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.kagkarlsson.scheduler.serializer.Serializer;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.config.SubtitleExtractionScheduler;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.services.subtitle.SubtitleExtractionTask;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.Builder;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Table;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@Tag("IntegrationTest")
@DisplayName("Subtitle Extraction Schedule Repository Integration Tests")
class JooqSubtitleExtractionScheduleRepositoryIT extends AbstractIntegrationTest {

  private static final Table<?> EXTRACTION_TABLE =
      DSL.table(DSL.name(SubtitleExtractionScheduler.TABLE_NAME));
  private static final Field<String> TASK_NAME = DSL.field(DSL.name("task_name"), String.class);
  private static final Field<String> TASK_INSTANCE =
      DSL.field(DSL.name("task_instance"), String.class);
  private static final Field<byte[]> TASK_DATA = DSL.field(DSL.name("task_data"), byte[].class);
  private static final Field<Instant> EXECUTION_TIME =
      DSL.field(DSL.name("execution_time"), Instant.class);
  private static final Field<Boolean> PICKED = DSL.field(DSL.name("picked"), Boolean.class);
  private static final Field<Long> VERSION = DSL.field(DSL.name("version"), Long.class);
  private static final Field<Integer> PRIORITY = DSL.field(DSL.name("priority"), Integer.class);

  @Autowired private SubtitleExtractionScheduleRepository repository;
  @Autowired private Serializer serializer;
  @Autowired private DSLContext dsl;

  private final List<String> scheduledFiles = new ArrayList<>();

  @AfterEach
  void removeScheduledExtractions() {
    dsl.deleteFrom(EXTRACTION_TABLE).where(TASK_INSTANCE.in(scheduledFiles)).execute();
  }

  @Test
  @DisplayName(
      "Should schedule the request at its priority as an unclaimed execution that is due when the"
          + " file has no scheduled extraction")
  void
      shouldScheduleTheRequestAtItsPriorityAsAnUnclaimedExecutionThatIsDueWhenTheFileHasNoScheduledExtraction() {
    var request = requestOf(UUID.randomUUID(), 3);
    var before = Instant.now().truncatedTo(ChronoUnit.MICROS);

    repository.scheduleIfAbsent(request, SubtitleExtractionPriority.BACKFILL);

    var scheduled = extractionOf(request);
    assertThat(scheduled.executionTime()).isBetween(before, Instant.now());
    assertThat(scheduled)
        .isEqualTo(
            StoredExtraction.builder()
                .request(request)
                .executionTime(scheduled.executionTime())
                .picked(false)
                .version(1)
                .priority(SubtitleExtractionPriority.BACKFILL.value())
                .build());
  }

  @Test
  @DisplayName(
      "Should keep the first request and its priority when the file's extraction is scheduled"
          + " again")
  void shouldKeepTheFirstRequestAndItsPriorityWhenTheFilesExtractionIsScheduledAgain() {
    var mediaFileId = UUID.randomUUID();
    var first = requestOf(mediaFileId, 3);
    repository.scheduleIfAbsent(first, SubtitleExtractionPriority.BACKFILL);
    var waiting = extractionOf(first);

    repository.scheduleIfAbsent(
        requestOf(mediaFileId, 4), SubtitleExtractionPriority.STREAM_SESSION);

    assertThat(extractionOf(first)).isEqualTo(waiting);
    assertThat(waiting.request()).isEqualTo(first);
  }

  private SubtitleExtractionTaskRequest requestOf(UUID mediaFileId, long size) {
    scheduledFiles.add(mediaFileId.toString());
    return SubtitleExtractionTaskRequest.builder()
        .mediaFileId(mediaFileId)
        .filepathUri("file:///media/movies/" + mediaFileId + ".mkv")
        .snapshot(new SourceFileSnapshot(size, Instant.EPOCH))
        .build();
  }

  @Builder
  private record StoredExtraction(
      SubtitleExtractionTaskRequest request,
      Instant executionTime,
      boolean picked,
      long version,
      int priority) {}

  private StoredExtraction extractionOf(SubtitleExtractionTaskRequest request) {
    return dsl.select(TASK_DATA, EXECUTION_TIME, PICKED, VERSION, PRIORITY)
        .from(EXTRACTION_TABLE)
        .where(TASK_NAME.eq(SubtitleExtractionTask.NAME))
        .and(TASK_INSTANCE.eq(request.mediaFileId().toString()))
        .fetchSingle(
            row ->
                StoredExtraction.builder()
                    .request(
                        serializer.deserialize(SubtitleExtractionTaskRequest.class, row.value1()))
                    .executionTime(row.value2())
                    .picked(row.value3())
                    .version(row.value4())
                    .priority(row.value5())
                    .build());
  }
}
