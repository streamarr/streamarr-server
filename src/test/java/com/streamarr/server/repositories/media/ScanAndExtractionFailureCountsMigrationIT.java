package com.streamarr.server.repositories.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.task.KeyframeScanScheduledTasks;
import com.streamarr.server.domain.task.SubtitleExtractionScheduledTasks;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

@Tag("IntegrationTest")
@DisplayName("Scan And Extraction Failure Counts Migration Integration Tests")
class ScanAndExtractionFailureCountsMigrationIT extends AbstractIntegrationTest {

  private static final UUID SCANNED = UUID.randomUUID();
  private static final UUID MEASURED = UUID.randomUUID();
  private static final UUID EXTRACTED = UUID.randomUUID();
  private static final UUID NEVER_FAILED = UUID.randomUUID();
  private static final UUID GONE = UUID.randomUUID();
  private static final String DIGEST = "a".repeat(64);

  private final String schema =
      "failure_counts_migration_" + UUID.randomUUID().toString().replace("-", "");

  @Autowired private JdbcTemplate jdbc;
  @Autowired private Flyway flyway;

  // The scheduled task tables keep the columns that the migration reads.
  @BeforeEach
  void createScheduledExecutionsBeforeMigration() {
    jdbc.execute("CREATE SCHEMA " + schema);
    jdbc.execute("CREATE TABLE " + schema + ".media_file (id UUID PRIMARY KEY)");
    for (var table :
        List.of(
            KeyframeScanScheduledTasks.TABLE_NAME, SubtitleExtractionScheduledTasks.TABLE_NAME)) {
      jdbc.execute(
          "CREATE TABLE "
              + schema
              + "."
              + table
              + " (task_name TEXT NOT NULL, task_instance TEXT NOT NULL, task_data BYTEA)");
    }

    for (var mediaFileId : List.of(SCANNED, MEASURED, EXTRACTED, NEVER_FAILED)) {
      jdbc.update("INSERT INTO " + schema + ".media_file VALUES (?)", mediaFileId);
    }
  }

  @AfterEach
  void dropMigrationSchema() {
    jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
  }

  @Test
  @DisplayName("Should move each scheduled keyframe packet scan's failed scans into its request")
  void shouldMoveEachScheduledKeyframePacketScansFailedScansIntoItsRequest() {
    schedule(
        ScheduledTask.KEYFRAME_PACKET_SCAN, SCANNED, "{\"probeVersion\":10,\"failedScans\":2}");

    migrate();

    assertThat(requests("media_file_keyframe_packet_scan_task_request"))
        .containsExactly(Map.of("media_file_id", SCANNED, "failed_scans", 2));
  }

  @Test
  @DisplayName("Should move each scheduled bitrate scan's failed attempts into its request")
  void shouldMoveEachScheduledBitrateScansFailedAttemptsIntoItsRequest() {
    schedule(
        ScheduledTask.BITRATE_SCAN,
        MEASURED,
        "{\"failedAttempts\":2,\"failedKeyframeInterval\":7,\"failedAssemblies\":1}");

    migrate();

    assertThat(requests("media_file_bitrate_scan_task_request"))
        .containsExactly(
            Map.of(
                "media_file_id", MEASURED,
                "failed_attempts", 2,
                "failed_keyframe_interval", 7,
                "failed_assemblies", 1));
  }

  @Test
  @DisplayName(
      "Should move each scheduled subtitle extraction's failed attempts and their inputs into its"
          + " request")
  void shouldMoveEachScheduledSubtitleExtractionsFailedAttemptsAndTheirInputsIntoItsRequest() {
    schedule(
        ScheduledTask.SUBTITLE_EXTRACTION,
        EXTRACTED,
        "{\"failedAttempts\":1,\"failedInputsDigest\":\"" + DIGEST + "\"}");
    schedule(
        ScheduledTask.SUBTITLE_EXTRACTION,
        NEVER_FAILED,
        "{\"failedAttempts\":0,\"failedInputsDigest\":\"\"}");

    migrate();

    assertThat(requests("subtitle_extraction_task_request"))
        .containsExactlyInAnyOrder(
            Map.of(
                "media_file_id", EXTRACTED, "failed_attempts", 1, "failed_inputs_digest", DIGEST),
            nullDigest(NEVER_FAILED));
  }

  @Test
  @DisplayName("Should store no request when the scheduled execution's media file is gone")
  void shouldStoreNoRequestWhenTheScheduledExecutionsMediaFileIsGone() {
    schedule(ScheduledTask.KEYFRAME_PACKET_SCAN, GONE, "{\"failedScans\":1}");

    migrate();

    assertThat(requests("media_file_keyframe_packet_scan_task_request")).isEmpty();
  }

  // Baselining at V142 applies only this change's migration to the hand-built tables.
  private void migrate() {
    Flyway.configure()
        .configuration(flyway.getConfiguration())
        .schemas(schema)
        .defaultSchema(schema)
        .baselineVersion("142")
        .baselineOnMigrate(true)
        .target("143")
        .load()
        .migrate();
  }

  // The task data holds the counts as the task data serializer wrote them before the migration.
  private void schedule(ScheduledTask task, UUID mediaFileId, String taskData) {
    jdbc.update(
        "INSERT INTO " + schema + "." + task.table + " VALUES (?, ?, convert_to(?, 'UTF8'))",
        task.taskName,
        mediaFileId.toString(),
        taskData);
  }

  private List<Map<String, Object>> requests(String table) {
    return jdbc.queryForList("SELECT * FROM " + schema + "." + table);
  }

  private static Map<String, Object> nullDigest(UUID mediaFileId) {
    var row = new HashMap<String, Object>();
    row.put("media_file_id", mediaFileId);
    row.put("failed_attempts", 0);
    row.put("failed_inputs_digest", null);
    return row;
  }

  private enum ScheduledTask {
    KEYFRAME_PACKET_SCAN(
        KeyframeScanScheduledTasks.TABLE_NAME,
        KeyframeScanScheduledTasks.KEYFRAME_PACKET_SCAN_TASK_NAME),
    BITRATE_SCAN(
        KeyframeScanScheduledTasks.TABLE_NAME, KeyframeScanScheduledTasks.BITRATE_SCAN_TASK_NAME),
    SUBTITLE_EXTRACTION(
        SubtitleExtractionScheduledTasks.TABLE_NAME, SubtitleExtractionScheduledTasks.TASK_NAME);

    private final String table;
    private final String taskName;

    ScheduledTask(String table, String taskName) {
      this.table = table;
      this.taskName = taskName;
    }
  }
}
