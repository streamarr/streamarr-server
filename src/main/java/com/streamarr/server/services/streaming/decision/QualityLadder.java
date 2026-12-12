package com.streamarr.server.services.streaming.decision;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.services.streaming.playlist.MultivariantPlaylistOrder;
import java.util.List;
import lombok.NonNull;

/**
 * The variants of an encode and the audio step that every variant's cost includes (ADR 0050). The
 * stream session delivers that audio in place of its audio decision.
 */
public record QualityLadder(@NonNull List<QualityVariant> variants, @NonNull AudioDecision audio) {

  public QualityLadder {
    variants = List.copyOf(variants);
  }

  /**
   * The same ladder, with its variants in the order that the multivariant playlist lists them when
   * each variant's AVERAGE-BANDWIDTH includes {@code playlistAudioBitrate}.
   */
  public QualityLadder inPlaylistOrder(long playlistAudioBitrate) {
    return new QualityLadder(MultivariantPlaylistOrder.of(variants, playlistAudioBitrate), audio);
  }
}
