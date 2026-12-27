package com.streamarr.server.services.playbackreport;

import com.streamarr.server.domain.playbackreport.StoredPlaybackReport;
import com.streamarr.server.services.streaming.playbacksession.DecidedPlayback;
import lombok.NonNull;

/** A stored playback report with what the server decided, as a ServerAdmin reads it. */
public record PlaybackReport(
    @NonNull StoredPlaybackReport stored, @NonNull DecidedPlayback decided) {

  static PlaybackReport of(StoredPlaybackReport stored) {
    return new PlaybackReport(stored, DecidedPlaybackCodec.decode(stored.decidedPlayback()));
  }
}
