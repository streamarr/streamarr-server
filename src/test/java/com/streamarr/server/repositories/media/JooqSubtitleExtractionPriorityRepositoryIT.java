package com.streamarr.server.repositories.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.config.SubtitleExtractionScheduler;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.services.subtitle.SubtitleExtractionRequests;
import com.streamarr.server.services.subtitle.SubtitleExtractionTask;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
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
@DisplayName("Subtitle Extraction Priority Repository Integration Tests")
class JooqSubtitleExtractionPriorityRepositoryIT extends AbstractIntegrationTest {

  private static final Table<?> EXTRACTION_TABLE =
      DSL.table(DSL.name(SubtitleExtractionScheduler.TABLE_NAME));
  private static final Field<String> TASK_NAME = DSL.field(DSL.name("task_name"), String.class);
  private static final Field<String> TASK_INSTANCE =
      DSL.field(DSL.name("task_instance"), String.class);
  private static final Field<Integer> PRIORITY = DSL.field(DSL.name("priority"), Integer.class);
  private static final Field<Instant> EXECUTION_TIME =
      DSL.field(DSL.name("execution_time"), Instant.class);
  private static final Field<Integer> CONSECUTIVE_FAILURES =
      DSL.field(DSL.name("consecutive_failures"), Integer.class);
  private static final Field<Long> VERSION = DSL.field(DSL.name("version"), Long.class);
  private static final Field<byte[]> TASK_DATA = DSL.field(DSL.name("task_data"), byte[].class);

  @Autowired private SubtitleExtractionPriorityRepository repository;
  @Autowired private SubtitleExtractionRequests requests;
  @Autowired private DSLContext dsl;

  private final List<String> requestedFiles = new ArrayList<>();

  @AfterEach
  void removeRequestedExtractions() {
    dsl.deleteFrom(EXTRACTION_TABLE).where(TASK_INSTANCE.in(requestedFiles)).execute();
  }

  @Test
  @DisplayName(
      "Should raise the extraction's priority and keep its time, failures, version and request when"
          + " the extraction waits at a lower priority")
  void
      shouldRaiseTheExtractionsPriorityAndKeepItsTimeFailuresVersionAndRequestWhenTheExtractionWaitsAtALowerPriority() {
    var mediaFileId = request(SubtitleExtractionPriority.BACKFILL);
    var retryAt = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS);
    dsl.update(EXTRACTION_TABLE)
        .set(EXECUTION_TIME, retryAt)
        .set(CONSECUTIVE_FAILURES, 2)
        .where(TASK_INSTANCE.eq(mediaFileId.toString()))
        .execute();
    var waiting = extractionOf(mediaFileId);

    var raised =
        repository.tryRaisePriority(mediaFileId, SubtitleExtractionPriority.STREAM_SESSION);

    assertThat(raised).isTrue();
    assertThat(extractionOf(mediaFileId))
        .isEqualTo(
            waiting.toBuilder()
                .priority(SubtitleExtractionPriority.STREAM_SESSION.value())
                .build());
    assertThat(waiting.executionTime()).isEqualTo(retryAt);
  }

  @Test
  @DisplayName(
      "Should keep the extraction's priority when the extraction already has at least the"
          + " requested priority")
  void shouldKeepTheExtractionsPriorityWhenTheExtractionAlreadyHasAtLeastTheRequestedPriority() {
    var mediaFileId = request(SubtitleExtractionPriority.STREAM_SESSION);
    var waiting = extractionOf(mediaFileId);

    var raisedToTheSame =
        repository.tryRaisePriority(mediaFileId, SubtitleExtractionPriority.STREAM_SESSION);
    var raisedToALower =
        repository.tryRaisePriority(mediaFileId, SubtitleExtractionPriority.PROBED);

    assertThat(raisedToTheSame).isFalse();
    assertThat(raisedToALower).isFalse();
    assertThat(extractionOf(mediaFileId)).isEqualTo(waiting);
  }

  @Test
  @DisplayName(
      "Should write nothing when the file has no scheduled extraction and another file has one")
  void shouldWriteNothingWhenTheFileHasNoScheduledExtractionAndAnotherFileHasOne() {
    var otherFileId = request(SubtitleExtractionPriority.BACKFILL);
    var otherExtraction = extractionOf(otherFileId);

    var raised =
        repository.tryRaisePriority(UUID.randomUUID(), SubtitleExtractionPriority.STREAM_SESSION);

    assertThat(raised).isFalse();
    assertThat(extractionOf(otherFileId)).isEqualTo(otherExtraction);
  }

  private UUID request(SubtitleExtractionPriority priority) {
    var mediaFileId = UUID.randomUUID();
    requestedFiles.add(mediaFileId.toString());
    requests.request(
        SubtitleExtractionTaskRequest.builder()
            .mediaFileId(mediaFileId)
            .filepathUri("file:///media/movies/" + mediaFileId + ".mkv")
            .snapshot(new SourceFileSnapshot(3, Instant.EPOCH))
            .build(),
        priority);
    return mediaFileId;
  }

  @Builder(toBuilder = true)
  private record StoredExtraction(
      int priority,
      Instant executionTime,
      Integer consecutiveFailures,
      long version,
      String data) {}

  private StoredExtraction extractionOf(UUID mediaFileId) {
    return dsl.select(PRIORITY, EXECUTION_TIME, CONSECUTIVE_FAILURES, VERSION, TASK_DATA)
        .from(EXTRACTION_TABLE)
        .where(TASK_NAME.eq(SubtitleExtractionTask.NAME))
        .and(TASK_INSTANCE.eq(mediaFileId.toString()))
        .fetchSingle(
            row ->
                StoredExtraction.builder()
                    .priority(row.value1())
                    .executionTime(row.value2())
                    .consecutiveFailures(row.value3())
                    .version(row.value4())
                    .data(HexFormat.of().formatHex(row.value5()))
                    .build());
  }
}
