package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.media.PersistedProbeOutcome;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.ChapterKnowledge;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframesUnavailableReason;
import com.streamarr.server.domain.streaming.StreamMeasurements;
import com.streamarr.server.domain.task.KeyframePacketScanPublication;
import com.streamarr.server.domain.task.ProbeAttemptFailure;
import com.streamarr.server.domain.task.ProbeInputs;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.domain.task.ProbeState;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public interface MediaFileContainerInfoRepository {

  /**
   * Reads the stored outcome with its streams, keyframes, chapters and measurement from one
   * snapshot. A malformed measurement reads as none. Undecodable keyframe positions and a
   * contradictory dynamic range throw without rollback-only.
   */
  Optional<PersistedProbeOutcome> findByMediaFileId(UUID mediaFileId);

  /**
   * Replaces the stored outcome in one transaction, keeping scanned positions while {@link
   * ProbeVersion#isOnCurrentKeyframeTimeline} holds for both versions. False without writing when
   * the file is gone, a newer version holds the snapshot, or the inputs differ.
   */
  boolean publish(ProbePublication publication);

  /**
   * Stores a scan's keyframes, stream ends (ADR 0094) and measurement (ADR 0054) over kept
   * positions, which {@link KeyframesUnavailableReason#PACKET_SCAN_MEDIA_ERROR} replaces too: the
   * bytes changed under the same size and time. False unless the outcome still requires the scan.
   */
  boolean publishKeyframePacketScan(KeyframePacketScanPublication publication);

  /**
   * Stores that every packet scan of these inputs failed, so none runs again. Kept positions become
   * known, since failed scans say nothing about the bytes an earlier scan read.
   */
  boolean publishKeyframePacketScanFailure(UUID mediaFileId, ProbeInputs inputs);

  /**
   * Reads the source snapshot and probe version of a stored outcome that needs a packet scan, under
   * the media file lock. Empty when no stored outcome needs one. Requires the caller's transaction.
   */
  Optional<ProbeInputs> lockPacketScanInputs(UUID mediaFileId);

  /**
   * Saves desired inputs and invalidates a changed-source outcome under the media file lock.
   * Different inputs also clear the failure recorded for the previous inputs. Returns false when
   * the media file no longer exists.
   */
  boolean trySaveProbeRequest(UUID mediaFileId, ProbeInputs inputs);

  /**
   * Saves why an attempt at these inputs failed. Returns {@code false} without writing when they
   * are no longer the latest requested inputs.
   */
  boolean trySaveProbeFailure(UUID mediaFileId, ProbeInputs inputs, ProbeAttemptFailure failure);

  /** Returns the probe state of each listed media file that still exists. */
  List<ProbeState> findProbeStates(Collection<UUID> mediaFileIds);

  /**
   * Deletes the requested inputs and their failure once the source no longer exists, so no probe is
   * requested for the file. Requires the caller's transaction.
   */
  void withdrawProbeRequest(UUID mediaFileId);

  /**
   * Reads the stored outcome's keyframe knowledge. Undecodable positions throw {@link
   * com.streamarr.server.exceptions.MalformedKeyframePositionsException} without rollback-only.
   */
  Optional<KeyframeKnowledge> findKeyframeKnowledge(UUID mediaFileId);

  /**
   * Reads what each listed file's stored outcome says about its container's chapters, in one
   * statement. A file without a stored outcome has no entry. A failed outcome, or an outcome from a
   * probe version that reports no chapters, maps to {@link ChapterKnowledge.NotReported}.
   */
  Map<UUID, ChapterKnowledge> findChapterKnowledge(Collection<UUID> mediaFileIds);

  /**
   * Reads the measurement while its snapshot, positions and version match the stored outcome. An
   * undecodable stream throws {@link
   * com.streamarr.server.exceptions.MalformedStreamMeasurementException} without rollback-only.
   */
  Optional<StreamMeasurements> findStreamMeasurements(UUID mediaFileId);

  /** Reads desired inputs under the media file lock. Requires the caller's transaction. */
  Optional<ProbeInputs> lockProbeInputs(UUID mediaFileId);
}
