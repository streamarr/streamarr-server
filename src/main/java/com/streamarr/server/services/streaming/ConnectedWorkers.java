package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import java.util.List;
import java.util.Set;

/** Answers what the connected workers can run now. It starts and stops nothing. */
public interface ConnectedWorkers {

  /**
   * Sentinel returned by {@link #availableSlots()} when the workers impose no slot limit, and by
   * {@link #availableSlots(VariantRequirements)} for an unpinned copy, which takes no slot.
   */
  int UNBOUNDED_SLOTS = Integer.MAX_VALUE;

  boolean isHealthy();

  int availableSlots();

  /**
   * Free slots on workers that can run the variant. An unpinned copy has {@link #UNBOUNDED_SLOTS}
   * while any worker can run it, and none otherwise.
   */
  int availableSlots(VariantRequirements requirements);

  /**
   * Eligible targets in failover order, including busy workers. A pin requires the same encoder
   * backend and keyframe verification, with the requested features on the current offer.
   */
  Set<ExecutionTargetId> executionTargets(VariantRequirements requirements);

  /**
   * Worker-verified encoders on connected workers with source access. VERIFIED also counts busy
   * workers, FREE_NOW needs a free encode slot, and MAKES_ROOM counts workers that can stop a left
   * variant for a start, busy or not (ADR 0089). No read reserves a slot.
   */
  EncoderInventory encoders(EncoderInventory.Scope scope);

  /**
   * The {@link #encoders(EncoderInventory.Scope)} read on only the workers that could run the
   * decision's job attempt apart from its encoder pin, such as one that delivers its audio.
   */
  EncoderInventory encoders(EncoderInventory.Scope scope, TranscodeDecision decision);

  /**
   * Each connected, source-accessible worker, busy or not, with the codec families it encodes with
   * a worker-verified encoder, from one view of the connections; empty when no worker can access
   * the source, so a disconnected moment never reads as workers without encoders.
   */
  List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker();

  /**
   * What each connected, source-accessible worker can deliver beyond passing a copied video stream
   * through, including busy workers (ADR 0036). A copy that needs more than passing the source
   * through runs only on a worker that delivers it.
   */
  List<WorkerVideoCopySupport> videoCopySupportByWorker();

  /**
   * Whether a connected, source-accessible worker, busy or not, delivers audio renditions (ADR
   * 0043). Sessions that no such worker can run multiplex their audio.
   */
  boolean deliversAudioRenditions();
}
