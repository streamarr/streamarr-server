package com.streamarr.server.services.streaming.playlist;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;

/**
 * The server's upload budget: what counts against it, what it leaves out of a playlist, and whether
 * a stream session fits it (ADR 0104).
 */
public interface UploadBudget {

  /**
   * The labels of the variants that the budget leaves out of the multivariant playlist that the
   * server serves now, never the lowest. When it leaves out the first-listed variant, it first
   * starts the top variant that stays unless one that stays runs (ADR 0104).
   */
  Set<String> withholdFromPlaylist(StreamSession session);

  /**
   * The variant that creation starts: the first-listed one, or the top variant that stays when the
   * budget leaves that one out. It asks for no free job slot, because creation can still ask a full
   * worker for room (ADR 0089).
   */
  String topKeptVariant(StreamSession session);

  /**
   * The budget that the stream session exceeds now: it counts, and its first-listed variant
   * averages more than the streams' share leaves beside the other playback sessions (ADR 0104).
   */
  Optional<UploadBudgetCause> exceededBy(StreamSession session);

  /**
   * Whether the top variant that the budget keeps of the {@code encode} averages less than the
   * {@code copy}. Otherwise the encode would only take more of the upload than the copy.
   */
  boolean countsLess(StreamSession encode, StreamSession copy);

  /** Whether the stream session counts against the budget now, and why it does not. */
  UploadBudgetUse useOf(StreamSession session);

  /**
   * What a playback session of this server instance counts while the budget is on: the highest
   * average bitrate among its stream sessions that then count. Empty when none counts (ADR 0104).
   */
  OptionalLong countedBitrate(UUID playbackSessionId);
}
