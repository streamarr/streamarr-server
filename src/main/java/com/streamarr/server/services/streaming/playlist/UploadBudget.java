package com.streamarr.server.services.streaming.playlist;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import java.util.Set;

/** What the server's upload budget leaves out of a stream session's multivariant playlist. */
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

  /** Whether the stream session counts against the budget now, and why it does not. */
  UploadBudgetUse useOf(StreamSession session);
}
