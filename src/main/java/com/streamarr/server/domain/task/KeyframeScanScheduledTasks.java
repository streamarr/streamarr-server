package com.streamarr.server.domain.task;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/** The db-scheduler table that holds keyframe packet scans and bitrate scans (ADR 0054). */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class KeyframeScanScheduledTasks {

  public static final String TABLE_NAME = "keyframe_scan_scheduled_tasks";

  public static final String KEYFRAME_PACKET_SCAN_TASK_NAME = "media-file-keyframe-scan";

  public static final String BITRATE_SCAN_TASK_NAME = "media-file-bitrate-scan";
}
