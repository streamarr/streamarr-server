package com.streamarr.server.services.streaming.streamcopy;

import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.DolbyVisionOutput;
import java.util.List;
import java.util.Optional;
import lombok.NonNull;

/**
 * The bitstream rewrites of a stream copy (ADR 0091), and its Dolby Vision when the playlist
 * describes the copy as Dolby Vision.
 */
public record CopyPlan(
    @NonNull List<BitstreamRewrite> bitstreamRewrites,
    @NonNull Optional<DolbyVisionOutput> dolbyVisionOutput) {

  public CopyPlan {
    bitstreamRewrites = List.copyOf(bitstreamRewrites);
  }
}
