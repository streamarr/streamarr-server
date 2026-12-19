package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.streaming.StreamMeasurementUnavailableReason;
import com.streamarr.server.domain.task.BitrateScanChunkPublication;
import com.streamarr.server.domain.task.BitrateScanFailures;
import com.streamarr.server.domain.task.BitrateScanInputs;
import com.streamarr.server.domain.task.BitrateScanKey;
import com.streamarr.server.domain.task.StoredBitrateScanChunk;
import com.streamarr.server.domain.task.StreamMeasurementPublication;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** A media file's bitrate scan (ADR 0054): what it reads, its stored chunks and its result. */
public interface BitrateScanRepository {

  /**
   * Reads a bitrate scan's inputs while the file needs one (ADR 0054): a success with known
   * keyframe positions, not taken from an MP4 or MOV index, and no current measurement or
   * unavailability.
   */
  Optional<BitrateScanInputs> findBitrateScanInputs(UUID mediaFileId);

  /**
   * Reads the same as {@link #findBitrateScanInputs} under the media file lock. Requires the
   * caller's transaction.
   */
  Optional<BitrateScanInputs> lockBitrateScanInputs(UUID mediaFileId);

  /**
   * Stores that the file's bitrate scan is scheduled, keeping the failures that its request already
   * counts. Does nothing when the media file is gone.
   */
  void saveScanRequest(UUID mediaFileId);

  /** Reads the failures of the scheduled scan's inputs. */
  BitrateScanFailures findFailures(UUID mediaFileId);

  /** Stores the failures of the scheduled scan's inputs. */
  void saveFailures(UUID mediaFileId, BitrateScanFailures failures);

  /** Deletes the file's scan request, with its failures, once its execution ends. */
  void deleteScanRequest(UUID mediaFileId);

  /**
   * Stores a finished chunk only while the stored outcome holds the key's snapshot and keyframe
   * positions. Returns {@code false} without writing otherwise, or when the chunk is already
   * stored.
   */
  boolean storeChunk(BitrateScanChunkPublication publication);

  /** Reads the file's stored chunks that follow the key, in keyframe interval order. */
  List<StoredBitrateScanChunk> findChunks(UUID mediaFileId, BitrateScanKey key);

  /** Deletes the file's stored chunks that follow another key. */
  void deleteChunksNotFollowing(UUID mediaFileId, BitrateScanKey key);

  /** Deletes every stored chunk of the file. */
  void deleteChunks(UUID mediaFileId);

  /**
   * Stores the measurement in place of the file's earlier one, only while the stored outcome holds
   * the key's snapshot and keyframe positions and the key names the current measurement version.
   * Returns whether it stored the measurement.
   */
  boolean publishMeasurement(StreamMeasurementPublication publication);

  /**
   * Marks the file's measurement unavailable for the key, under the same guard as {@link
   * #publishMeasurement}. Returns whether it stored the mark.
   */
  boolean markMeasurementUnavailable(
      UUID mediaFileId, BitrateScanKey key, StreamMeasurementUnavailableReason reason);
}
